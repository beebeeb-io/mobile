import BeebeebUIKit
import DriveCore
import DriveKit
import SwiftUI

/// Asking a signed-in device to sign this iPhone in (DI-A07 to A10). Leaving the screen ends the request.
struct DeviceSignInView: View {
    /// Back to the sign-in form.
    let back: () -> Void
    @Environment(\.services) private var services
    @Environment(\.theme) private var t
    @State private var state: DeviceSignInState?
    /// The last code shown: it stays, dimmed, once it has expired.
    @State private var code: DeviceSignInCode?
    /// Seconds the code had when it came; the gauge counts down from it.
    @State private var lifetime: TimeInterval = 0
    /// Counted up to ask for a new code.
    @State private var attempt = 0
    @State private var opening = false
    @State private var error: String?
    @ScaledMetric(relativeTo: .title) private var tile: CGFloat = 72

    var body: some View {
        content
            .background(t.bg)
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .topBarLeading) {
                    Button(action: back) { Label("Sign in", systemImage: "chevron.left").labelStyle(.titleAndIcon) }
                }
            }
            // After the approval the only way on is "Open Drive".
            .toolbarVisibility(approved ? .hidden : .visible, for: .navigationBar)
            .task(id: attempt) {
                for await next in services.session.signInWithDevice() {
                    if case .waiting(let now, _) = next, now != code {
                        code = now
                        lifetime = max(0, now.expires.timeIntervalSinceNow)
                    }
                    state = next
                }
            }
            // The code is for someone who is picking up another device.
            .onAppear { UIApplication.shared.isIdleTimerDisabled = true }
            .onDisappear { UIApplication.shared.isIdleTimerDisabled = false }
    }

    private var approved: Bool { if case .approved = state { true } else { false } }

    @ViewBuilder private var content: some View {
        switch state {
        case .approved(let by):
            result("checkmark", green: true, "Approved",
                   "\(by ?? "Your other device") approved this iPhone. Nothing was typed, and your password stayed with you.") {
                Label {
                    VStack(alignment: .leading, spacing: 2) {
                        Text("Keys arrived encrypted for this device only").font(.subheadline.weight(.semibold))
                        Text("Beebeeb relayed them without being able to read them.").font(.footnote).foregroundStyle(t.textSecondary)
                    }
                    .frame(maxWidth: .infinity, alignment: .leading)
                } icon: {
                    Image(systemName: "lock").foregroundStyle(t.accentDeep)
                }
                .padding(Space.lg)
                .background(t.accentTint, in: RoundedRectangle(cornerRadius: Radius.xl))
                ErrorLine(text: error)
            } button: {
                PrimaryButton(title: "Open Drive", busy: opening, action: open).disabled(opening)
            }
        case .denied(let by):
            result("xmark", "Denied", "\(by ?? "The other device") said no. Nothing was signed in on this iPhone, and no keys were shared.") {
            } button: {
                PrimaryButton(title: "Ask again", action: again)
                otherWay
            }
        case .failed(let failure):
            result("exclamationmark.triangle", "Couldn't sign in",
                   failure.text.isEmpty ? "Ask again, or use your email and password." : failure.text) {
            } button: {
                PrimaryButton(title: "Ask again", action: again)
                otherWay
            }
        case .waiting(_, let reconnecting):
            waiting(expired: false, reconnecting: reconnecting)
        case .expired:
            waiting(expired: true, reconnecting: false)
        case nil:
            ProgressView().frame(maxWidth: .infinity, maxHeight: .infinity)
        }
    }

    /// How a request ended (A08, A09): the large tile and title, and the way on pinned at the bottom.
    private func result(_ symbol: String, green: Bool = false, _ title: String, _ text: String,
                        @ViewBuilder more: () -> some View, @ViewBuilder button: () -> some View) -> some View {
        ScrollView {
            VStack(spacing: Space.lg) {
                Image(systemName: symbol).font(.title).foregroundStyle(green ? t.greenText : t.textTertiary)
                    .frame(width: tile, height: tile)
                    .background(green ? t.greenTint : t.tile, in: RoundedRectangle(cornerRadius: tile / 4, style: .continuous))
                    .padding(.top, Space.xl).accessibilityHidden(true)
                VStack(spacing: Space.sm) {
                    Text(title).font(.largeTitle.bold()).accessibilityAddTraits(.isHeader)
                    Text(text).foregroundStyle(t.textSecondary)
                }
                .multilineTextAlignment(.center)
                more()
            }
            .padding(.horizontal, 20).padding(.bottom, Space.lg)
        }
        .safeAreaInset(edge: .bottom) { bottom(button) }
    }

    private func bottom(@ViewBuilder _ buttons: () -> some View) -> some View {
        VStack(spacing: Space.sm) { buttons() }
            .padding(.horizontal, 20).padding(.vertical, Space.sm)
            .frame(maxWidth: .infinity)
            .background(t.bg)
    }

    private var otherWay: some View {
        Button("Use email and password instead", action: back)
            .buttonStyle(.borderless).tint(t.textSecondary).frame(minHeight: 44)
    }

    private func waiting(expired: Bool, reconnecting: Bool) -> some View {
        ScrollView {
            VStack(spacing: Space.lg) {
                VStack(alignment: .leading, spacing: Space.sm) {
                    Text("Sign in with another device").font(.largeTitle.bold()).accessibilityAddTraits(.isHeader)
                    Text("On a phone or Mac where you're signed in to any Beebeeb app, open Account, then Approve a sign-in. Scan this code, then type the code below.")
                        .foregroundStyle(t.textSecondary)
                }
                .frame(maxWidth: .infinity, alignment: .leading)
                if expired {
                    Label {
                        VStack(alignment: .leading, spacing: 2) {
                            Text("This code expired").font(.subheadline.weight(.semibold))
                            Text("Nothing was signed in. Ask for a new code.").font(.footnote).foregroundStyle(t.textSecondary)
                        }
                        .frame(maxWidth: .infinity, alignment: .leading)
                    } icon: {
                        Image(systemName: "info.circle").foregroundStyle(t.redText)
                    }
                    .padding(Space.lg)
                    .background(t.redTint, in: RoundedRectangle(cornerRadius: Radius.xl))
                    .onAppear { AccessibilityNotification.Announcement("This code expired. Nothing was signed in.").post() }
                }
                if let code {
                    QRCode(Data(code.link.absoluteString.utf8), side: 180, label: "QR code that opens this request on your other device")
                        .opacity(expired ? 0.35 : 1)
                    Text(code.code).font(.largeTitle.monospaced().bold()).lineLimit(1).minimumScaleFactor(0.5)
                        .foregroundStyle(expired ? t.textSecondary : t.text)
                        // Letter by letter, in two groups.
                        .accessibilityLabel(code.code.split(separator: "-").map { $0.map(String.init).joined(separator: " ") }
                            .joined(separator: ", "))
                    HStack(spacing: Space.md) {
                        if !expired {
                            TimelineView(.periodic(from: .now, by: 1)) { clock in
                                let left = max(0, code.expires.timeIntervalSince(clock.date))
                                HStack(spacing: Space.sm) {
                                    Gauge(value: lifetime > 0 ? min(left / lifetime, 1) : 0) {}
                                        .gaugeStyle(.accessoryCircularCapacity).tint(t.text).scaleEffect(0.42)
                                        .frame(width: 26, height: 26).accessibilityHidden(true)
                                    Text("Expires in \(Duration.seconds(left).formatted(.time(pattern: .minuteSecond)))")
                                        .monospacedDigit().foregroundStyle(t.textSecondary)
                                }
                            }
                        }
                        HStack(spacing: Space.xs) {
                            if !expired { Circle().frame(width: 6, height: 6).accessibilityHidden(true) }
                            Text(expired ? "Expired" : reconnecting ? "Reconnecting..." : "Waiting for approval")
                        }
                            .font(.caption.weight(.semibold)).foregroundStyle(t.textSecondary)
                            .padding(.horizontal, Space.sm).padding(.vertical, Space.xs)
                            .background(t.badge, in: Capsule())
                    }
                    LabeledContent { Text(code.deviceName) } label: { Label("Asking as", systemImage: "iphone") }
                        .padding(Space.lg)
                        .background(t.card, in: RoundedRectangle(cornerRadius: Radius.xl))
                }
            }
            .padding(.horizontal, 20).padding(.bottom, Space.lg)
        }
        .safeAreaInset(edge: .bottom) {
            bottom {
                if expired { PrimaryButton(title: "Get a new code", action: again) }
                otherWay
            }
        }
    }

    private func again() {
        (state, code, lifetime, error) = (nil, nil, 0, nil)
        attempt += 1
    }

    /// The session state moves on by itself.
    private func open() {
        guard !opening else { return }
        opening = true
        error = nil
        Task {
            do { try await services.session.finishDeviceSignIn() } catch { self.error = error.words }
            opening = false
        }
    }
}
