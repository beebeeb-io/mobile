import BeebeebUIKit
import DriveCore
import DriveKit
import SwiftUI

/// What belongs to one level of the app: the router's next sheet or cover, else the message.
struct Layer: ViewModifier {
    @Environment(Router.self) private var router
    let level: Int
    /// The tab bar floats at the bottom of this level.
    var overTabs = false

    func body(content: Content) -> some View {
        content
            .overlay(alignment: .bottom) { if router.presented.count == level { Message(overTabs: overTabs) } }
            .sheet(item: item(fullScreen: false)) { PresentedScreen(level: level, route: $0.route) }
            .fullScreenCover(item: item(fullScreen: true)) { PresentedScreen(level: level, route: $0.route) }
    }

    private func item(fullScreen: Bool) -> Binding<Router.Presented?> {
        Binding(get: {
            guard router.presented.indices.contains(level), router.presented[level].fullScreen == fullScreen else { return nil }
            return router.presented[level]
        }, set: {
            // A sheet that closes because a cover took its place must not take the cover with it.
            if $0 == nil, router.presented.indices.contains(level), router.presented[level].fullScreen == fullScreen {
                router.presented.removeSubrange(level...)
            }
        })
    }
}

/// The message, clear of the tab bar, the upload bar and the viewer's bottom bar. Only this reads the upload queue.
private struct Message: View {
    @Environment(\.services) private var services
    @Environment(Router.self) private var router
    let overTabs: Bool

    var body: some View {
        ToastHost(lift: overTabs ? (services.transfers.items.contains(where: \.unfinished) ? 112 : 56) : overViewer)
    }

    /// The viewer's pill and its buttons, and the filmstrip when there is more than one (0608, 0610).
    private var overViewer: CGFloat {
        guard let top = router.presented.last, top.path.isEmpty, case .preview(let items, let start) = top.route,
              items.first(where: { $0.id == start })?.kind != .audio else { return 0 }
        return items.filter { !$0.isFolder }.count > 1 ? 168 : 100
    }
}

private struct PresentedScreen: View {
    @Environment(Router.self) private var router
    let level: Int
    let route: Route

    var body: some View {
        Group {
            // The Kit's screens and the entry screen bring their own navigation.
            if let own = KitScreens.view(route) { own } else if route == .entry { router.screen(route) } else { stack }
        }
        .modifier(Layer(level: level + 1))
    }

    private var stack: some View {
        NavigationStack(path: Binding(get: {
            router.presented.indices.contains(level) ? router.presented[level].path : []
        }, set: {
            if router.presented.indices.contains(level) { router.presented[level].path = $0 }
        })) {
            router.screen(route)
                .navigationDestination(for: Route.self) { router.screen($0) }
        }
    }
}

/// A lock that comes while the app is open lies over it, in a window above every sheet and alert. What is under it
/// stays: a text being written, a two-step key or a half-filled form is still there after the unlock.
struct Relock: ViewModifier {
    @Environment(\.services) private var services
    @Environment(\.scenePhase) private var phase
    @Environment(Router.self) private var router
    let locked: Bool
    @State private var window: UIWindow?
    /// The lock screen closes its router's sheets. Those under a relock must stay, so it gets a router of its own.
    @State private var spare = Router()

    func body(content: Content) -> some View {
        content
            .onChange(of: locked) { _, locked in if locked { cover() } else { uncover() } }
            // Signed out from the lock screen: what stayed behind is told by the app's own router.
            .onChange(of: spare.leftBehind) { _, left in if !left.isEmpty { (router.leftBehind, spare.leftBehind) = (left, []) } }
            // The window gets no scene phase by itself, and the lock screen asks for Face ID on it.
            .onChange(of: phase) { _, now in (window?.rootViewController as? UIHostingController<AnyView>)?.rootView = screen(now) }
    }

    private func screen(_ phase: ScenePhase) -> AnyView {
        AnyView(Themed { router.screen(.lock) }
            .environment(\.appServices, services).environment(spare).environment(\.scenePhase, phase))
    }

    private func cover() {
        guard window == nil else { return }
        // "Forgot password?" draws the entry screen through it.
        spare.screen = router.screen
        // No keyboard stays up over the lock, and VoiceOver reads nothing under it.
        for under in UIApplication.shared.connectedScenes.compactMap({ $0 as? UIWindowScene }).flatMap(\.windows) {
            under.endEditing(true)
            under.accessibilityElementsHidden = true
        }
        window = overlayWindow(.alert + 0.5, services.settings.theme, screen(phase))
    }

    private func uncover() {
        guard let shown = window else { return }
        shown.isHidden = true
        window = nil
        let others = shown.windowScene?.windows ?? []
        for under in others { under.accessibilityElementsHidden = false }
        others.first { $0.windowLevel == .normal }?.makeKey()
    }
}

/// The password question, in a window of its own: it can be asked while any screen has a sheet of its own open.
struct PasswordQuestion: ViewModifier {
    @Environment(\.services) private var services
    @Environment(Router.self) private var router
    @State private var window: UIWindow?

    func body(content: Content) -> some View {
        content.onChange(of: services.session.passwordQuestion, initial: true) { _, reason in
            window?.isHidden = true
            window = nil
            guard let reason else { return }
            window = overlayWindow(.alert, services.settings.theme, AnyView(Themed { PasswordHost(reason: reason) }
                .environment(\.appServices, services).environment(router)))
            window?.rootViewController?.view.backgroundColor = .clear
        }
    }
}

@MainActor private func overlayWindow(_ level: UIWindow.Level, _ theme: AppTheme, _ root: AnyView) -> UIWindow? {
    guard let scene = UIApplication.shared.connectedScenes.compactMap({ $0 as? UIWindowScene }).first else { return nil }
    let window = UIWindow(windowScene: scene)
    window.windowLevel = level
    window.overrideUserInterfaceStyle = UIUserInterfaceStyle(theme.scheme)
    window.rootViewController = UIHostingController(rootView: root)
    window.makeKeyAndVisible()
    return window
}

private struct PasswordHost: View {
    @Environment(\.services) private var services
    let reason: String
    @State private var shown = false

    var body: some View {
        Color.clear
            .sheet(isPresented: $shown, onDismiss: {
                // Closed without an answer: the question is still open.
                if services.session.passwordQuestion != nil { Task { try? await services.session.answerPassword(nil) } }
            }) {
                StepUpSheet(reason)
            }
            .onAppear { shown = true }
    }
}
