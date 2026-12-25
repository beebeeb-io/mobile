import BeebeebUIKit
import DriveCore
import DriveKit
import SwiftUI
import TipKit

/// Chooses by the session's state between everything before the app is open, the lock and the tabs.
struct ShellView: View {
    /// `covered` is a lock that came while the tabs were up: they stay, under the lock screen.
    private enum Stage { case entry, lock, tabs, covered }

    @Environment(\.services) private var services
    @Environment(\.scenePhase) private var phase
    @Environment(Router.self) private var router
    /// Links, quick actions and notification taps that wait until the app is open.
    @State private var waiting: [Route] = []
    @State private var unread: [String] = []
    @State private var filesReady = false
    @State private var tabsBuilt = false
    @State private var started = false
    /// The setup after the first sign-in: still to be shown, or on screen with the guide after it.
    @State private var setup = Setup.none

    private enum Setup { case none, due, open }

    private var stage: Stage {
        switch services.session.state {
        case .open: services.plan?.needsPlan == true ? .entry : .tabs
        case .locked: tabsBuilt ? .covered : .lock
        case .needsWords, .wordsNotConfirmed: .lock
        default: .entry
        }
    }

    var body: some View {
        Themed {
            // A container, not a Group: the modifiers below must not be made again when the stage changes.
            ZStack {
                switch stage {
                // Above the screen and not over it: its bar's buttons stay free.
                case .entry: VStack(spacing: 0) { BannerStack(.outside); router.screen(.entry) }
                case .lock: router.screen(.lock)
                case .tabs, .covered: Tabs()
                }
            }
            .modifier(Layer(level: 0, overTabs: stage == .tabs || stage == .covered))
        }
        .modifier(Relock(locked: stage == .covered))
        .modifier(PasswordQuestion())
        .preferredColorScheme(services.settings.theme.scheme)
        .onChange(of: phase) { _, now in
            // A Face ID question makes the app inactive: the lock screen and the App lock page stay behind it. The
            // app switcher's picture is taken in the background, and that is always covered.
            let bare = services.session.state == .locked || visible == .appLock
            PrivacyCover.set(now == .background || (now == .inactive && !bare), app: "Drive")
            if now != .inactive { askFiles() }
        }
        .onChange(of: services.system.filesAsked) { askFiles() }
        .onChange(of: stage) { old, now in enter(now, from: old) }
        .onChange(of: services.session.state) { old, now in
            if now == .signedOut { forget(since: old) }
        }
        .onChange(of: router.presented.isEmpty) { continueSetup() }
        .onChange(of: router.guideRequested) { _, asked in
            guard asked else { return }
            router.guideRequested = false
            startGuide(again: true)
        }
        // Skip and Done end the guide on Files (0401).
        .onChange(of: Guide.shared.running) { _, running in if !running, stage == .tabs { router.tab = .files } }
        .onChange(of: Guide.shared.step) { _, step in
            switch step {
            case .shared: showTabTip(.shared)
            case .photos: showTabTip(.photos)
            case .settings: showTabTip(.settings)
            default: break
            }
        }
        // A step with no button to point at is passed over: no files yet, so no row with a menu.
        .task(id: Guide.shared.step) {
            guard let step = Guide.shared.step, step == .add || step == .fileMenu else { return }
            try? await Task.sleep(for: .seconds(1.5))
            if !Task.isCancelled, !Guide.shared.hasAnchor(step) { Guide.shared.pass(step) }
        }
        .task {
            guard !started else { return }
            started = true
            try? Tips.configure()
            // The old app's data moves over before the stored session is read.
            _ = try? await services.takeover.run()
            try? await services.session.start()
        }
        .task {
            for await route in services.system.routes {
                waiting.append(route)
                if stage == .tabs { openWaiting() }
            }
        }
        .alert("Beebeeb Drive is ready in the Files app", isPresented: Binding(get: { filesReady && unread.isEmpty }, set: { filesReady = $0 })) {
            Button("Done", role: .cancel) {}
        } message: {
            Text("You can go back to Files now. Tap the Files link at the top left of the screen.")
        }
        .alert("Some items could not be read", isPresented: Binding(get: { !unread.isEmpty && stage == .tabs }, set: { if !$0 { unread = [] } })) {
            Button("OK", role: .cancel) {}
        } message: {
            Text(unread.joined(separator: "\n"))
        }
        .alert("Not everything was removed", isPresented: Binding(get: { !router.leftBehind.isEmpty }, set: { if !$0 { router.leftBehind = [] } })) {
            Button("OK", role: .cancel) {}
        } message: {
            Text(router.leftBehind.joined(separator: "\n"))
        }
    }

    private func continueSetup() {
        guard stage == .tabs, router.presented.isEmpty else { return }
        switch setup {
        case .none: return
        case .due:
            setup = .open
            router.cover(.firstRun)
        case .open:
            setup = .none
            startGuide()
        }
    }

    private func startGuide(again: Bool = false) {
        router.tab = .files
        router.paths[.files] = []
        Task { await Guide.shared.start(photosBackup: services.backup.settings.photos, again: again) }
    }

    private func showTabTip(_ tab: AppTab) {
        router.paths[tab] = []
        router.tab = tab
    }

    private func enter(_ now: Stage, from old: Stage) {
        tabsBuilt = now == .tabs || now == .covered
        switch now {
        case .covered: return
        case .entry, .lock:
            // Nothing stays on top of the lock or the sign-in screen. `ToastHost` keeps the app's own toasts off them.
            router.presented = []
        case .tabs:
            if old != .covered {
                // "Plan active" stays until its Done.
                if router.presented.contains(where: { $0.route == .paywall }) {
                    router.presented.removeAll { $0.route == .entry }
                } else {
                    router.presented = []
                }
                // The setup after the first sign-in, until it has been through once.
                setup = services.settings.firstRun.done ? .none : .due
                continueSetup()
                // What the old app left and nobody could read is told once, with the app open.
                Task { unread += (try? await services.takeover.run()) ?? [] }
            }
            openWaiting()
            askFiles()
        }
    }

    /// Signed out: the next account starts clean.
    private func forget(since old: SessionState) {
        BannerStack.forget()
        router.forgetMessage()
        Guide.shared.stop()
        setup = .none
        router.presented = []
        router.paths = [:]
        router.tab = .files
        switch old {
        // A link tapped before anyone was signed in still waits.
        case .starting, .unreachable, .wait, .storageError: break
        default: waiting = []
        }
    }

    /// The person who left does not need the way back any more: a request is then taken without a message.
    private func askFiles() {
        let away = UIApplication.shared.applicationState == .background
        guard away || stage == .tabs, services.system.takeFilesUnlockRequest() else { return }
        if !away { filesReady = true }
    }

    private func openWaiting() {
        let routes = waiting
        waiting = []
        for route in routes where route != visible {
            switch route {
            case .sharedTab: show(.shared)
            case .photosTab: show(.photos)
            case .settingsTab: show(.settings)
            case .requests:
                router.requestsAsked = true
                router.paths[.shared] = []
                show(.shared)
            case .search: show(.search)
            case .folder(let id, _):
                show(.files)
                // A document that is being written stays: the folder goes on top of it.
                if !router.paths[.files, default: []].contains(where: \.holdsWork) {
                    router.paths[.files] = id == nil ? [] : [route]
                } else if id != nil {
                    router.paths[.files]?.append(route)
                }
            case .preview, .document, .scan, .firstRun: router.cover(route)
            case .addMenu, .add, .newFile, .details, .share, .uploads, .conflicts, .conflict, .newRequest, .receivedLink, .paywall,
                 .gettingReady: router.present(route)
            case .folderPicker, .entry, .lock: break
            default:
                // The Kit's sheets have no stack of their own to push on.
                if let top = router.presented.last?.route, KitScreens.view(top) != nil { router.present(route) } else { router.push(route) }
            }
        }
    }

    /// The route of the screen on top; nil on a tab's root.
    private var visible: Route? {
        if let top = router.presented.last { top.path.last ?? top.route } else { router.paths[router.tab]?.last }
    }

    private func show(_ tab: AppTab) {
        // A notification tap does not throw away what is being written or set up: the tab changes behind it.
        if !router.presented.contains(where: { $0.route.holdsWork || $0.path.contains(where: \.holdsWork) }) { router.presented = [] }
        router.tab = tab
    }
}

private extension Route {
    /// Closing it would lose something the person is in the middle of.
    var holdsWork: Bool {
        switch self {
        case .document, .scan, .newFile, .newRequest, .firstRun: true
        default: false
        }
    }
}

private struct Tabs: View {
    @Environment(Router.self) private var router
    /// Written by `Attention`, so that a backup's progress does not redraw the tabs and every list under them.
    @State private var attention = false

    var body: some View {
        @Bindable var router = router
        TabView(selection: $router.tab) {
            // iOS's own tab icons at the size iOS gives every one of them: no image, frame, scale or font of our own.
            Tab("Files", systemImage: "folder.fill", value: AppTab.files) { stack(.files, .folder(nil)) }
            Tab("Shared", systemImage: "person.2.fill", value: AppTab.shared) { stack(.shared, .sharedTab, tip: .shared) }
            Tab("Photos", systemImage: "photo.fill", value: AppTab.photos) { stack(.photos, .photosTab, tip: .photos) }
            Tab("Settings", systemImage: "gearshape.fill", value: AppTab.settings) { stack(.settings, .settingsTab, tip: .settings) }
                .badge(attention ? Text("!") : nil)
            Tab("Search", systemImage: "magnifyingglass", value: AppTab.search, role: .search) {
                stack(.search, .search)
            }
        }
        .tabViewSearchActivation(.searchTabSelection)
        .modifier(Uploading())
        .modifier(Attention(on: $attention))
    }

    private func stack(_ tab: AppTab, _ root: Route, tip step: GuideTip.Step? = nil) -> some View {
        // The offline line stands on Files, Shared and Photos (0101).
        let page: BannerPage = tab == .settings || tab == .search ? .other : .list
        return NavigationStack(path: Binding(get: { router.paths[tab] ?? [] }, set: { router.paths[tab] = $0 })) {
            router.screen(root)
                .safeAreaInset(edge: .top, spacing: 0) { BannerStack(page) }
                .safeAreaInset(edge: .bottom) {
                    // A tab item takes no popover: the guide's tab tips stand above the bar. Without an arrow: it is
                    // centred, which is where the Photos tab is, and the selected tab already marks the place.
                    if let tip = Guide.shared.tip, tip.step == step {
                        TipView(tip).guideTipStyle().padding(.horizontal)
                    }
                }
                .navigationDestination(for: Route.self) {
                    router.screen($0).safeAreaInset(edge: .top, spacing: 0) { BannerStack(page) }
                }
        }
    }
}

/// Uploads stay in sight on every tab (0426). A modifier of its own: progress redraws this and not the tabs.
private struct Uploading: ViewModifier {
    @Environment(\.services) private var services

    func body(content: Content) -> some View {
        content.tabViewBottomAccessory(isEnabled: services.transfers.items.contains(where: \.unfinished)) { UploadBar() }
    }
}

/// Backups that failed, or storage close to full.
private struct Attention: ViewModifier {
    @Environment(\.services) private var services
    @Binding var on: Bool

    private var now: Bool {
        if services.backup.status.failed > 0 { return true }
        guard let plan = services.plan, plan.limit > 0 else { return false }
        return Double(plan.used) >= 0.8 * Double(plan.limit)
    }

    func body(content: Content) -> some View {
        content.onChange(of: now, initial: true) { _, now in on = now }
    }
}

private struct UploadBar: View {
    @Environment(\.services) private var services
    @Environment(\.theme) private var t
    @Environment(Router.self) private var router

    var body: some View {
        let items = services.transfers.items
        let open = items.filter(\.unfinished)
        let moving = open.filter(\.moving)
        let paused = open.contains { $0.state == .paused }
        let waiting = open.contains { $0.state == .waitingForWifi }
        let done = items.count - open.count
        let total = done + moving.count
        let part = (Double(done) + moving.reduce(0) { $0 + $1.progress }) / Double(max(total, 1))
        let left = moving.reduce(Int64(0)) { $0 + Int64(Double($1.size ?? 0) * (1 - min(max($1.progress, 0), 1))) }
        let title = !moving.isEmpty ? "Uploading \(min(done + 1, total)) of \(total)"
            : paused ? "Uploads paused"
            : waiting ? "Waiting for Wi-Fi"
            : "\(open.count) \(open.count == 1 ? "upload" : "uploads") failed"
        Button { router.present(.uploads) } label: {
            HStack(spacing: 12) {
                Group {
                    if !moving.isEmpty {
                        Gauge(value: min(max(part, 0), 1)) {}
                            .gaugeStyle(.accessoryCircularCapacity).tint(t.text).scaleEffect(0.42)
                    } else {
                        Image(systemName: paused ? "pause.circle" : waiting ? "wifi" : "exclamationmark.circle")
                    }
                }
                .frame(width: 26, height: 26)
                .accessibilityHidden(true)
                VStack(alignment: .leading, spacing: 0) {
                    Text(title).font(.subheadline.weight(.semibold))
                    if left > 0 {
                        Text("\(left.formatted(.byteCount(style: .file))) left").font(.caption).foregroundStyle(t.textSecondary)
                    }
                }
                Spacer(minLength: 0)
                Image(systemName: "chevron.forward").font(.footnote.weight(.semibold)).foregroundStyle(Color(.tertiaryLabel))
                    .accessibilityHidden(true)
            }
            .padding(.horizontal)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        // The bar has one height whatever the text size.
        .dynamicTypeSize(...DynamicTypeSize.accessibility1)
    }
}

extension UploadItem {
    var moving: Bool { state == .waiting || state == .preparing || state == .sending }
    /// Still to be done or looked at: paused and failed uploads keep the bar.
    var unfinished: Bool { state != .done }
}

extension AppTheme {
    var scheme: ColorScheme? {
        switch self {
        case .system: nil
        case .light: .light
        case .dark: .dark
        }
    }
}
