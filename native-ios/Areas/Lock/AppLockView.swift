import BeebeebUIKit
import DriveCore
import DriveKit
import LocalAuthentication
import SwiftUI

struct AppLockView: View {
    @Environment(\.services) private var services
    @Environment(\.scenePhase) private var phase
    @Environment(\.theme) private var t
    @Environment(Router.self) private var router
    @FocusState private var typing: Bool
    @State private var password = ""
    @State private var usePassword = false
    @State private var busy = false
    @State private var error: String?
    @State private var askCode = false
    @State private var recovering = false
    /// "Face ID", or "Touch ID" on an iPhone without it.
    @State private var biometry = "Face ID"
    @State private var biometryOff = false
    /// One prompt by itself per visit to the foreground; the prompt makes the scene inactive and active again.
    @State private var prompted = false
    @State private var askSignOut = false
    @State private var leftAt: Date?

    var body: some View {
        ScrollView {
            VStack(spacing: Space.md) {
                // The mark alone, as the frame has it; `Wordmark` always writes the name beside it.
                BrandTile(side: 72).padding(.bottom, Space.md)
                Text("Beebeeb Drive is locked").font(.title.bold()).accessibilityAddTraits(.isHeader)
                Text("Unlock to see your files.").foregroundStyle(t.textSecondary)
                if biometryOff {
                    Text("\(biometry) is off for Beebeeb Drive. Turn it on in iOS Settings, or use your master password.")
                        .font(.footnote).foregroundStyle(t.textSecondary)
                    GlassButton(title: "Open iOS Settings", icon: "gear") { services.system.openSettings() }
                }
                if usePassword {
                    BBField(title: "Master password", text: $password, secure: true)
                        .textContentType(.password).submitLabel(.go).onSubmit(submit)
                        .focused($typing).onAppear { typing = true }
                }
                ErrorLine(text: error)
            }
            .multilineTextAlignment(.center)
            .frame(maxWidth: .infinity)
            .padding(.horizontal, 28).padding(.vertical, 12)
        }
        .defaultScrollAnchor(.center, for: .alignment)
        .scrollBounceBehavior(.basedOnSize)
        .scrollDismissesKeyboard(.interactively)
        .safeAreaInset(edge: .bottom) {
            VStack(spacing: Space.md) {
                if usePassword {
                    PrimaryButton(title: "Unlock", busy: busy, action: submit).disabled(password.isEmpty)
                    Button("Try \(biometry)") { usePassword = false; password = ""; unlock() }.disabled(busy)
                    Button("Forgot password?") { recovering = true }.disabled(busy)
                    // The way out when the key does not open and the 12 words are not there either.
                    Button("Use another account") { askSignOut = true }.disabled(busy).signOutQuestion($askSignOut)
                } else {
                    retry
                }
            }
            .padding(.horizontal, 28).padding(.vertical, 12)
            .background(t.surface)
        }
        .background(t.surface)
        // The session had ended and the account has two-step.
        .sheet(isPresented: $askCode) { SignInAgain(code: true) }
        // Entry draws the recovery with the 12 words while the app is locked.
        .fullScreenCover(isPresented: $recovering) {
            // The shell keeps its cover off the lock screen; the words typed here do need it.
            router.screen(.entry).overlay { if phase != .active { PrivacyCover(app: "Drive") } }
        }
        // Nothing from inside the app stays over the lock: the delete-account sheet of the words screen, or a toast.
        .onAppear { router.presented = []; router.message = nil }
        .onChange(of: phase, initial: true) {
            if phase == .background { prompted = false; password = ""; leftAt = .now }
            guard phase == .active else { return }
            // Typed words go when the app would lock, but never within five minutes: the words, a new password and the
            // two-step code can come from another app.
            if let leftAt, Date.now.timeIntervalSince(leftAt) >= Double(max(services.settings.lockDelay, 300)) { recovering = false }
            leftAt = nil
            readBiometry()
            if !prompted && !usePassword { prompted = true; unlock() }
        }
    }

    /// Shown only once the prompt is gone without opening the app: cancelled or failed. The room is always there, so
    /// the mark does not jump when they appear.
    @ViewBuilder private var retry: some View {
        let buttons = VStack(spacing: Space.md) {
            Button { unlock() } label: {
                Label("Unlock", systemImage: biometry == "Touch ID" ? "touchid" : "faceid")
                    .font(.headline).frame(maxWidth: .infinity)
            }
            .buttonStyle(.glassProminent).controlSize(.large).tint(t.accent).foregroundStyle(t.accentTextOn)
            Button("Use master password") { usePassword = true; error = nil }
        }
        if prompted && !busy { buttons } else {
            // The prompt is gone and the server is asked whose key this is: up to half a minute on a weak connection.
            buttons.hidden().overlay { if busy && phase == .active { ProgressView() } }
        }
    }

    /// Only asks what this iPhone offers; the prompt itself is the service's.
    private func readBiometry() {
        let context = LAContext()
        var problem: NSError?
        let can = context.canEvaluatePolicy(.deviceOwnerAuthenticationWithBiometrics, error: &problem)
        biometry = context.biometryType == .touchID ? "Touch ID" : "Face ID"
        biometryOff = !can && problem?.code == LAError.biometryNotAvailable.rawValue
    }

    private func unlock() {
        run { try await services.session.unlock("Unlock Beebeeb Drive") }
    }

    private func submit() {
        guard !busy, !password.isEmpty else { return }
        let typed = password
        password = ""
        run { askCode = try await services.asksCode(typed) { try await services.session.unlock(password: typed) } }
    }

    private func run(_ work: @escaping @MainActor () async throws -> Void) {
        guard !busy else { return }
        busy = true
        error = nil
        Task {
            do { try await work() } catch { self.error = error.words }
            busy = false
        }
    }
}
