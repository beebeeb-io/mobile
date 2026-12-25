import BeebeebAccountKit
import BeebeebUIKit
import DriveCore
import DriveKit
import SwiftUI

/// Welcome, then the shared sign-in, Face ID, sign-up and recovery screens of BeebeebAccountKit, as they are.
struct SignedOutView: View {
    private enum Stage: Equatable {
        case welcome, signIn, faceID(ContinueAsFaceIDView.Stage), secondFactor, signUp, recover, otherDevice
    }
    private struct Ask: Equatable { let welcome, online: Bool }

    @Environment(\.services) private var services
    @Environment(\.scenePhase) private var phase
    @Environment(\.theme) private var t
    @State private var stage: Stage
    /// nil while the server has not answered.
    @State private var canSignUp: Bool?
    @State private var other: AccountSummary?
    /// The sign-in screen opens by itself for the other app's account once: after "Welcome" from sign-up it stays there.
    @State private var offered = false
    @State private var continuing = false
    @State private var signingUp = false
    @State private var error: String?

    init(signIn: Bool = false) { _stage = State(initialValue: signIn ? .signIn : .welcome) }

    var body: some View {
        // A real container: a modifier on a bare `switch` starts over with every case.
        ZStack { content }
            // A line belongs to the screen it happened on; a failed Face ID hands its line to the sign-in screen.
            .onChange(of: stage) { old, _ in
                if case .faceID = old { return }
                error = nil
            }
            // Why the app signed out by itself shows above the sign-in form.
            .onChange(of: services.session.signedOutNotice, initial: true) { _, notice in
                if notice != nil, stage == .welcome { stage = .signIn }
            }
            // Again on every return: the other app may have signed in or out meanwhile.
            .task(id: phase == .active) {
                guard phase == .active, !continuing else { return }
                let found = try? await services.session.continueAs()
                guard !Task.isCancelled else { return }
                other = found
                if found != nil, !offered {
                    offered = true
                    if stage == .welcome { stage = .signIn }
                }
            }
            // Asked again until the server has said yes: an answer while offline is not final.
            .task(id: Ask(welcome: stage == .welcome, online: services.system.online)) {
                guard canSignUp != true else { return }
                let answer = try? await services.session.canSignUp()
                if !Task.isCancelled { canSignUp = answer ?? false }
            }
    }

    // The session state moves on by itself after a sign-in, a sign-up and a recovery.
    @ViewBuilder private var content: some View {
        switch stage {
        case .welcome: welcome
        case .signIn: signIn
        case .faceID(let face):
            if let other {
                FillOrScroll {
                    AccountKitThemed {
                        ContinueAsFaceIDView(who: who(other), appName: "Drive", stage: face, onRetry: continueAsOther,
                                             onOther: { stage = .signIn }, onBack: { stage = .signIn })
                    }
                }
                .disabled(continuing)
            } else {
                // The other app signed out meanwhile.
                signIn
            }
        case .secondFactor:
            FillOrScroll {
                AccountKitThemed {
                    BeebeebAccountKit.SecondFactorView(backend: AuthenticatorBackend(inner: services.auth), onDone: {},
                                                       onBack: { stage = .signIn })
                }
            }
        case .signUp:
            NavigationStack {
                FillOrScroll { AccountKitThemed { signUp } }
                    .navigationBarTitleDisplayMode(.inline)
                    // A close and not a second Back: from the second step on the flow draws its own.
                    .toolbar {
                        ToolbarItem(placement: .cancellationAction) {
                            Button(role: .close) { stage = .welcome }.disabled(signingUp)
                        }
                    }
            }
        case .recover:
            FillOrScroll {
                AccountKitThemed {
                    // Its two-step step takes the authenticator's code, so it gets that length.
                    BeebeebAccountKit.RecoverWordsView(backend: AuthenticatorBackend(inner: services.auth), onDone: {},
                                                       onBack: { stage = .signIn }, onOtherDevice: otherDevice,
                                                       lowercaseEmail: true, appName: "Drive")
                }
            }
        case .otherDevice:
            NavigationStack { DeviceSignInView { stage = .signIn } }
        }
    }

    /// nil hides "Sign in with another device".
    private var otherDevice: (() -> Void)? {
        services.session.canSignInWithDevice ? { stage = .otherDevice } : nil
    }

    private func who(_ account: AccountSummary) -> BeebeebAccountKit.SignInView.ContinueAs {
        .init(name: account.name.isEmpty ? String(account.email.prefix { $0 != "@" }) : account.name,
              email: account.email, signedInTo: "Pass")
    }

    private func continueAsOther() {
        guard !continuing else { return }
        continuing = true
        error = nil
        stage = .faceID(.prompt)
        Task {
            do { try await services.session.acceptContinueAs() }
            catch {
                if let kit = error as? AccountKitError {
                    // Every answer of "Continue as" in the package's own words; none of them signed anything in.
                    let text: String
                    switch kit.code {
                    case "continue_not_offered": text = "You can't continue from Pass right now. Nothing was signed in. Sign in another way."
                    case "caller_not_proven": text = "Open Pass once, then try again. Nothing was signed in. Sign in another way."
                    case "wrong_key": text = "Something went wrong. Nothing was signed in. Sign in another way."
                    case "session_refused": text = "Pass isn't signed in to that account any more. Nothing was signed in. Sign in another way."
                    case "account_mismatch": text = "Pass signed in to a different account. Nothing was signed in here. Sign in another way."
                    case "account_suspended": text = "That account is suspended. Nothing was signed in. Sign in another way."
                    case "account_deleted": text = "That account was deleted. Nothing was signed in. Sign in another way."
                    case "product_off": text = "Pass can't open Drive right now. Sign in another way."
                    case "app_locked": text = "Open Pass once, then try again. Nothing was signed in. Sign in another way."
                    case "store_failed": text = "The keychain didn't open. Try again. Nothing was signed in."
                    case "rate_limited": text = "Too many tries. Wait a moment, then try again."
                    case "unexpected": text = "Something went wrong. Nothing was signed in. Sign in another way."
                    default: text = error.words ?? ""
                    }
                    self.error = text.isEmpty ? nil : text
                    stage = text.isEmpty ? .faceID(.cancelled) : .signIn
                } else {
                    // A cancelled Face ID prompt has no text.
                    self.error = error.words
                    stage = error.words == nil ? .faceID(.cancelled) : .signIn
                }
            }
            continuing = false
        }
    }

    private var signIn: some View {
        VStack(spacing: 0) {
            ErrorLine(text: error ?? services.session.signedOutNotice)
                .fixedSize(horizontal: false, vertical: true).padding(.horizontal, 20)
            FillOrScroll {
                AccountKitThemed {
                    BeebeebAccountKit.SignInView(backend: services.auth, onDone: {}, onTrouble: { stage = .recover },
                                                 appName: "Drive", onOtherDevice: otherDevice,
                                                 onCreateAccount: canSignUp == true ? { stage = .signUp } : nil,
                                                 onSecondFactor: { stage = .secondFactor }, lowercaseEmail: true)
                        .continueAs(other.map(who), action: continueAsOther)
                }
            }
        }
        .background(Color(.systemGroupedBackground))
    }

    private var signUp: some View {
        var flow = BeebeebAccountKit.SignUpFlowView(
            backend: services.auth, onCreated: {}, lowercaseEmail: true,
            emailSubtitle: "Start with your email. Everything you store is encrypted on this iPhone before it leaves it. The same account works in Drive, Pass, VPN, Chat and Mail.")
        flow.onBusy = { signingUp = $0 }
        return flow
    }

    private var welcome: some View {
        EntryPage(title: "Welcome to Beebeeb Drive", text: "Your files, encrypted on your devices.") {
            VStack(spacing: 0) {
                point("lock", "Encrypted on this iPhone", "Beebeeb can't read it.")
                Divider().padding(.leading, 58)
                point("person.2", "One Beebeeb account", "Drive, Pass, VPN, Chat and Mail.")
                Divider().padding(.leading, 58)
                point("globe", "Stored in Europe")
            }
            .background(t.card, in: RoundedRectangle(cornerRadius: Radius.xl))
            .overlay(RoundedRectangle(cornerRadius: Radius.xl).stroke(t.cardBorder, lineWidth: 0.5))
        } actions: {
            if canSignUp == false {
                PrimaryButton(title: "Sign in") { stage = .signIn }
                footnote("Create your account on the web at beebeeb.io, then sign in here.")
            } else {
                PrimaryButton(title: "Create a Beebeeb account", busy: canSignUp == nil) { stage = .signUp }
                GlassButton(title: "Sign in") { stage = .signIn }
                footnote("By continuing you accept the terms on the next screens.")
            }
        }
    }

    private func footnote(_ text: String) -> some View {
        Text(text).font(.footnote).foregroundStyle(t.textSecondary).multilineTextAlignment(.center)
    }

    private func point(_ symbol: String, _ title: String, _ text: String? = nil) -> some View {
        HStack(spacing: 14) {
            Image(systemName: symbol).font(.title3.weight(.light)).foregroundStyle(t.textSecondary).frame(width: 28)
                .accessibilityHidden(true)
            VStack(alignment: .leading, spacing: 2) {
                Text(title).font(.body)
                if let text { Text(text).font(.subheadline).foregroundStyle(t.textSecondary) }
            }
            Spacer(minLength: 0)
        }
        .padding(.horizontal, 16).padding(.vertical, 12)
        .accessibilityElement(children: .combine)
    }
}

/// The recovery with the 12 words from the lock screen: this iPhone's account, and back to the lock.
struct RecoverView: View {
    @Environment(\.services) private var services
    let email: String
    let close: () -> Void

    var body: some View {
        FillOrScroll {
            AccountKitThemed {
                BeebeebAccountKit.RecoverWordsView(backend: AuthenticatorBackend(inner: services.auth), onDone: close, email: email,
                                                   onBack: close, lowercaseEmail: true, appName: "Drive")
            }
        }
    }
}

/// `AuthBackend` has one code length for two codes: the mailed one (sign-up, 8 digits) and the authenticator's, always 6.
/// The two-step screen and recovery get this one.
private struct AuthenticatorBackend: AuthBackend {
    let inner: any AuthBackend
    var codeLength: Int { 6 }
    var minLength: Int { inner.minLength }
    func signIn(email: String, password: String) async throws -> BeebeebAccountKit.SignInStep {
        try await inner.signIn(email: email, password: password)
    }
    func verifySecondFactor(code: String) async throws { try await inner.verifySecondFactor(code: code) }
    func signUpStart(email: String) async throws { try await inner.signUpStart(email: email) }
    func verifyEmail(code: String) async throws { try await inner.verifyEmail(code: code) }
    func resendCode() async throws { try await inner.resendCode() }
    func acceptTerms() async throws { try await inner.acceptTerms() }
    func setPassword(_ password: String) async throws { try await inner.setPassword(password) }
    func recoverStart(email: String, words: [String]) async throws { try await inner.recoverStart(email: email, words: words) }
    func recoverFinish(newPassword: String) async throws { try await inner.recoverFinish(newPassword: newPassword) }
    // Forwarded, or the protocol's empty defaults replace them.
    func recoverOpen() async { await inner.recoverOpen() }
    func recoverCancel() async { await inner.recoverCancel() }
}
