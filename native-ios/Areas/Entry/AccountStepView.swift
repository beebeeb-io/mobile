import BeebeebAccountKit
import BeebeebUIKit
import DriveCore
import DriveKit
import SwiftUI

/// A step the account still has to take before the files open. Every one leaves a way out: Sign out.
struct AccountStepView: View {
    @Environment(\.services) private var services
    @Environment(\.theme) private var t
    let step: AccountStep
    @State private var code = ""
    @State private var accepted = false
    @State private var busy = false
    @State private var error: String?
    @State private var notice: String?

    private static let appStore = URL(string: "itms-apps://apps.apple.com/app/id6766666400")!

    private var title: String {
        switch step {
        case .confirmEmail: "Confirm your email"
        case .acceptTerms: "Terms and privacy"
        case .updateNeeded: "This version is too old"
        case .unknown: "We cannot do this step here yet"
        }
    }

    private var text: String {
        switch step {
        case .confirmEmail: "We sent a code to the address on your account. Uploading starts once it is confirmed."
        case .acceptTerms: "We need your agreement to the current Terms before you continue."
        case .updateNeeded: "A newer version is needed to continue. Nothing else works until you update."
        case .unknown: "This step is newer than this version of the app. Update the app, or finish it where it is supported."
        }
    }

    private func run(_ work: @escaping () async throws -> Void) {
        guard !busy else { return }
        busy = true; error = nil; notice = nil
        Task {
            do { try await work() } catch let e as AccountKitError {
                // Only "Send a new code" goes through the account kit's backend.
                error = e.code == "rate_limited" ? "Too many emails for now. Try again later."
                    : "We could not send another email. Try again later."
            } catch let e { error = e.words }
            busy = false
        }
    }

    var body: some View {
        EntryPage(title: title, text: text) {
            switch step {
            case .confirmEmail:
                // Not the kit's code boxes: eight of them are wider than the screen, and this field takes any length.
                BBField(title: "Code", text: $code)
                    .keyboardType(.numberPad).textContentType(.oneTimeCode)
                    .onChange(of: code) { _, new in code = String(new.filter(\.isNumber).prefix(12)); error = nil }
                Button("Send a new code") {
                    run { try await services.auth.resendCode(); notice = "A new email is on its way." }
                }
                .underline().disabled(busy)
            case .acceptTerms:
                Link("Terms of Service", destination: URL(string: "https://beebeeb.io/terms")!).underline()
                Link("Privacy Policy", destination: URL(string: "https://beebeeb.io/privacy")!).underline()
                Toggle("I accept the Terms of Service and the Privacy Policy.", isOn: $accepted)
                    .inkSwitch()
            case .updateNeeded, .unknown: EmptyView()
            }
            if let notice { Text(notice).font(.subheadline).foregroundStyle(t.textSecondary) }
            ErrorLine(text: error)
        } actions: {
            switch step {
            case .confirmEmail:
                PrimaryButton(title: "Confirm", busy: busy) {
                    run { try await services.session.confirmEmail(code) }
                }
                .disabled(code.count < services.auth.codeLength)
            case .acceptTerms:
                PrimaryButton(title: "Accept and continue", busy: busy) {
                    run { try await services.session.finishStep(.acceptTerms) }
                }
                .disabled(!accepted)
            case .updateNeeded:
                updateLink
            case .unknown:
                updateLink
                GlassButton(title: "Check again") { run { try await services.session.retry() } }
            }
            SignOutButton()
        }
    }

    private var updateLink: some View {
        Link(destination: Self.appStore) { Text("Update in the App Store").font(.headline).frame(maxWidth: .infinity) }
            .buttonStyle(.glass).controlSize(.large)
    }
}

/// Asks first: an account step can meet a long-used iPhone.
struct SignOutButton: View {
    @Environment(\.theme) private var t
    @State private var ask = false

    var body: some View {
        Button("Sign out") { ask = true }
            .buttonStyle(.borderless).foregroundStyle(t.textSecondary)
            .frame(minHeight: 44)
            .signOutQuestion($ask)
    }
}
