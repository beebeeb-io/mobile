import BeebeebUIKit
import DriveCore
import DriveKit
import SwiftUI

struct SettingsRoot: View {
    @Environment(\.services) private var services
    @Environment(\.scenePhase) private var phase
    @Environment(\.openURL) private var openURL
    @Environment(\.theme) private var t
    @Environment(\.dynamicTypeSize) private var typeSize
    @Environment(Router.self) private var router
    @ScaledMetric(relativeTo: .body) private var avatarSide: CGFloat = 44
    @State private var notifications: PermissionState?
    @State private var usage: [UsageSlice] = []
    @State private var devices: Int?
    @State private var previews: PreviewSettings?
    @State private var trash: TrashSummary?
    @State private var location: String?

    var body: some View {
        List {
            finishSetup
            accountCard
            signInNewDevice
            storageCard
            security
            backupsAndFiles
            app
            privacy
            about
        }
        .listSectionSpacing(.compact)
        .navigationTitle("Settings")
        .navigationBarTitleDisplayMode(.large)
        // Each time the page shows and each return to the app: the values on the rows may have changed.
        .task(id: phase) {
            guard phase == .active else { return }
            await load()
        }
    }

    // MARK: Cards

    /// What first-run setup left open and is still off: turning one on anywhere takes it off the card.
    private var stillToDo: [String] {
        let setup = services.settings.firstRun
        guard setup.done, !setup.cardDismissed else { return [] }
        let backup = services.backup.settings
        return SetupItem.allCases.filter(setup.remaining.contains).compactMap { item in
            switch item {
            case .appLock: services.settings.lockOn || !services.settings.canLock ? nil : "app lock"
            case .photoBackup: backup.photos ? nil : "photo backup"
            case .contacts: backup.contacts ? nil : "contacts"
            case .calendar: backup.calendar ? nil : "calendar"
            // Not listed before iOS has answered, so the card does not flash up and leave again.
            case .notifications: notifications.map { $0.allows && services.settings.notifications.push } ?? true ? nil : "notifications"
            }
        }
    }

    @ViewBuilder private var finishSetup: some View {
        let todo = stillToDo
        if !todo.isEmpty {
            Section {
                SettingsRow("Finish setup", detail: "Still to do: \(todo.joined(separator: ", ")).", leads: nil)
                Button("Continue setup") { router.cover(.firstRun) }
                Button("Dismiss") { services.settings.firstRun.cardDismissed = true }.accessibilityLabel("Dismiss finish setup")
            }
        }
    }

    @ViewBuilder private var accountCard: some View {
        if let summary = services.account.summary {
            let name = summary.name.isEmpty ? summary.email : summary.name
            Section {
                Button { router.push(.account) } label: {
                    HStack(spacing: Space.md) {
                        Text(name.split(separator: " ").prefix(2).compactMap(\.first).map(String.init).joined().uppercased())
                            .font(.headline)
                            .frame(width: min(avatarSide, 60), height: min(avatarSide, 60))
                            .background(t.badge, in: Circle())
                            .dynamicTypeSize(...DynamicTypeSize.xxxLarge)
                            .accessibilityHidden(true)
                        VStack(alignment: .leading, spacing: 2) {
                            Text(name).font(.headline)
                            if !summary.name.isEmpty { Text(summary.email).font(.subheadline).foregroundStyle(t.textSecondary) }
                        }
                        .frame(maxWidth: .infinity, alignment: .leading)
                        Image(systemName: "chevron.forward").font(.footnote.weight(.semibold)).foregroundStyle(t.textTertiary)
                            .accessibilityHidden(true)
                    }
                    .contentShape(Rectangle())
                    .accessibilityElement(children: .combine)
                }
                .tint(.primary)
            }
        }
    }

    private var signInNewDevice: some View {
        Section {
            SettingsRow("Sign in a new device", symbol: "qrcode.viewfinder") { router.push(.approveSignIn) }
        }
    }

    private var storageCard: some View {
        let plan = services.plan
        // No cap: unlimited, or nothing may be uploaded.
        let limit = plan.map { $0.readOnly ? 0 : $0.limit } ?? 0
        let layout = typeSize.isAccessibilitySize ? AnyLayout(VStackLayout(alignment: .leading, spacing: 2)) : AnyLayout(HStackLayout(spacing: Space.sm))
        return Section {
            Button { router.push(.storage) } label: {
                VStack(alignment: .leading, spacing: Space.sm) {
                    layout {
                        Text("Storage").font(.body.weight(.semibold)).frame(maxWidth: .infinity, alignment: .leading)
                        if let plan {
                            Text(limit > 0 ? "\(size(plan.used)) of \(size(limit))" : "\(size(plan.used)) used").foregroundStyle(t.textSecondary)
                        }
                    }
                    if let plan, limit > 0 {
                        ProgressView(value: Double(min(max(plan.used, 0), limit)), total: Double(limit)).tint(t.text).accessibilityHidden(true)
                    }
                    // A split needs two kinds: one alone would put its name on everything that is used.
                    if usage.count > 1 {
                        layout {
                            ForEach(Array(usage.enumerated()), id: \.element.id) { index, slice in
                                Text("\(slice.name) \(size(slice.bytes))")
                                    .frame(maxWidth: .infinity, alignment: index > 0 && index == usage.count - 1 && !typeSize.isAccessibilitySize ? .trailing : .leading)
                            }
                        }
                        .font(.footnote).foregroundStyle(t.textSecondary)
                    }
                }
                .contentShape(Rectangle())
                .accessibilityElement(children: .combine)
            }
            .tint(.primary)
        }
    }

    // MARK: Groups

    private var security: some View {
        Section {
            SettingsRow("App lock", symbol: "lock.fill", value: lockValue) { router.push(.appLock) }
            SettingsRow("Sign-in and security", symbol: "key") { router.push(.security) }
            SettingsRow("Devices", symbol: "square.on.square", value: devices.map { "\($0.formatted()) signed in" }) { router.push(.devices) }
        } header: {
            SectionHead("Security")
        }
    }

    private var backupsAndFiles: some View {
        Section {
            SettingsRow("Backups", symbol: "arrow.triangle.2.circlepath", value: backupsValue) { router.push(.settingsPage(.backups)) }
            SettingsRow("Thumbnails and previews", symbol: "photo.fill", value: previewsValue) { router.push(.thumbnails) }
            SettingsRow("Files app", symbol: "folder.fill", value: services.system.filesLocation && !services.system.filesLocationOff ? "On" : "Off") { router.push(.filesApp) }
            SettingsRow("Trash", symbol: "trash", value: trash.map { $0.count == 1 ? "1 item" : "\($0.count.formatted()) items" }) {
                router.push(.trash)
            }
        } header: {
            SectionHead("Backups and files")
        }
    }

    private var app: some View {
        Section {
            SettingsRow("Notifications", symbol: "bell", value: notifications.map { $0.allows && services.settings.notifications.push ? "On" : "Off" }) {
                router.push(.settingsPage(.notifications))
            }
            SettingsRow("Show the guide again", symbol: "info.circle") { router.startGuide() }
            web("Help and report a problem", "square.and.arrow.up", "https://beebeeb.io/support")
            SettingsRow("Speed test", symbol: "gauge.with.needle") { router.push(.speedTest) }
            SettingsRow("Appearance", symbol: "circle.lefthalf.filled") { router.push(.settingsPage(.appearance)) }
        } header: {
            SectionHead("App")
        }
    }

    private var privacy: some View {
        Section {
            web("Privacy", "info.circle", "https://beebeeb.io/privacy")
            web("Export my data", "arrow.triangle.2.circlepath", "https://app.beebeeb.io/settings/privacy")
            web("Storage location", "photo.fill", "https://app.beebeeb.io/settings/data-residency", value: location)
            // Activity tracking and freezing the account are done here.
            SettingsRow("Privacy controls", symbol: "hand.raised") { router.push(.privacy) }
        } header: {
            SectionHead("Privacy and data")
        }
    }

    private var about: some View {
        Section {
            web("Terms and privacy policy", "doc.text.fill", "https://beebeeb.io/legal")
            SettingsRow("About Beebeeb Drive", symbol: "info.circle",
                        value: (Bundle.main.infoDictionary?["CFBundleShortVersionString"] as? String).map { "Version \($0)" }) {
                router.push(.about)
            }
        } header: {
            SectionHead("About")
        }
    }

    private func web(_ title: String, _ symbol: String, _ url: String, value: String? = nil) -> some View {
        SettingsRow(title, symbol: symbol, value: value, leads: .out) { openURL(URL(string: url)!) }
            .accessibilityHint("Opens in Safari")
    }

    // MARK: Values

    private func size(_ bytes: Int64) -> String { bytes.formatted(.byteCount(style: .file)) }

    private var lockValue: String {
        guard services.settings.canLock, services.settings.lockOn else { return "Off" }
        let seconds = services.settings.lockDelay
        return seconds == 0 ? "On, immediately" : "On, \(seconds / 60) min"
    }

    private var backupsValue: String {
        let summary = services.backup.summary
        if [.noAccess, .blocked, .paused].contains(summary) { return summary == .noAccess ? "No access to photos" : summary.title }
        let failed = services.backup.status.failed
        if summary == .failed, failed == 0 { return "Needs attention" }
        if failed > 0 { return failed == 1 ? "1 needs attention" : "\(failed.formatted()) need attention" }
        let backup = services.backup.settings
        guard backup.photos else { return "Photos off" }
        return backup.wifiOnly ? "Photos on, Wi-Fi only" : "Photos on"
    }

    private var previewsValue: String? {
        guard let previews else { return nil }
        return previews.enabled ? previews.name : "Off"
    }

    /// A value that cannot be read keeps what it showed; the page its row opens says why.
    private func load() async {
        // Known on this iPhone, so its row does not wait for the ones that ask the server.
        if let state = try? await services.system.permission(.notifications), !Task.isCancelled { notifications = state }
        async let slices = try? services.settings.usage()
        async let sessions = try? services.account.sessions()
        async let preview = try? services.photos.previewSettings()
        async let summary = try? services.files.trashSummary()
        async let places = try? services.settings.locations()
        async let plan: Void? = try? services.session.refreshPlan()
        let values = await (slices, sessions, preview, summary, places, plan)
        if Task.isCancelled { return }
        if let read = values.0 { usage = read }
        if let list = values.1 { devices = list.count }
        if let settings = values.2 { previews = settings }
        if let count = values.3 { trash = count }
        if let rows = values.4 { location = rows.first { $0.selected && !$0.comingSoon }?.name }
    }
}
