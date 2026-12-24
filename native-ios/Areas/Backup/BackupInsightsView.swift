import BeebeebUIKit
import DriveCore
import DriveKit
import SwiftUI

struct BackupInsightsView: View {
    @Environment(\.services) private var services
    var body: some View {
        LoadView({ try await services.backup.insights() }) { InsightsList(data: $0) }
            .navigationTitle("Backup Insights")
            .toolbar(.hidden, for: .tabBar)
    }
}

private extension BackupStatus.Kind {
    var name: String { self == .contacts ? "Contacts" : "Calendar" }
    var one: String { self == .contacts ? "contact" : "event" }
    var many: String { self == .contacts ? "contacts" : "events" }
}

private struct InsightsList: View {
    /// What was tapped, so its own section says that it runs or why it failed.
    private enum Work { case backUp, export, category }

    @Environment(\.services) private var services
    @Environment(\.theme) private var t
    @Environment(Router.self) private var router
    @State var data: BackupInsights
    @State private var working: Work?
    @State private var failed: (work: Work, text: String)?
    /// A pull to refresh that did not work: what is shown is older.
    @State private var stale: String?
    @State private var reads = 0
    @State private var log: URL?
    @State private var askMobileData = false
    @State private var replacing: BackupStatus.Kind?

    private var status: BackupStatus { services.backup.status }
    private var running: Bool { status.phase == .scanning || status.phase == .uploading }
    private var failedCount: Int { max(data.failures.count, status.failed) }
    /// Wi-Fi only and not on it: a run now needs the person's yes to mobile data.
    private var heldForWifi: Bool {
        services.backup.settings.wifiOnly && (status.phase == .waitingForWifi || services.system.onMobileData)
    }

    var body: some View {
        List {
            if running {
                Section {
                    ProgressCard(status.current ?? "Backing up camera roll",
                                 value: status.total > 0 ? min(1, Double(status.done) / Double(status.total)) : nil,
                                 state: (status.total > 0 ? "\(status.done.formatted()) of \(status.total.formatted())" : status.done.formatted())
                                    + " backed up" + (failedCount > 0 ? " · \(failedCount.formatted()) need attention" : "")) {}
                } header: { Text("Active").sectionText() }
            }
            Section {
                Label(services.backup.summary.title, systemImage: phaseSymbol)
                ErrorLine(text: status.blocked)
                ErrorLine(text: stale)
                if let scan = data.lastScan { LabeledContent("Last full scan", value: ago(scan)) }
                LabeledContent("Last verified", value: data.lastVerified.map(ago) ?? "Not yet")
            } header: { Text("Status").sectionText() }
            if data.waiting > 0 || status.waitingForApp {
                Section {
                    Text("Keep Beebeeb Drive open to finish faster").bold()
                } footer: {
                    Text("iOS lets Beebeeb Drive upload encrypted files for a while after you leave. New encryption needs the app open again, and the Live Activity will say when that happens.").sectionText()
                }
            }
            Section {
                LabeledContent("Photos backed up", value: data.onDevice > 0 ? "\(data.backedUp.formatted()) / \(data.onDevice.formatted())" : data.backedUp.formatted())
                LabeledContent("Storage used", value: bytes(data.bytes))
                if data.onDevice > 0 {
                    let part = min(1, Double(data.backedUp) / Double(data.onDevice))
                    ProgressView(value: part) { Text("Progress") } currentValueLabel: { Text(part, format: .percent.precision(.fractionLength(0))) }
                        .tint(t.text)
                }
                if data.waiting > 0 { LabeledContent("Pending", value: items(data.waiting)) }
                if data.localMissing > 0 { LabeledContent("Removed from iPhone", value: "\(data.localMissing.formatted()) skipped") }
            } header: { Text("Progress").sectionText() }
            Section {
                category(.contacts)
                category(.calendar)
                error(for: .category)
            } header: { Text("Contacts & Calendar").sectionText() }
            Section {
                if data.recent.isEmpty { Text("No recent backup activity").foregroundStyle(t.textSecondary) }
                ForEach(data.recent) { day in
                    LabeledContent(label(day.day), value: "+\(items(day.count))" + (day.bytes > 0 ? ", \(bytes(day.bytes))" : ""))
                }
            } header: { Text("Recent Activity").sectionText() }
            if failedCount > 0 {
                Section {
                    SettingsRow("Couldn't back up", value: counted(failedCount, "item")) { router.push(.backupFailures) }
                }
            }
            if data.localMissing > 0 {
                Section {
                    Text("\(data.localMissing.formatted()) \(data.localMissing == 1 ? "photo" : "photos") no longer on this iPhone")
                } header: {
                    Text("Skipped local photos").sectionText()
                } footer: {
                    Text("Usually this means the photo was deleted locally, iOS changed photo-library access, or the asset id became stale.").sectionText()
                }
            }
            Section {
                Button(working == .backUp ? "Starting…" : "Back up now", systemImage: "icloud.and.arrow.up") {
                    if heldForWifi { askMobileData = true } else { backUp(.backUp, force: false) }
                }
                .disabled(working != nil)
                error(for: .backUp)
                Button("Export backup log", systemImage: "doc.text") {
                    log = nil
                    act(.export) { log = try await services.backup.exportLog() }
                }
                .disabled(working != nil)
                if let log { ShareLink("Share backup log", item: log) }
                error(for: .export)
            } header: { Text("Diagnostics").sectionText() }
        }
        .bbList(t)
        .refreshable { await reload(pulled: true) }
        .onChange(of: status.phase) { Task { await reload() } }
        .task(id: running) {
            // The counts catch up while a backup runs.
            while running {
                try? await Task.sleep(for: .seconds(5))
                if Task.isCancelled { return }
                await reload()
            }
        }
        .alert("Back up over mobile data?", isPresented: $askMobileData) {
            Button("Cancel", role: .cancel) {}
            Button("Back up now") { backUp(.backUp, force: true) }
        } message: {
            Text("You are not on Wi-Fi.")
        }
        .alert("Back up anyway?", isPresented: Binding(get: { replacing != nil }, set: { if !$0 { replacing = nil } }), presenting: replacing) { kind in
            Button("Cancel", role: .cancel) {}
            Button("Back up anyway", role: .destructive) { act(.category) { try await services.backup.replaceRefused(kind) } }
        } message: { kind in
            Text("This replaces your last \(kind.name.lowercased()) backup with what is on this iPhone now. Earlier versions stay available for 30 days.")
        }
    }

    private var phaseSymbol: String {
        switch services.backup.summary {
        case .off: "icloud.slash"
        case .done: "checkmark.icloud"
        case .waiting: "clock"
        case .scanning, .uploading: "arrow.triangle.2.circlepath.icloud"
        case .waitingForWifi: "wifi.slash"
        case .paused: "pause.circle"
        case .blocked, .noAccess, .failed: "exclamationmark.icloud"
        }
    }

    private func on(_ category: BackupStatus.Kind) -> Bool {
        category == .contacts ? services.backup.settings.contacts : services.backup.settings.calendar
    }

    private func state(_ category: BackupStatus.Kind) -> BackupStatus.Category? {
        category == .contacts ? status.contacts : status.calendar
    }

    /// One row for the category, and one under it when the person can do something about its problem.
    @ViewBuilder private func category(_ category: BackupStatus.Kind) -> some View {
        let on = on(category), state = state(category)
        VStack(alignment: .leading) {
            Text(category.name)
            Group {
                if !on {
                    Text("Off")
                } else if state?.running == true {
                    Text("Backing up \(category.many)…")
                } else if state?.waitingForWifi == true {
                    Text("Waiting for Wi-Fi")
                } else if let problem = state?.problem {
                    Text(problem).foregroundStyle(t.redText)
                } else if let state, let last = state.lastBackup {
                    Text("\(ago(last)) · \(state.count.formatted()) \(state.count == 1 ? category.one : category.many)")
                } else {
                    Text("On · waiting for first backup")
                }
            }
            .font(.caption)
            .foregroundStyle(t.textSecondary)
        }
        .accessibilityElement(children: .combine)
        if on, state?.running != true, let fix = state?.fix {
            Group {
                switch fix {
                case .retry: Button("Try again") { backUp(.category, force: false) }
                case .anyway: Button("Back up anyway") { replacing = category }
                case .openSettings: Button("Open Settings") { services.system.openSettings() }
                }
            }
            .disabled(working != nil)
            .accessibilityLabel(fix == .retry ? "Try \(category.name.lowercased()) backup again"
                                : fix == .anyway ? "Back up \(category.name.lowercased()) anyway" : "Open Settings")
        }
    }

    private func error(for work: Work) -> ErrorLine { ErrorLine(text: failed?.work == work ? failed?.text : nil) }

    private func ago(_ date: Date) -> String { date.formatted(.relative(presentation: .named)) }
    private func items(_ count: Int) -> String { "\(count.formatted()) \(count == 1 ? "item" : "items")" }

    private func label(_ day: Date) -> String {
        if Calendar.current.isDateInToday(day) { return "Today" }
        if Calendar.current.isDateInYesterday(day) { return "Yesterday" }
        return day.formatted(.dateTime.weekday(.abbreviated).month(.abbreviated).day())
    }

    /// Only the newest read is shown: a slow one that started earlier is dropped.
    private func reload(pulled: Bool = false) async {
        reads += 1
        let mine = reads
        do {
            let new = try await services.backup.insights()
            if mine == reads { data = new; stale = nil }
        } catch {
            if pulled, mine == reads { stale = error.words }
        }
    }

    private func backUp(_ work: Work, force: Bool) { act(work) { try await services.backup.runNow(force: force) } }

    private func act(_ work: Work, _ run: @escaping @MainActor () async throws -> Void) {
        guard working == nil else { return }
        working = work
        failed = nil
        Task {
            do {
                try await run()
                await reload()
            } catch {
                failed = error.words.map { (work, $0) }
            }
            working = nil
        }
    }
}
