import BeebeebUIKit
import DriveCore
import DriveKit
import SwiftUI

/// Settings > Backups (0737): this iPhone, other devices, Beebeeb services.
struct BackupsPage: View {
    @Environment(\.services) private var services
    @Environment(\.scenePhase) private var scene
    @Environment(\.theme) private var t
    @Environment(Router.self) private var router
    @State private var insights: BackupInsights?
    @State private var devices: [BackupDevice] = []
    /// Device folder to the folders it backs up, for a computer's line.
    @State private var folders: [FileID: String] = [:]
    @State private var mail: (read: Bool, value: MailBackup?) = (false, nil)
    @State private var devicesFailed: String?
    @State private var access: PermissionState?
    @State private var refused: Permission?
    @State private var saving = false
    @State private var starting = false
    @State private var pausing = false
    /// What "Back up anyway?" would replace, while it is open.
    @State private var anyway: BackupStatus.Kind?
    /// Reads started: an older answer never replaces a newer one.
    @State private var reads = 0

    private var settings: BackupSettings { services.backup.settings }
    private var status: BackupStatus { services.backup.status }
    private var running: Bool { status.phase == .scanning || status.phase == .uploading }
    private var failedCount: Int { max(status.failed, insights?.failures.count ?? 0) }

    var body: some View {
        List {
            if settings.paused || settings.photos || settings.contacts || settings.calendar {
                Section {
                    SettingsRow(settings.paused ? "Resume backup" : "Pause backup",
                                symbol: settings.paused ? "play.fill" : "pause.fill",
                                detail: settings.paused ? "Nothing new is sent until you resume" : "Finishes the item being sent, then stops",
                                leads: nil) { pause(!settings.paused) }
                        .disabled(pausing)
                }
            }
            if settings.photos || settings.contacts || settings.calendar {
                Section { strip }
            }
            if failedCount > 0 {
                Section {
                    SettingsRow("Couldn't back up", value: counted(failedCount, "item")) { router.push(.backupFailures) }
                }
            }
            thisPhone
            let others = devices.filter { !$0.thisDevice }
            if !others.isEmpty || devicesFailed != nil {
                Section {
                    ForEach(others) { device in
                        Button { router.push(.backupDevice(device.id)) } label: {
                            PlaceRow(device.name, symbol: device.symbol, subtitle: line(device), chevron: true)
                        }
                        .tint(.primary)
                    }
                    ErrorLine(text: devicesFailed)
                } header: { SectionHead("Other devices") }
            }
            if mail.read {
                Section {
                    SettingsRow("Mail Backup", value: mail.value?.on == true ? "On" : "Off") { router.push(.mailBackup) }
                } header: {
                    SectionHead("Beebeeb services")
                } footer: {
                    Text("Each service is off until you turn it on, and keeps its files in its own protected folder inside Backups.").sectionText()
                }
            }
            options
        }
        .bbList(t)
        .navigationTitle("Backups")
        .navigationBarTitleDisplayMode(.inline)
        .toolbar(.hidden, for: .tabBar)
        .refreshable { await read() }
        .task(id: scene) {
            guard scene == .active else { return }
            if let state = try? await services.system.permission(.photos) { access = state }
            await read()
        }
        .onChange(of: status.phase) { Task { await counts() } }
        .onChange(of: status.failed) { Task { await counts() } }
        .task(id: running) {
            // The counts catch up while a backup runs.
            while running {
                try? await Task.sleep(for: .seconds(5))
                if Task.isCancelled { return }
                await counts()
            }
        }
        .alert(refusedTitle, isPresented: Binding(get: { refused != nil }, set: { if !$0 { refused = nil } })) {
            Button("Open Settings") { services.system.openSettings() }
            Button("Cancel", role: .cancel) {}
        } message: {
            switch refused {
            case .contacts: Text("Enable contacts access for Beebeeb Drive in Settings to back them up.")
            case .calendar: Text("Enable calendar access for Beebeeb Drive in Settings to back it up.")
            default: Text("Beebeeb Drive needs access to your photo library to back up your camera roll. Open Settings and enable \"Photos\" access.")
            }
        }
        .alert("Back up anyway?", isPresented: Binding(get: { anyway != nil }, set: { if !$0 { anyway = nil } }), presenting: anyway) { kind in
            Button("Back up anyway", role: .destructive) { start { try await services.backup.replaceRefused(kind) } }
            Button("Cancel", role: .cancel) {}
        } message: { kind in
            Text("Replace your last \(kind == .contacts ? "contacts" : "calendar") backup with what is on this iPhone now? Earlier versions stay available for 30 days.")
        }
    }

    // MARK: strip

    private var strip: some View {
        let done = insights?.backedUp ?? status.done
        let total = insights?.onDevice ?? status.total
        return Button { router.push(.backupInsights) } label: {
            VStack(alignment: .leading, spacing: Space.sm) {
                pair(Text(services.backup.summary.title).fontWeight(.semibold),
                     running ? Text(services.system.onMobileData ? "Mobile data" : "Wi-Fi").foregroundStyle(t.textSecondary) : nil)
                if settings.photos, total > 0 {
                    ProgressView(value: Double(min(max(done, 0), total)), total: Double(total)).tint(t.text)
                        .accessibilityHidden(true)
                    pair(Text("\(done.formatted()) of \(total.formatted()) backed up"),
                         insights?.lastScan.map { Text("Last checked \(Calendar.current.isDateInToday($0) ? $0.clockTime : $0.dayText)") })
                        .font(.footnote).foregroundStyle(t.textSecondary)
                }
                // Without access the row under the switch says it, with the way to Settings.
                if let blocked = status.blocked, !status.noAccess {
                    Text(blocked).font(.footnote).foregroundStyle(t.redText)
                }
            }
            .contentShape(Rectangle())
        }
        .tint(.primary)
        .accessibilityElement(children: .combine)
        .accessibilityHint("Shows backup details")
    }

    /// Side by side, under each other when the text is large.
    private func pair(_ leading: Text, _ trailing: Text?) -> some View {
        ViewThatFits(in: .horizontal) {
            HStack { leading; Spacer(); trailing }
            VStack(alignment: .leading, spacing: 2) { leading; trailing }
        }
    }

    // MARK: this iPhone

    private var thisPhone: some View {
        Section {
            toggle("Photos and videos", "New ones back up on their own", \.photos, needs: .photos)
            if settings.photos, access == .denied {
                Button { services.system.openSettings() } label: {
                    VStack(alignment: .leading, spacing: 2) {
                        Text("Open Settings")
                        Text("Beebeeb Drive is not allowed to read your photos.").font(.footnote).foregroundStyle(t.redText)
                    }
                }
            }
            NavigationLink {
                WhatToBackUp()
            } label: {
                LabeledContent("What to back up", value: what)
            }
            toggle("Include videos", "Videos can be large", \.videos)
            toggle("Use mobile data", "Off means Wi-Fi only",
                   Binding(get: { !services.backup.settings.wifiOnly }, set: { on in save { $0.wifiOnly = !on } }))
            toggle("Contacts", "Encrypted copy to restore later", \.contacts, needs: .contacts)
            if settings.contacts { category(status.contacts, .contacts) }
            toggle("Calendar", "Encrypted copy to restore later", \.calendar, needs: .calendar)
            if settings.calendar { category(status.calendar, .calendar) }
        } header: {
            SectionHead("This iPhone")
        } footer: {
            Text("Deleting a photo from your iPhone keeps its backup. \(BackupSettings.copiesLeaveOut)"
                 + (settings.whileLocked ? " Backups keep running while the app is locked." : "")).sectionText()
        }
    }

    private var what: String {
        if access == .limited { return "Selected photos" }
        guard let albums = settings.albums else { return "All photos" }
        return counted(albums.count, "album")
    }

    /// What the old app offers and no frame draws.
    private var options: some View {
        Section {
            toggle("Allow backup while locked", "Keeps an encryption key available on this iPhone for backup", \.whileLocked)
            SettingsRow("Back up your apps") { router.push(.backupGuides) }
        } header: { SectionHead("Options") }
    }

    private func toggle(_ title: String, _ detail: String, _ key: WritableKeyPath<BackupSettings, Bool>, needs: Permission? = nil) -> some View {
        toggle(title, detail, Binding(get: { services.backup.settings[keyPath: key] }, set: { on in
            save(asking: on ? needs : nil) { $0[keyPath: key] = on }
        }))
    }

    private func toggle(_ title: String, _ detail: String, _ isOn: Binding<Bool>) -> some View {
        Toggle(isOn: isOn) {
            VStack(alignment: .leading, spacing: 2) {
                Text(title).fontWeight(.semibold)
                Text(detail).font(.footnote).foregroundStyle(t.textSecondary)
            }
        }
        .inkSwitch()
        .disabled(saving)
    }

    /// One write at a time, so two never start from the same old values. iOS asks first; a refusal leaves the switch off.
    private func save(asking needs: Permission? = nil, _ change: @escaping @MainActor (inout BackupSettings) -> Void) {
        guard !saving else { return }
        saving = true
        Task {
            do {
                var allowed = true
                if let needs {
                    let state = try await services.system.ask(needs)
                    if needs == .photos { access = state }
                    allowed = state.allows
                }
                if allowed {
                    var next = services.backup.settings
                    change(&next)
                    try await services.backup.update(next)
                } else {
                    refused = needs
                }
            } catch { router.fail(error, "Couldn't save.") }
            saving = false
        }
    }

    private var refusedTitle: String {
        switch refused {
        case .contacts: "Contacts access needed"
        case .calendar: "Calendar access needed"
        default: "Photo access needed"
        }
    }

    /// Only a problem gets a line of its own, with what can be done about it.
    @ViewBuilder private func category(_ category: BackupStatus.Category?, _ kind: BackupStatus.Kind) -> some View {
        let name = kind == .contacts ? "contacts" : "calendar"
        if category?.running == true {
            Text("Backing up \(name)…").font(.footnote).foregroundStyle(t.textSecondary)
        } else if category?.waitingForWifi == true {
            Text("Waiting for Wi-Fi").font(.footnote).foregroundStyle(t.textSecondary)
        } else if let problem = category?.problem {
            Text(problem).font(.footnote).foregroundStyle(t.redText)
            switch category?.fix {
            case .retry: Button("Try again") { start { try await services.backup.runNow(force: false) } }.disabled(starting).accessibilityLabel("Try the \(name) backup again")
            case .anyway: Button("Back up anyway") { anyway = kind }.disabled(starting).accessibilityLabel("Back up \(name) anyway")
            case .openSettings: Button("Open Settings") { services.system.openSettings() }
            case nil: EmptyView()
            }
        }
    }

    private func start(_ work: @escaping @MainActor () async throws -> Void) {
        guard !starting else { return }
        starting = true
        Task {
            do { try await work() } catch { router.fail(error, "Couldn't start the backup.") }
            starting = false
        }
    }

    private func pause(_ on: Bool) {
        guard !pausing else { return }
        pausing = true
        Task {
            await services.backup.setPaused(on)
            pausing = false
        }
    }

    // MARK: reading

    private func counts() async {
        if let new = try? await services.backup.insights() { insights = new }
    }

    private func read() async {
        reads += 1
        let mine = reads
        await counts()
        do {
            let found = try await services.backup.devices()
            if mine == reads {
                (devices, devicesFailed) = (found, nil)
                for device in found where device.kind == .computer && !device.thisDevice {
                    folders[device.id] = await backedUpFolders(device.id, services: services)
                }
            }
        } catch {
            // Leaving the page cancels the read: that is no failure to show.
            if mine == reads, !Task.isCancelled { devicesFailed = error.words }
        }
        do {
            let found = try await services.backup.mailBackup()
            if mine == reads { mail = (true, found) }
        } catch {}
    }

    private func line(_ device: BackupDevice) -> String {
        let holds = folders[device.id] ?? device.photos.map { counted($0, "photo") } ?? device.bytes.map { bytes($0) }
        let when = device.signedIn == false ? "Not signed in" : device.lastBackup.map(backupDay)
        return [holds, when].compactMap { $0 }.joined(separator: " · ")
    }
}

/// "Desktop and Documents": what a computer backs up, nil when it cannot be read.
@MainActor func backedUpFolders(_ device: FileID, services: Services) async -> String? {
    guard let page = try? await services.files.children(of: device, sort: .name, after: nil) else { return nil }
    let names = page.items.filter { $0.isFolder && $0.name != "Contacts" && $0.name != "Calendar" }.map(\.name)
    return names.isEmpty ? nil : names.formatted(.list(type: .and).locale(Locale(identifier: "en_GB")))
}

/// What to back up (0738), and the albums the old app let a person choose.
private struct WhatToBackUp: View {
    @Environment(\.services) private var services
    @Environment(\.scenePhase) private var scene
    @Environment(\.theme) private var t
    @Environment(Router.self) private var router
    @State private var access: PermissionState?
    @State private var albums: [BackupAlbum] = []
    @State private var saving = false
    @State private var limit = false

    var body: some View {
        let chosen = services.backup.settings.albums
        List {
            Section {
                ChoiceCard("All photos", detail: "Everything, including new photos. Recommended.", selected: access != .limited && chosen == nil) {
                    // Under Limited Access only iOS can widen it.
                    if access == .limited { services.system.openSettings() }
                    save(nil)
                }
                ChoiceCard("Selected photos", detail: "Only the ones you pick. You can add more later.", selected: access == .limited) { select() }
            } footer: {
                Text("iOS decides which photos Beebeeb Drive can see. If you allowed only some in iOS Settings, All photos means those. Photos in your Hidden album are not backed up.").sectionText()
            }
            .listSectionMargins(.horizontal, Space.md)
            Section {
                SettingsRow("Photo access in iOS Settings", value: accessText) { services.system.openSettings() }
            }
            if !albums.isEmpty {
                Section {
                    ForEach(albums) { album in
                        let on = chosen?.contains(album.id) == true
                        Button {
                            var next = chosen ?? []
                            if on { next.removeAll { $0 == album.id } } else { next.append(album.id) }
                            save(next.isEmpty ? nil : next)
                        } label: {
                            HStack {
                                Text(album.name)
                                Spacer()
                                Text(album.count.formatted()).foregroundStyle(t.textSecondary)
                                Image(systemName: "checkmark").opacity(on ? 1 : 0).accessibilityHidden(true)
                            }
                            .contentShape(Rectangle())
                        }
                        .tint(.primary)
                        .accessibilityAddTraits(on ? .isSelected : [])
                    }
                } header: {
                    SectionHead("Only some albums")
                }
            }
        }
        .disabled(saving)
        .bbList(t)
        .listSectionSpacing(.compact)
        .navigationTitle("What to back up")
        .navigationBarTitleDisplayMode(.inline)
        .toolbar(.hidden, for: .tabBar)
        .task(id: scene) {
            if let state = try? await services.system.permission(.photos) { access = state }
            if let found = try? await services.backup.albums() { albums = found }
        }
        .alert("Choose photos in iOS Settings", isPresented: $limit) {
            Button("Open Settings") { services.system.openSettings() }.keyboardShortcut(.defaultAction)
            Button("Cancel", role: .cancel) {}
        } message: {
            Text("In Settings, open Photos and choose Limited Access, then pick the photos Beebeeb Drive may see.")
        }
    }

    private var accessText: String {
        switch access {
        case .granted: "All photos"
        case .limited: "Selected photos"
        case .denied: "None"
        case .notAsked: "Not asked yet"
        case nil: ""
        }
    }

    /// With limited access iOS has its picker; with full access the limit is set in iOS Settings.
    private func select() {
        guard !saving else { return }
        saving = true
        Task {
            do {
                switch access {
                case .limited:
                    try await services.system.pickMorePhotos()
                    // None of the chosen albums can be seen: the photos picked here are the new choice.
                    var next = services.backup.settings
                    if next.albums?.isEmpty == true {
                        next.albums = nil
                        try await services.backup.update(next)
                    }
                case .notAsked: _ = try await services.system.ask(.photos)
                default: limit = true
                }
                access = try await services.system.permission(.photos)
            } catch { router.fail(error) }
            saving = false
        }
    }

    private func save(_ albums: [String]?) {
        guard !saving, albums != services.backup.settings.albums else { return }
        saving = true
        Task {
            do {
                var next = services.backup.settings
                next.albums = albums
                try await services.backup.update(next)
            } catch { router.fail(error, "Couldn't save.") }
            saving = false
        }
    }
}
