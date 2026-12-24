import BeebeebUIKit
import DriveCore
import DriveKit
import LocalAuthentication
import Photos
import SwiftUI

private enum Step: Int { case ready, lock, photos, previews, contacts, files, notifications, done }

/// The setup after the first sign-in (0201 to 0208). Every step can be skipped; iOS asks for something only after a tap.
struct FirstRunView: View {
    @Environment(\.services) private var services
    @Environment(Router.self) private var router
    @Environment(\.scenePhase) private var scenePhase
    @Environment(\.openURL) private var openURL
    @Environment(\.theme) private var t
    @ScaledMetric(relativeTo: .title) private var tile: CGFloat = 72

    /// Kept for the scene: iOS ends the app when an access is changed in its Settings.
    @SceneStorage("firstRun.step") private var step = Step.lock
    /// Photos access was off; allowing it goes on by itself.
    @SceneStorage("firstRun.photosBlocked") private var photosBlocked = false
    @SceneStorage("firstRun.selectedPhotos") private var selectedOnly = false
    /// Off, so Wi-Fi only, until the person turns it on (0203).
    @SceneStorage("firstRun.mobileData") private var mobileData = false
    /// Whose setup the scene keeps; empty once it was closed.
    @SceneStorage("firstRun.owner") private var owner = ""

    @State private var busy = false
    @State private var error: String?
    /// What a refusal left to do in iOS Settings.
    @State private var refused = false
    @State private var lockName = "Face ID"
    @State private var lockChoice: Bool?
    @State private var delayChoice: Int?
    @State private var photos: PermissionState?
    /// With `.limited`: how many photos Beebeeb may read.
    @State private var sharedPhotos = 0
    @State private var notifications = PermissionState.notAsked
    @State private var savedPreviews: PreviewSettings?
    @State private var previewChoice: PreviewSettings?
    @State private var usage: PreviewUsage?
    @State private var limitChoice: Double?
    @State private var applying: Task<Void, Never>?
    @State private var sample: (image: UIImage, preview: Int, original: Int64, settings: PreviewSettings)?

    private var backup: BackupSettings { services.backup.settings }
    private var previews: PreviewSettings? {
        if let previewChoice { return previewChoice }
        guard var shown = savedPreviews else { return nil }
        // Until previews were turned on once, the setup proposes 4K HEIC (0204).
        if !shown.enabled, !services.settings.firstRun.done { (shown.pixels, shown.format) = (3840, .heic) }
        return shown
    }
    /// Without Face ID or a passcode on this iPhone there is no lock, whatever the setting says.
    private var canLock: Bool { services.settings.canLock }
    private var locks: Bool { services.settings.lockOn && canLock }
    private var wantLock: Bool { canLock && lockChoice ?? true }
    /// The first setup proposes 5 minutes (0202); a setup opened again shows the saved delay.
    private var delay: Int { delayChoice ?? (services.settings.firstRun.done ? services.settings.lockDelay : 300) }
    /// iOS allows them and the app's own switch is on.
    private var notificationsOn: Bool { notifications == .granted && services.settings.notifications.push }
    private var denied: Bool { step == .photos && photos == .denied }
    private var filesOn: Bool { services.system.filesLocation && !services.system.filesLocationOff }

    var body: some View {
        ZStack {
            if step == .ready { ready } else { steps }
        }
        .toolbarVisibility(.hidden, for: .navigationBar)
        // Read again after a visit to iOS Settings or to a page pushed from the summary.
        .task(id: "\(step) \(scenePhase == .active)") { await refresh() }
        .onChange(of: step) { AccessibilityNotification.ScreenChanged().post() }
        .onChange(of: error) { if let error { AccessibilityNotification.Announcement(error).post() } }
        // The scene outlives a sign-out: never another account's step, nor the summary of a setup already closed.
        .onAppear {
            // Back from the compare screen: what was picked there.
            if let compared = router.comparedPreviews { (previewChoice, router.comparedPreviews) = (compared, nil) }
            guard case .open(let account) = services.session.state, owner != account.userID else { return }
            reset()
            owner = account.userID
        }
    }

    /// After a sign-up, before the first step (A44).
    private var ready: some View {
        let email = if case .open(let account) = services.session.state { account.email } else { "Your account" }
        return ScrollView {
            VStack(spacing: Space.lg) {
                Image(systemName: "checkmark").font(.title).foregroundStyle(t.greenText)
                    .frame(width: tile, height: tile)
                    .background(t.greenTint, in: RoundedRectangle(cornerRadius: tile / 4, style: .continuous))
                    .padding(.top, Space.xl).accessibilityHidden(true)
                VStack(spacing: Space.sm) {
                    Text("Your account is ready").font(.largeTitle.bold()).accessibilityAddTraits(.isHeader)
                    Text("\(email) works in Drive, Pass, VPN, Chat and Mail.").foregroundStyle(t.textSecondary)
                }
                .multilineTextAlignment(.center)
                card {
                    Image(systemName: "folder").foregroundStyle(t.text)
                        .frame(width: tile * 5 / 9, height: tile * 5 / 9)
                        .background(t.tile, in: RoundedRectangle(cornerRadius: tile / 8, style: .continuous))
                        .frame(maxHeight: .infinity)
                } text: {
                    Text("Next").font(.footnote).foregroundStyle(t.textSecondary)
                    Text("Set up Drive on this iPhone").fontWeight(.semibold)
                    Text("The app lock, photo backup and the Files app. About a minute.").foregroundStyle(t.textSecondary)
                }
                .background(t.card, in: RoundedRectangle(cornerRadius: Radius.xl, style: .continuous))
                .overlay(RoundedRectangle(cornerRadius: Radius.xl, style: .continuous).strokeBorder(t.cardBorder, lineWidth: 0.5))
                card {
                    Image(systemName: "lock").foregroundStyle(t.accentDeep)
                } text: {
                    Text("Encrypted on this iPhone").font(.subheadline.weight(.semibold))
                    Text("Your master key is the way back in if you lose your password and have no other signed-in device. Keep it somewhere safe.")
                        .font(.footnote).foregroundStyle(t.textSecondary)
                }
                .background(t.accentTint, in: RoundedRectangle(cornerRadius: Radius.xl, style: .continuous))
            }
            .padding(Space.xl)
        }
        .background(t.bg)
        .safeAreaInset(edge: .bottom) {
            PrimaryButton(title: "Set up Drive") { advance() }
                .padding(.horizontal, Space.xl).padding(.vertical, Space.sm).background(t.bg)
        }
    }

    private func card(@ViewBuilder _ mark: () -> some View, @ViewBuilder text: () -> some View) -> some View {
        HStack(alignment: .top, spacing: Space.md) {
            mark().accessibilityHidden(true)
            VStack(alignment: .leading, spacing: 2) { text() }
                .frame(maxWidth: .infinity, alignment: .leading)
        }
        // As tall as its words: the mark may centre on them.
        .fixedSize(horizontal: false, vertical: true)
        .padding(Space.lg)
        .accessibilityElement(children: .combine)
    }

    private var steps: some View {
        List {
            Group {
                head
                switch step {
                case .ready: EmptyView()
                case .lock: lockRows
                case .photos: if denied { deniedRows } else { photoRows }
                case .previews: previewRows
                case .contacts: contactRows
                case .files: fileRows
                case .notifications: EmptyView()
                case .done: doneRows
                }
            }
            .listRowInsets(.horizontal, Space.xl)
            // The board's lines run over the whole width, also beside an icon.
            .alignmentGuide(.listRowSeparatorLeading) { _ in 0 }
            .alignmentGuide(.listRowSeparatorTrailing) { $0.width }
        }
        .listStyle(.plain)
        .scrollContentBackground(.hidden)
        .background(t.surface)
        // Each step starts at the top.
        .id(step)
        .safeAreaInset(edge: .bottom) {
            VStack(spacing: Space.xs) {
                // Here and not in the list, where it could sit below the fold.
                ErrorLine(text: error)
                if refused { Button("Open iOS Settings") { services.system.openSettings() }.buttonStyle(.borderless) }
                footer
            }
            .padding(.horizontal, Space.xl).padding(.vertical, Space.sm).background(t.surface)
        }
    }

    // MARK: Head

    private var head: some View {
        // 0204 has a smaller head, so that the step fits without scrolling.
        let compact = step == .previews
        return VStack(alignment: .leading, spacing: Space.md) {
            StepProgress(step: step.rawValue, of: Step.done.rawValue, count: false)
            // 0208 has no "Skip setup" but keeps its room.
            Button { go(.done) } label: {
                Text("Skip setup").font(.subheadline).frame(minHeight: 44).contentShape(Rectangle())
            }
            .buttonStyle(.borderless).tint(t.textSecondary).disabled(busy || step == .done)
            .padding(.vertical, -Space.md)
            .frame(maxWidth: .infinity, alignment: .trailing)
            .opacity(step == .done ? 0 : 1).accessibilityHidden(step == .done)
            if let symbol {
                Image(systemName: symbol).font(.title).foregroundStyle(t.textSecondary)
                    .frame(width: tile, height: tile)
                    .background(t.tile, in: RoundedRectangle(cornerRadius: tile / 4, style: .continuous))
                    .padding(.top, Space.sm)
                    .accessibilityHidden(true)
            }
            Text(title).font(compact ? .title.bold() : .largeTitle.bold()).accessibilityAddTraits(.isHeader)
                .padding(.top, compact ? 0 : Space.sm)
            Text(subtitle).font(compact ? .subheadline : .body).foregroundStyle(t.textSecondary)
        }
        .padding(.bottom, Space.sm)
        .listRowSeparator(.hidden, edges: .top)
        .listRowSeparator([.lock, .contacts].contains(step) ? .visible : .hidden, edges: .bottom)
    }

    private var symbol: String? {
        switch step {
        case .lock: "lock.fill"
        case .photos: "photo.fill"
        case .contacts: "person.2.fill"
        case .notifications: "bell"
        case .ready, .previews, .files, .done: nil
        }
    }

    private var title: String {
        switch step {
        case .ready: ""
        case .lock: "Lock Beebeeb Drive"
        case .photos: denied ? "Photo access is off" : "Back up your photos"
        case .previews: "Thumbnails and previews"
        case .contacts: "Contacts and calendar"
        case .files: filesOn ? "Beebeeb Drive is on in Files" : "Turn on Beebeeb Drive in Files"
        case .notifications: "Stay informed"
        case .done: "You're set up"
        }
    }

    private var subtitle: String {
        switch step {
        case .ready:
            ""
        case .lock:
            canLock ? "Ask for \(lockName) when you open the app, so nobody else can look through your files on this iPhone."
                : "Set up Face ID or an iPhone passcode in iOS Settings to lock Beebeeb Drive."
        case .photos:
            denied ? "Beebeeb Drive can't see your photos, so nothing was backed up. Allow access in iOS Settings, or skip this and turn it on later in Settings, then Backups."
                : "Your photos and videos are encrypted on this iPhone before they upload."
        case .previews: "Photos open instantly from a saved preview, instead of downloading the full original."
        case .contacts: "Keep encrypted copies, so you can restore them on a new phone."
        case .files:
            filesOn ? "Your files are in Apple's Files app, and in the file pickers of other apps. There is nothing to do."
                : "See your Beebeeb Drive files in Apple's Files app, and in the file pickers of other apps."
        case .notifications: "Get told when a backup finishes, or when someone signs in to your account. No marketing, ever."
        case .done: "You can change any of this later in Settings."
        }
    }

    // MARK: Steps

    @ViewBuilder private var lockRows: some View {
        Toggle(isOn: Binding(get: { wantLock }, set: { lockChoice = $0 })) {
            fact("App lock", "Your iPhone passcode works if \(lockName) doesn't")
        }
        .inkSwitch().disabled(busy || !canLock)
        if wantLock {
            VStack(alignment: .leading, spacing: Space.sm) {
                Text("Lock again after").font(.footnote).foregroundStyle(t.textSecondary)
                Picker("Lock again after", selection: Binding(get: { delay }, set: { delayChoice = $0 })) {
                    // A delay set in Settings that is not one of these four stays in the list.
                    ForEach(Set([0, 300, 1800, 3600, delay]).sorted(), id: \.self) {
                        Text($0 == 0 ? "Immediately" : "\($0 / 60) min").tag($0)
                    }
                }
                .pickerStyle(.segmented).disabled(busy)
            }
            .listRowSeparator(.hidden)
        }
        // A new backup only starts under the lock where that was allowed.
        note((backup.whileLocked ? "Backups keep running while the app is locked. " : "") + "The Files app follows your iPhone's own lock.")
        if services.settings.lockOn && canLock {
            note("Not now leaves app lock on. You can change it any time in Settings, under App lock.")
        }
    }

    @ViewBuilder private var photoRows: some View {
        // With limited access only the selected photos can be backed up, whatever was tapped before.
        let limited = photos == .limited
        VStack(spacing: Space.sm) {
            ChoiceCard("All photos", detail: "Everything, including new photos. Recommended.",
                       selected: !(limited || (!backup.photos && selectedOnly))) {
                selectedOnly = false
                if limited { services.system.openSettings() }
            }
            ChoiceCard("Selected photos", detail: "Only the ones you pick. You can add more later.",
                       selected: limited || (!backup.photos && selectedOnly)) {
                if !backup.photos { selectedOnly = true } else if !limited { services.system.openSettings() }
            }
        }
        .disabled(busy)
        .listRowSeparator(.hidden, edges: .top)
        Toggle(isOn: Binding(get: { backup.photos ? !backup.wifiOnly : mobileData }, set: setMobileData)) {
            fact("Use mobile data", "Off means photos upload on Wi-Fi only")
        }
        .inkSwitch().disabled(busy)
        if limited {
            note("Only \(sharedPhotos.formatted()) \(sharedPhotos == 1 ? "photo is" : "photos are") shared with Beebeeb Drive right now.")
        }
        note("Deleting a photo from your iPhone keeps its backup.")
    }

    @ViewBuilder private var deniedRows: some View {
        NumberedSteps(["Open iOS Settings", "Tap Photos", "Choose Full Access"])
        note("Come back to Beebeeb Drive afterwards: this step sees the change and goes on by itself.")
    }

    @ViewBuilder private var previewRows: some View {
        sampleTile
        if let previews {
            VStack(alignment: .leading, spacing: Space.sm) {
                Text("Preview size").font(.footnote).foregroundStyle(t.textSecondary)
                Picker("Preview size", selection: Binding(get: { previews.pixels }, set: {
                    var next = previews
                    next.pixels = $0
                    previewChoice = next
                })) {
                    ForEach(PreviewSettings.sizes, id: \.pixels) { Text($0.name).tag($0.pixels) }
                }
                Text("Format").font(.footnote).foregroundStyle(t.textSecondary)
                Picker("Format", selection: Binding(get: { previews.format }, set: {
                    var next = previews
                    next.format = $0
                    previewChoice = next
                })) {
                    Text("HEIC").tag(PreviewSettings.Format.heic)
                    Text("JPEG").tag(PreviewSettings.Format.jpeg)
                }
            }
            .pickerStyle(.segmented)
            .listRowSeparator(.hidden, edges: .top)
            space
        }
    }

    private var sampleTile: some View {
        t.tile
            .frame(height: 136)
            // In an overlay: a very wide or tall picture must not size the row or take taps outside it.
            .overlay {
                if let sample {
                    Image(uiImage: sample.image).resizable().scaledToFill().allowsHitTesting(false)
                } else {
                    Image(systemName: "photo").font(.largeTitle).foregroundStyle(t.textTertiary)
                }
            }
            .accessibilityHidden(true)
            .overlay(alignment: .bottomLeading) {
                if let sample {
                    Text("\(sample.settings.name) · \(bytes(sample.preview)), original \(bytes(sample.original))")
                        .font(.footnote).foregroundStyle(.white)
                        .padding(.horizontal, Space.md).padding(.vertical, Space.xs)
                        .background(.black.opacity(0.6), in: Capsule())
                        .padding(Space.md)
                }
            }
            .overlay(alignment: .topTrailing) {
                if sample != nil {
                    Button("Compare", action: compare)
                        .buttonStyle(.glass).padding(Space.sm)
                }
            }
            .clipShape(RoundedRectangle(cornerRadius: Radius.xl, style: .continuous))
            // The photo opens the compare too (0209).
            .contentShape(Rectangle())
            .onTapGesture { if sample != nil { compare() } }
            .listRowSeparator(.hidden)
            .task(id: "\(String(describing: previews)) \(String(describing: photos))") { await loadSample() }
    }

    private func compare() {
        router.comparedPreviews = previews
        router.push(.photoCompare)
    }

    @ViewBuilder private var space: some View {
        let allowed = photos?.allows == true
        VStack(alignment: .leading, spacing: Space.sm) {
            if let usage {
                let range = usage.cacheLimitRange
                let limit = limitChoice ?? Double(min(max(usage.cacheLimit, range.lowerBound), range.upperBound))
                LabeledContent { Text(room(limit)).foregroundStyle(t.text) } label: { Text("Space on this iPhone") }
                    .fontWeight(.semibold)
                    .accessibilityElement(children: .combine)
                if range.lowerBound < range.upperBound {
                    let bounds = Double(range.lowerBound)...Double(range.upperBound)
                    // Whole gigabytes, without the tick marks a slider with a step draws.
                    let whole = { (value: Double) in min(max((value / 0x4000_0000).rounded() * 0x4000_0000, bounds.lowerBound), bounds.upperBound) }
                    Slider(value: Binding(get: { limit }, set: { limitChoice = whole($0) }), in: bounds) { Text("Space on this iPhone") }
                        .tint(t.text).disabled(busy)
                        .accessibilityValue(room(limit))
                }
                if allowed, let estimate = usage.estimatedBytes, usage.photos > 0 {
                    Text(Double(estimate) <= limit ? "All \(usage.photos.formatted()) photos fit, about \(bytes(estimate))"
                         : "About \(Int(Double(usage.photos) * limit / Double(estimate)).formatted()) of \(usage.photos.formatted()) photos fit")
                        .font(.subheadline.weight(.medium))
                    Text("Also about \(bytes(estimate)) in your Beebeeb storage.").font(.footnote).foregroundStyle(t.textSecondary)
                }
            }
            if !allowed {
                Text("Allow Photos access to see an estimate.").font(.footnote).foregroundStyle(t.textSecondary)
            } else if usage?.estimatedBytes == nil || usage?.photos == 0 {
                Text("No estimate yet.").font(.footnote).foregroundStyle(t.textSecondary)
            }
        }
        .listRowSeparator(.hidden, edges: .bottom)
    }

    @ViewBuilder private var contactRows: some View {
        Group {
            Toggle(isOn: categoryToggle(\.contacts, .contacts, "Contacts")) {
                tiled("Contacts", "Back up your contacts", "person.2.fill")
            }
            Toggle(isOn: categoryToggle(\.calendar, .calendar, "Calendar")) {
                tiled("Calendar", "Back up your calendars and events", "calendar")
            }
        }
        .inkSwitch().disabled(busy)
        note("iOS asks for access when you turn one on. \(BackupSettings.copiesLeaveOut)")
    }

    @ViewBuilder private var fileRows: some View {
        if !filesOn { NumberedSteps(["Open the Files app", "Tap Browse, then ⋯ and Edit", "Turn on Beebeeb Drive, then tap Done"]) }
        // A picture of the list in the Files app, not something to use.
        VStack(alignment: .leading, spacing: Space.sm) {
            Text("Edit").font(.title3.bold())
            ForEach(["iCloud Drive", "On My iPhone", "Beebeeb Drive"], id: \.self) { name in
                Divider()
                Toggle(isOn: .constant(true)) {
                    Label {
                        Text(name).foregroundStyle(name == "Beebeeb Drive" ? t.text : t.textSecondary)
                    } icon: {
                        if name == "Beebeeb Drive" {
                            BrandTile(side: 22)
                        } else {
                            Image(systemName: "folder.fill").foregroundStyle(t.textSecondary)
                        }
                    }
                }
                .inkSwitch()
            }
        }
        .padding(14)
        .background(t.card, in: RoundedRectangle(cornerRadius: Radius.xl, style: .continuous))
        .allowsHitTesting(false)
        .accessibilityHidden(true)
        .listRowSeparator(.hidden)
    }

    @ViewBuilder private var doneRows: some View {
        doneRow("App lock", locks ? "On" : "Off", .appLock, first: true)
        doneRow("Photo backup", backup.photos ? backup.wifiOnly ? "On, Wi-Fi only" : "On" : "Off", .settingsPage(.backups))
        doneRow("Previews", savedPreviews.map { $0.enabled ? $0.name : "Off" }, .photoPreviews)
        doneRow("Contacts", backup.contacts ? "On" : "Off", .settingsPage(.backups))
        doneRow("Calendar", backup.calendar ? "On" : "Off", .settingsPage(.backups))
        doneRow("Files app", filesOn ? "On" : "Not on yet", .filesApp)
        doneRow("Notifications", notificationsOn ? "On" : "Off", .settingsPage(.notifications), last: true)
        note("Your file list and thumbnails keep loading in the background.")
    }

    // MARK: Parts

    private func fact(_ title: String, _ text: String, font: Font = .footnote) -> some View {
        VStack(alignment: .leading, spacing: 2) {
            Text(title).fontWeight(.semibold)
            Text(text).font(font).foregroundStyle(t.textSecondary)
        }
        .padding(.vertical, Space.xs)
        .accessibilityElement(children: .combine)
    }

    private func tiled(_ title: String, _ text: String, _ symbol: String) -> some View {
        HStack(spacing: Space.md) {
            Image(systemName: symbol).foregroundStyle(t.textSecondary)
                .frame(width: tile / 2, height: tile / 2)
                .background(t.tile, in: RoundedRectangle(cornerRadius: tile / 8, style: .continuous))
                .accessibilityHidden(true)
            fact(title, text)
        }
    }

    private func note(_ text: String) -> some View {
        Text(text).font(.footnote).foregroundStyle(t.textSecondary).listRowSeparator(.hidden)
    }

    /// Opens that setting on top of the summary. `value` nil = not known.
    private func doneRow(_ title: String, _ value: String?, _ page: Route, first: Bool = false, last: Bool = false) -> some View {
        let top = first ? Radius.xl : 0, bottom = last ? Radius.xl : 0
        return SettingsRow(title, value: value) { router.push(page) }
            // 14 inside the card's edge.
            .listRowInsets(.horizontal, Space.xl + 14)
            .listRowSeparator(last ? .hidden : .visible, edges: .bottom)
            .listRowBackground(
                UnevenRoundedRectangle(topLeadingRadius: top, bottomLeadingRadius: bottom, bottomTrailingRadius: bottom,
                                       topTrailingRadius: top, style: .continuous)
                    .fill(t.card).padding(.horizontal, Space.xl))
    }

    // MARK: Buttons

    @ViewBuilder private var footer: some View {
        switch step {
        case .ready:
            EmptyView()
        case .lock:
            PrimaryButton(title: "Continue", busy: busy) { saveLock() }
            secondary("Not now") { advance() }
        case .photos:
            if denied {
                PrimaryButton(title: "Open iOS Settings") { services.system.openSettings() }
                secondary("Not now") { advance() }
            } else if backup.photos {
                PrimaryButton(title: "Continue", busy: busy) { advance() }
                if photos == .limited { secondary("Choose photos") { choosePhotos() } }
            } else {
                PrimaryButton(title: "Turn on photo backup", busy: busy) { turnOnPhotos() }
                secondary("Not now") { advance() }
            }
        case .previews:
            PrimaryButton(title: "Continue", busy: busy) { savePreviews() }
            secondary("Not now") { advance() }
        case .contacts:
            PrimaryButton(title: "Continue", busy: busy) { advance() }
            secondary("Not now") { advance() }
        case .files:
            if filesOn {
                PrimaryButton(title: "Continue") { advance() }
                secondary("Open Files app") { openFiles() }
            } else {
                PrimaryButton(title: "Open Files app", busy: busy) { openFiles() }
                secondary("Not now") { advance() }
            }
        case .notifications:
            PrimaryButton(title: "Allow notifications", busy: busy) { allowNotifications() }
            secondary("Not now") { advance() }
        case .done:
            PrimaryButton(title: "Open my Beebeeb Drive") { finish() }
        }
    }

    private func secondary(_ title: String, action: @escaping @MainActor () -> Void) -> some View {
        Button(action: action) { Text(title).font(.headline).frame(maxWidth: .infinity, minHeight: 44) }
            .buttonStyle(.borderless).tint(t.textSecondary).disabled(busy)
    }

    // MARK: Actions

    private func go(_ next: Step) {
        error = nil
        refused = false
        step = next
    }

    private func advance() { go(Step(rawValue: step.rawValue + 1) ?? .done) }

    private func reset() {
        step = services.session.justSignedUp && !services.settings.firstRun.done ? .ready : .lock
        photosBlocked = false
        selectedOnly = false
        mobileData = false
    }

    private func run(_ work: @escaping @MainActor () async throws -> Void) {
        guard !busy else { return }
        busy = true
        error = nil
        refused = false
        Task {
            do { try await work() } catch { self.error = error.words }
            busy = false
        }
    }

    private func bytes(_ count: Int64) -> String { count.formatted(.byteCount(style: .file)) }
    private func bytes(_ count: Int) -> String { bytes(Int64(count)) }
    /// The space limit is set in binary gigabytes: 20 GB reads as 20 GB.
    private func room(_ count: Double) -> String { Int64(count).formatted(.byteCount(style: .memory)) }

    private func refresh() async {
        let context = LAContext()
        _ = context.canEvaluatePolicy(.deviceOwnerAuthentication, error: nil)   // `biometryType` is set by asking this
        lockName = context.biometryType == .touchID ? "Touch ID" : "Face ID"
        do {
            let photoAccess = try await services.system.permission(.photos)
            let alerts = try await services.system.permission(.notifications)
            guard !Task.isCancelled else { return }
            photos = photoAccess
            notifications = alerts
            countShared()
            if step == .photos {
                if photoAccess == .denied {
                    photosBlocked = true
                } else if photosBlocked, photoAccess.allows {
                    photosBlocked = false
                    if !backup.photos { turnOnPhotos() }
                }
            }
            if step == .done {
                // Not before the choice of step 4 is saved, or the old setting comes back over it.
                await applying?.value
                let saved = try? await services.photos.previewSettings()
                guard !Task.isCancelled else { return }
                if let saved { savedPreviews = saved }
            } else if step == .previews {
                let saved = try await services.photos.previewSettings()
                if !Task.isCancelled { savedPreviews = saved }
            }
        } catch {
            if !Task.isCancelled { self.error = error.words }
        }
    }

    /// Only under Selected Photos: what the person shared is a short list, so counting it is cheap.
    private func countShared() {
        if photos == .limited { sharedPhotos = PHAsset.fetchAssets(with: .image, options: nil).count }
    }

    /// The newest backed up picture with the chosen size and format, and the estimate for them. Without one the tile
    /// stays plain.
    private func loadSample() async {
        guard let settings = previews else { return }
        let numbers = try? await services.photos.usage(of: settings)
        if Task.isCancelled { return }
        usage = numbers
        sample = nil
        guard photos?.allows == true,
              let section = try? await services.photos.sections().first,
              let page = try? await services.photos.photos(section, after: nil),
              let picture = page.items.first(where: { $0.kind == .image || $0.kind == .raw }),
              let data = try? await services.photos.compare(picture.id, as: settings),
              let image = await UIImage(data: data.preview)?.byPreparingForDisplay(),
              !Task.isCancelled else { return }
        sample = (image, data.preview.count, picture.size, settings)
    }

    /// Turning the lock on or off, or making the delay longer, asks who you are first.
    private func saveLock() {
        guard canLock else { return advance() }
        let on = wantLock, seconds = delay
        run {
            let settings = services.settings
            if on != settings.lockOn || (on && seconds > settings.lockDelay) {
                do {
                    _ = try await LAContext().evaluatePolicy(.deviceOwnerAuthentication, localizedReason: "Change app lock")
                } catch let failure as LAError {
                    if ![.userCancel, .appCancel, .systemCancel].contains(failure.code) { error = "App lock is unchanged." }
                    return
                }
            }
            if on { settings.lockDelay = seconds }
            settings.lockOn = on
            advance()
        }
    }

    /// Before photo backup is on this is only remembered; turning it on saves it.
    private func setMobileData(_ on: Bool) {
        mobileData = on
        guard backup.photos else { return }
        run {
            var settings = backup
            settings.wifiOnly = !on
            try await services.backup.update(settings)
        }
    }

    private func turnOnPhotos() {
        run {
            let before = try await services.system.permission(.photos)
            let access = try await services.system.ask(.photos)
            photos = access
            guard access.allows else {
                photosBlocked = true
                return
            }
            // Full access cannot be narrowed from here: never back up everything when only some were meant.
            if selectedOnly, access != .limited {
                error = "iOS gave Beebeeb Drive all your photos. To back up only some, choose Limit Access in iOS Settings, or pick All photos."
                refused = true
                return
            }
            // A first ask under Limit Access has just shown iOS's own picker.
            if selectedOnly, before == .limited { try await services.system.pickMorePhotos() }
            countShared()
            var settings = backup
            settings.photos = true
            settings.wifiOnly = !mobileData
            try await services.backup.update(settings)
            advance()
        }
    }

    private func choosePhotos() {
        run {
            try await services.system.pickMorePhotos()
            photos = try await services.system.permission(.photos)
            countShared()
        }
    }

    private func savePreviews() {
        guard var chosen = previews, let saved = savedPreviews else { return advance() }
        chosen.enabled = true
        let limit = limitChoice
        run {
            if let limit { try await services.photos.setCacheLimit(Int64(limit)) }
            if chosen != saved {
                // Applying can take as long as making every preview, so the setup does not wait for it.
                let photos = services.photos, router = router
                applying = Task {
                    do { try await photos.apply(chosen) } catch {
                        savedPreviews = saved
                        router.fail(error, "Couldn't save the preview setting.")
                    }
                }
                savedPreviews = chosen
            }
            advance()
        }
    }

    private func categoryToggle(_ key: WritableKeyPath<BackupSettings, Bool>, _ permission: Permission, _ name: String) -> Binding<Bool> {
        Binding(get: { backup[keyPath: key] }, set: { on in
            run {
                if on, try await !services.system.ask(permission).allows {
                    error = "\(name) access was not allowed. You can allow it in iOS Settings."
                    refused = true
                    return
                }
                var settings = backup
                settings[keyPath: key] = on
                try await services.backup.update(settings)
            }
        })
    }

    private func openFiles() {
        run {
            if !services.system.filesLocation { try await services.system.setFilesLocation(true) }
            if let files = URL(string: "shareddocuments://") { openURL(files) }
        }
    }

    private func allowNotifications() {
        run {
            notifications = try await services.system.ask(.notifications)
            if notifications == .granted, !services.settings.notifications.push {
                var settings = services.settings.notifications
                settings.push = true
                try await services.settings.saveNotifications(settings)
            }
            advance()
        }
    }

    /// Marks the setup as done, with what is still off for the "Finish setup" card in Settings, and closes it.
    private func finish() {
        var remaining: Set<SetupItem> = []
        if !locks { remaining.insert(.appLock) }
        if !backup.photos { remaining.insert(.photoBackup) }
        if !backup.contacts { remaining.insert(.contacts) }
        if !backup.calendar { remaining.insert(.calendar) }
        if !notificationsOn { remaining.insert(.notifications) }
        services.settings.firstRun = FirstRunState(done: true, remaining: remaining)
        owner = ""
        // By route, so that a second tap cannot close or pop anything else.
        router.presented.removeAll { $0.route == .firstRun }
        router.tab = .files
    }
}
