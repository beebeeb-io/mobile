import BeebeebUIKit
import DriveCore
import DriveKit
import SwiftUI

/// Letting another device sign in (DI-A12 to A17): its code, what the request says, then the answer.
struct ApproveSignInView: View {
    private enum Stage: Equatable {
        case enter, review(ApprovalRequest), approved(ApprovalRequest), denied(ApprovalRequest), unknown, expired(handled: Bool)
    }

    @Environment(\.services) private var services
    @Environment(Router.self) private var router
    @Environment(\.theme) private var t
    @Environment(\.dynamicTypeSize) private var typeSize
    @State private var stage = Stage.enter
    /// What the person typed on the first screen; the review shows it again. Nothing else fills it.
    @State private var code = ""
    @State private var password = ""
    @State private var confirming = false
    @State private var busy = false
    /// The call that is running is an approval: only then does Approve spin.
    @State private var approving = false
    @State private var error: String?
    /// A Deny that did not arrive: the next Cancel leaves anyway, the request runs out by itself.
    @State private var denyFailed = false

    var body: some View {
        content
            .background(t.bg)
            .toolbar(.hidden, for: .tabBar)
            // Here and not in a binding: a field keeps showing a ninth character when the formatted code did not change.
            .onChange(of: code) { _, typed in
                error = nil
                code = Self.formatted(typed)
            }
    }

    @ViewBuilder private var content: some View {
        switch stage {
        case .enter: enter
        case .review(let request): review(request)
        case .approved(let request): approved(request)
        case .denied(let request): denied(request)
        case .unknown:
            Outcome(symbol: "exclamationmark.triangle", title: "Check your devices",
                    text: "No answer came back. The other device can be signed in already. If this was not you, sign it out.") {
                sessions("See devices and sessions")
            }
        case .expired(let handled):
            Outcome(symbol: "clock", title: handled ? "Already handled" : "This request expired",
                    text: handled ? "Another device already answered this request."
                        : "Requests last 5 minutes. Nothing was approved. If it was you, ask for a new code on the other device.") {
                GlassButton(title: "Done") { router.dismiss() }
            }
        }
    }

    private var enter: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: Space.lg) {
                Text("Type the code shown on the other device.").foregroundStyle(t.textSecondary)
                BBField(title: "Code (XXXX-XXXX)", text: $code, error: error, mono: true)
                    .keyboardType(.asciiCapable)
                    .submitLabel(.continue)
                    .onSubmit { lookUp() }
            }
            .padding(Space.xl)
        }
        .scrollDismissesKeyboard(.interactively)
        .safeAreaInset(edge: .bottom) {
            PrimaryButton(title: "Continue", busy: busy) { lookUp() }
                .disabled(Self.plain(code).count != 8)
                .padding(.horizontal, Space.xl).padding(.bottom, Space.sm)
        }
        .navigationTitle("Approve a sign-in")
        .navigationBarTitleDisplayMode(.large)
    }

    private func review(_ request: ApprovalRequest) -> some View {
        let device = request.device ?? "another device"
        let app = Self.appName(request.app)
        let matches = Self.plain(code) == Self.plain(request.code)
        return List {
            Section {
                VStack(alignment: .leading, spacing: Space.sm) {
                    Text("Allow \(app ?? "Beebeeb") on \(device)?")
                        .font(.largeTitle.bold()).accessibilityAddTraits(.isHeader)
                    Text("Someone asked to sign in to your Beebeeb account. Only approve it if that was you.")
                        .foregroundStyle(t.textSecondary)
                }
                .listRowBackground(Color.clear)
                .listRowInsets(EdgeInsets())
            }
            Section {
                if let country = request.country {
                    fact("Country", "globe", Locale(identifier: "en_GB").localizedString(forRegionCode: country) ?? country)
                }
                if !request.address.isEmpty {
                    fact("Network address", "waveform.path.ecg", request.address, mono: true)
                }
                if let date = request.requested {
                    fact("Asked at", "clock", date.formatted(date: .omitted, time: .standard), mono: true)
                }
            } header: {
                SectionHead("Measured by Beebeeb")
            }
            Section {
                fact("Name", "laptopcomputer", request.device ?? "Not given")
                fact("App", "folder", app ?? "Not given", mono: true)
            } header: {
                SectionHead("Reported by that device (it can be wrong)")
            }
            Section {
                BBField(title: "Code shown on that screen", text: $code, mono: true)
                    .keyboardType(.asciiCapable)
                    .listRowBackground(Color.clear)
                    .listRowInsets(EdgeInsets())
            }
        }
        .bbList(t)
        .scrollDismissesKeyboard(.interactively)
        .safeAreaInset(edge: .bottom) {
            VStack(spacing: Space.sm) {
                ErrorLine(text: error)
                PrimaryButton(title: "Approve", busy: approving) { confirming = true }.disabled(!matches || busy)
                GlassButton(title: "Deny") { deny(request) }.disabled(busy)
            }
            .padding(.horizontal, Space.xl).padding(.vertical, Space.sm)
            // The rows scroll under this: the error line must stay readable.
            .background(t.bg)
        }
        .navigationTitle("Approve a sign-in")
        .navigationBarTitleDisplayMode(.inline)
        .navigationBarBackButtonHidden()
        .toolbar {
            ToolbarItem(placement: .cancellationAction) {
                Button("Cancel") { if denyFailed { router.dismiss() } else { deny(request) } }.disabled(busy)
            }
        }
        .alert("Approving shares your keys with that device", isPresented: $confirming) {
            SecureField("Password", text: $password).textContentType(.password)
            Button("Approve") { approve(request) }.disabled(password.isEmpty)
            Button("Cancel", role: .cancel) { password = "" }
        } message: {
            Text("It receives the keys that unlock your Drive, Pass, VPN, Chat and Mail data, encrypted for it alone. Beebeeb can't read them. Enter your password to approve \(app ?? "Beebeeb") on \(device).")
        }
        .task(id: request) {
            guard let expires = request.expires,
                  (try? await Task.sleep(for: .seconds(max(expires.timeIntervalSinceNow, 0)))) != nil else { return }
            // An answer on its way decides for itself.
            if !busy { (confirming, password, stage) = (false, "", .expired(handled: false)) }
        }
    }

    private func fact(_ name: String, _ symbol: String, _ value: String, mono: Bool = false) -> some View {
        LabeledContent {
            Text(value).fontDesign(mono ? .monospaced : .default)
        } label: {
            Label { Text(name) } icon: { Image(systemName: symbol).foregroundStyle(t.textSecondary) }
        }
    }

    private func approved(_ request: ApprovalRequest) -> some View {
        let device = request.device ?? "the other device"
        return Outcome(symbol: "checkmark", good: true, title: "Approved",
                       text: "\(Self.appName(request.app) ?? "Beebeeb") is signed in on \(device). You can sign that device out any time in Devices and sessions.") {
            sessions("See devices and sessions")
        } extra: {
            let layout = typeSize.isAccessibilitySize ? AnyLayout(VStackLayout(alignment: .leading, spacing: Space.sm))
                : AnyLayout(HStackLayout(spacing: Space.md))
            layout {
                Image(systemName: request.os == "ios" ? "iphone" : "laptopcomputer")
                    .foregroundStyle(t.textSecondary).accessibilityHidden(true)
                VStack(alignment: .leading, spacing: 2) {
                    Text(request.device ?? "Other device")
                    Text("New session, just now").font(.subheadline).foregroundStyle(t.textSecondary)
                }
                .frame(maxWidth: .infinity, alignment: .leading)
                GreenPill("Signed in")
            }
            .padding(Space.lg)
            .background(t.card, in: RoundedRectangle(cornerRadius: Radius.xl))
            .accessibilityElement(children: .combine)
        }
    }

    private func denied(_ request: ApprovalRequest) -> some View {
        Outcome(symbol: "xmark", title: "Denied",
                text: "Nothing was signed in on \(request.device ?? "the other device") and no keys were shared.") {
            sessions("Check devices and sessions")
        } extra: {
            HStack(alignment: .top, spacing: Space.md) {
                Image(systemName: "info.circle").foregroundStyle(t.redText).accessibilityHidden(true)
                VStack(alignment: .leading, spacing: 2) {
                    Text("Didn't start this?").font(.subheadline.weight(.semibold))
                    Text("Someone may have your email. Change your password, and check Devices and sessions.")
                        .font(.footnote).foregroundStyle(t.textSecondary)
                }
                .frame(maxWidth: .infinity, alignment: .leading)
            }
            .padding(Space.lg)
            .background(t.redTint, in: RoundedRectangle(cornerRadius: Radius.xl))
            .accessibilityElement(children: .combine)
            .onAppear {
                AccessibilityNotification.Announcement("Didn't start this? Change your password, and check Devices and sessions.").post()
            }
        }
    }

    /// Takes this screen's place, so Back from the list does not return to a finished request.
    private func sessions(_ title: String) -> some View {
        GlassButton(title: title) {
            router.dismiss()
            router.push(.devices)
        }
    }

    /// The server passes on only `desktop`, `cli` or nothing; anything else is shown as it comes.
    private static func appName(_ reported: String?) -> String? {
        switch reported {
        case "desktop": "Beebeeb Drive"
        case "cli": "Beebeeb CLI"
        default: reported
        }
    }

    private static func plain(_ code: String) -> String {
        String(code.uppercased().filter { $0.isLetter || $0.isNumber })
    }

    private static func formatted(_ code: String) -> String {
        let plain = plain(code).prefix(8)
        return plain.count > 4 ? "\(plain.prefix(4))-\(plain.dropFirst(4))" : String(plain)
    }

    private func lookUp() {
        guard stage == .enter, Self.plain(code).count == 8 else { return }
        let asked = code
        run {
            do {
                let found = try await services.account.approvalRequest(asked)
                // The field was changed while this was on its way: its answer is for another code.
                if code == asked { stage = .review(found) }
            } catch {
                guard code == asked else { return }
                self.error = (error as? DriveError)?.kind == .notFound
                    ? "We could not find a waiting request with that code. Check it on the other device." : error.words
            }
        }
    }

    private func approve(_ request: ApprovalRequest) {
        let secret = password
        password = ""
        guard !busy, stage == .review(request), !secret.isEmpty, Self.plain(code) == Self.plain(request.code) else { return }
        approving = true
        answer { try await services.account.approve(request, password: secret) } then: { .approved(request) }
    }

    private func deny(_ request: ApprovalRequest) {
        answer {
            do { try await services.account.deny(request) } catch {
                denyFailed = true
                throw error
            }
        } then: { .denied(request) }
    }

    private func answer(_ call: @escaping @MainActor () async throws -> Void, then: @escaping @MainActor () -> Stage) {
        run {
            do {
                try await call()
                stage = then()
            } catch let failure as DriveError where failure.code == "result_unknown" {
                stage = .unknown
            } catch let failure as DriveError where failure.kind == .notFound || failure.kind == .conflict {
                stage = .expired(handled: failure.kind == .conflict)
            }
        }
    }

    private func run(_ call: @escaping @MainActor () async throws -> Void) {
        guard !busy else { return }
        busy = true
        error = nil
        Task {
            do { try await call() } catch { self.error = error.words }
            (busy, approving) = (false, false)
        }
    }
}

/// A finished request: tile, what happened, and the one way on.
private struct Outcome<Action: View, Extra: View>: View {
    @Environment(\.theme) private var t
    @ScaledMetric(relativeTo: .largeTitle) private var side: CGFloat = 72
    @AccessibilityFocusState private var focused: Bool
    let symbol: String
    var good = false
    let title: String
    let text: String
    @ViewBuilder var action: Action
    @ViewBuilder var extra: Extra

    var body: some View {
        ScrollView {
            VStack(spacing: Space.lg) {
                Image(systemName: symbol).font(.title).foregroundStyle(good ? t.greenText : t.textSecondary)
                    .frame(width: side, height: side)
                    .background(good ? t.greenTint : t.badge, in: RoundedRectangle(cornerRadius: side / 4, style: .continuous))
                    .accessibilityHidden(true)
                VStack(spacing: Space.sm) {
                    Text(title).font(.largeTitle.bold()).accessibilityAddTraits(.isHeader).accessibilityFocused($focused)
                    Text(text).foregroundStyle(t.textSecondary)
                }
                extra.multilineTextAlignment(.leading)
            }
            .multilineTextAlignment(.center)
            .padding(Space.xl)
            .frame(maxWidth: .infinity)
        }
        .safeAreaInset(edge: .bottom) {
            action.padding(.horizontal, Space.xl).padding(.bottom, Space.sm)
        }
        .toolbar(.hidden, for: .navigationBar)
        .onAppear { focused = true }
    }
}

extension Outcome where Extra == EmptyView {
    init(symbol: String, title: String, text: String, @ViewBuilder action: () -> Action) {
        self.init(symbol: symbol, title: title, text: text, action: action, extra: { EmptyView() })
    }
}
