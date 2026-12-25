import BeebeebUIKit
import DriveCore
import SwiftUI

/// The messages that say something failed. Core's toast has no kind of its own.
@MainActor private enum Failed { static var ids: Set<UUID> = [] }

public extension Router {
    /// The red message (0109): what failed and how to fix it. `retry` is its "Try again".
    func failed(_ text: String, retry: (@MainActor () -> Void)? = nil) {
        toast(text, undo: retry)
        if let id = message?.id { Failed.ids.insert(id) }
    }

    /// Signed out: a message of the account that left does not show for the next one, least of all its Undo. One that
    /// came with the sign-out itself has not been on screen yet and stays.
    func forgetMessage() {
        if let message, message.undo != nil || message.id == ToastHost.shownOpen { self.message = nil }
    }

    /// `failed` for an error; `what` names what did not work ("Couldn't rename."). A cancelled Face ID prompt has no
    /// text and says nothing.
    func fail(_ error: Error, _ what: String? = nil, retry: (@MainActor () -> Void)? = nil) {
        guard let words = error.words else { return }
        let offline = [.offline, .unreachable].contains((error as? DriveError)?.kind)
        let why = offline && what != nil ? "Check your connection." : words
        failed(what.map { "\($0) \(why)" } ?? why, retry: retry)
    }
}

/// `Router.message` as the dark pill (0107, 0108) or the red one (0109). Only Shell uses it, at the bottom of the screen.
public struct ToastHost: View {
    @Environment(\.services) private var services
    @Environment(Router.self) private var router
    /// The last toast shown while the app was open. It may name a file, so it does not follow onto the lock screen.
    @MainActor fileprivate static var shownOpen: UUID?
    let lift: CGFloat
    /// `lift`: room to leave for the tab bar.
    public init(lift: CGFloat = 0) { self.lift = lift }
    private var open: Bool { if case .open = services.session.state { true } else { false } }

    public var body: some View {
        ZStack {
            if let toast = router.message, !toast.text.isEmpty, open || toast.id != Self.shownOpen {
                let failed = Failed.ids.contains(toast.id)
                Pill(text: toast.text, failed: failed, action: toast.undo.map { undo in
                    (failed ? "Try again" : "Undo", { router.message = nil; undo() })
                })
                .padding(.horizontal, 16).padding(.bottom, Space.sm + lift)
                .transition(.move(edge: .bottom).combined(with: .opacity))
                .task(id: toast.id) {
                    if open { Self.shownOpen = toast.id }
                    AccessibilityNotification.Announcement(toast.text).post()
                    // A done message goes after 2 seconds, a long one a little later.
                    let seconds: Double = failed ? 8 : toast.undo != nil ? 5 : toast.text.count > 40 ? 4 : 2
                    try? await Task.sleep(for: .seconds(seconds))
                    if !Task.isCancelled { router.message = nil }
                }
            }
        }
        .animation(.default, value: router.message?.id)
    }
}

private struct Pill: View {
    @Environment(\.theme) private var t
    let text: String
    let failed: Bool
    let action: (title: String, run: @MainActor () -> Void)?
    var body: some View {
        HStack(spacing: Space.md) {
            // As many lines as it takes: a list of what stayed behind is not cut off.
            Text(text).font(.subheadline).foregroundStyle(.white).fixedSize(horizontal: false, vertical: true)
                .frame(maxWidth: .infinity, alignment: .leading)
            if let action {
                Button(action: action.run) { Text(action.title).font(.subheadline.weight(.semibold)) }
                    .buttonStyle(.borderless).tint(failed ? .white : .solid(light: 0xF5B800, dark: 0xF5B800))
            }
        }
        .padding(.horizontal, 16).padding(.vertical, 12)
        .background(failed ? Color.solid(light: 0xD70015, dark: 0xFF453A) : Color.solid(light: 0x000000, dark: 0x2C2C2E),
                    in: RoundedRectangle(cornerRadius: Radius.xl, style: .continuous))
        .shadow(color: .black.opacity(0.14), radius: 8, y: 2)
        .accessibilityElement(children: .contain)
    }
}
