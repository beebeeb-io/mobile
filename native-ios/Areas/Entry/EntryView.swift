import BeebeebUIKit
import DriveCore
import DriveKit
import SwiftUI

/// Everything before the app is open: what shows follows the session's state.
struct EntryView: View {
    @Environment(\.services) private var services
    @Environment(\.dismiss) private var dismiss
    /// "Sign in" on the unreachable page; it holds until the session is past that page.
    @State private var signInAnyway = false

    /// One view for both ways to the signed-out screens: what is typed stays when the state goes from one to the other.
    private var signedOut: Bool {
        switch services.session.state {
        case .signedOut: true
        case .unreachable: signInAnyway
        default: false
        }
    }

    var body: some View {
        Themed {
            // A real container: a modifier on a bare `switch` starts over with every case.
            ZStack {
                if signedOut { SignedOutView(signIn: signInAnyway) } else { page }
            }
            .replaceKeyQuestion()
            .onChange(of: services.session.state) { _, now in
                switch now {
                case .signedOut, .unreachable: break
                default: signInAnyway = false
                }
            }
        }
    }

    @ViewBuilder private var page: some View {
        switch services.session.state {
        case .unreachable(let error): UnreachableView(error: error) { signInAnyway = true }
        case .wait(let until): WaitView(until: until)
        case .storageError(let error): StorageErrorView(error: error)
        case .accountStep(let step): AccountStepView(step: step).id(step)
        // "Forgot password?" on the lock screen, which presents this.
        case .locked: RecoverView(email: services.session.accountEmail ?? "") { dismiss() }
        case .open(let account) where services.plan?.needsPlan == true: NeedsPlanView(email: account.email)
        default: SplashView()
        }
    }
}

/// Title and text that scroll, buttons pinned under them.
struct EntryPage<Content: View, Actions: View>: View {
    @Environment(\.theme) private var t
    @Environment(\.dynamicTypeSize) private var typeSize
    @ScaledMetric(relativeTo: .largeTitle) private var tile: CGFloat = 72
    /// A tile with this symbol heads the page; nil shows the Drive lockup.
    var symbol: String?
    let title: String
    let text: String
    @ViewBuilder var content: Content
    @ViewBuilder var actions: Actions

    /// The page with the tile (DI-0014) is plain white or black, the others grouped grey as the welcome is.
    private var page: Color { symbol == nil ? t.bg : t.surface }

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: Space.lg) {
                if let symbol {
                    Image(systemName: symbol).font(.title).foregroundStyle(t.textSecondary)
                        .frame(width: tile, height: tile)
                        .background(t.tile, in: RoundedRectangle(cornerRadius: tile / 4, style: .continuous))
                        .padding(.top, Space.xl).accessibilityHidden(true)
                } else {
                    Wordmark(app: "Drive", size: 36)
                }
                VStack(alignment: .leading, spacing: Space.sm) {
                    Text(title).font(.largeTitle.bold())
                        .accessibilityAddTraits(.isHeader).accessibilitySortPriority(1)
                    Text(text).foregroundStyle(t.textSecondary)
                }
                .padding(.top, symbol == nil ? Space.xxl : 0)
                content
                // With the largest text the buttons would cover the page when pinned.
                if typeSize.isAccessibilitySize { buttons }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            .padding(.horizontal, 20).padding(.vertical, Space.xl)
            .accessibilityElement(children: .contain)
        }
        .scrollDismissesKeyboard(.interactively)
        .safeAreaInset(edge: .bottom) {
            if !typeSize.isAccessibilitySize { buttons.padding(.horizontal, 20).padding(.vertical, 10).background(page) }
        }
        .background(page)
    }

    private var buttons: some View { VStack(spacing: Space.md) { actions }.frame(maxWidth: .infinity) }
}

/// The shared account screens fill one page and do not scroll: this lets them when large text or the keyboard leaves
/// too little room.
struct FillOrScroll<Content: View>: View {
    @ViewBuilder var content: Content

    var body: some View {
        GeometryReader { space in
            ScrollView { content.frame(minHeight: space.size.height) }
                .scrollBounceBehavior(.basedOnSize)
                .scrollDismissesKeyboard(.interactively)
        }
        .background(Color(.systemGroupedBackground))
    }
}

private struct SplashView: View {
    @Environment(\.theme) private var t
    @State private var slow = false

    var body: some View {
        VStack(spacing: Space.xl) {
            Wordmark(app: "Drive", size: 52)
            ProgressView()
            if slow { Text("Taking longer than usual...").font(.footnote).foregroundStyle(t.textSecondary) }
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .background(t.bg)
        .task { if (try? await Task.sleep(for: .seconds(5))) != nil { slow = true } }
    }
}

/// `retry` on a task of its own: it changes the state, so the screen that asked is gone before it is done and must not
/// cancel it.
@MainActor private func startAgain(_ session: any SessionService) async {
    _ = await Task { try? await session.retry() }.value
}

private struct UnreachableView: View {
    @Environment(\.services) private var services
    let error: DriveError
    let signIn: () -> Void
    @State private var busy = false
    @State private var report: String?

    private func retry() async {
        guard !busy else { return }
        busy = true
        await startAgain(services.session)
        busy = false
    }

    var body: some View {
        EntryPage(title: "Couldn't reach our servers", text: error.text) {
            if let report {
                DisclosureGroup("Diagnostics") {
                    Text(report).font(.footnote.monospaced()).frame(maxWidth: .infinity, alignment: .leading)
                }
            }
            Link("status.beebeeb.io", destination: URL(string: "https://status.beebeeb.io")!).font(.footnote).underline()
        } actions: {
            PrimaryButton(title: "Retry", busy: busy) { Task { await retry() } }
            GlassButton(title: "Sign in", action: signIn)
        }
        .task { report = try? await services.session.diagnostics() }
        .task {
            while (try? await Task.sleep(for: .seconds(30))) != nil { await retry() }
        }
    }
}

private struct WaitView: View {
    @Environment(\.services) private var services
    let until: Date
    @State private var busy = false

    private func retry() async {
        guard !busy else { return }
        busy = true
        await startAgain(services.session)
        busy = false
    }

    var body: some View {
        TimelineView(.periodic(from: .now, by: 1)) { clock in
            let left = max(0, Int(until.timeIntervalSince(clock.date).rounded(.up)))
            EntryPage(title: "Beebeeb is busy", text: "Too many requests from your network. Trying again in \(left) s.") {
            } actions: {
                PrimaryButton(title: "Retry", busy: busy) { Task { await retry() } }
            }
        }
        .task(id: until) {
            guard (try? await Task.sleep(for: .seconds(max(0, until.timeIntervalSinceNow)))) != nil else { return }
            await retry()
        }
    }
}

private struct StorageErrorView: View {
    @Environment(\.services) private var services
    @Environment(\.scenePhase) private var phase
    let error: DriveError
    @State private var busy = false

    private func retry() {
        guard !busy else { return }
        busy = true
        Task {
            await startAgain(services.session)
            busy = false
        }
    }

    var body: some View {
        StatePage(symbol: "lock.trianglebadge.exclamationmark", title: "Couldn't read this device's secure storage",
                  text: error.text, action: ("Try again", retry))
            .background(Color(.systemGroupedBackground))
            // The usual cause is a locked iPhone.
            .onChange(of: phase) { _, now in if now == .active { retry() } }
    }
}
