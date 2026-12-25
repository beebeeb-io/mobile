import BeebeebUIKit
import DriveCore
import DriveKit
import SwiftUI

/// A67 and A68.
struct PasswordView: View {
    @Environment(\.services) private var services
    @Environment(\.dismiss) private var dismiss
    @Environment(Router.self) private var router
    @Environment(\.theme) private var t
    /// nil = not asked yet, or no answer.
    @State private var verdict: PasswordVerdict?
    @FocusState private var field: Int?
    @State private var old = ""
    @State private var new = ""
    @State private var again = ""
    @State private var busy = false
    @State private var wrongCurrent = false
    /// Why the new password was not taken.
    @State private var refused: String?
    @State private var error: String?

    private var ready: Bool { !old.isEmpty && new.count >= 12 && new == again }

    var body: some View {
        FormPage("Change password") {
            BBField(title: "Current password", text: $old, secure: true,
                    error: wrongCurrent ? "Current password is incorrect. Nothing was changed." : nil)
                .textContentType(.password)
                .focused($field, equals: 0).submitLabel(.next).onSubmit { field = 1 }
                .onChange(of: old) { wrongCurrent = false }
            VStack(alignment: .leading, spacing: Space.xs) {
                BBField(title: "New password", text: $new, secure: true, error: refused)
                    .textContentType(.newPassword)
                    .focused($field, equals: 1).submitLabel(.next).onSubmit { field = 2 }
                    .onChange(of: new) { refused = nil }
                Text(verdict?.text ?? "At least 12 characters, checked against known leaks.").font(.footnote)
                    .foregroundStyle(verdict.map { $0.strong ? t.greenText : t.redText } ?? t.textSecondary)
            }
            BBField(title: "New password again", text: $again, secure: true,
                    error: again.count >= new.count && !again.isEmpty && new != again ? "Passwords do not match" : nil)
                .textContentType(.newPassword)
                .focused($field, equals: 2).submitLabel(.done).onSubmit { save() }
            InfoBox(symbol: "lock", title: "Your data stays encrypted as it is",
                    text: "Devices that never unlocked your data are signed out. The others stay signed in and get an alert.")
            ErrorLine(text: error)
        } buttons: {
            PrimaryButton(title: "Change password", busy: busy) { save() }.disabled(!ready)
        }
        .interactiveDismissDisabled(busy)
        .task(id: new) {
            verdict = nil
            guard new.count >= 12 else { return }
            // Asked once the typing pauses.
            try? await Task.sleep(for: .milliseconds(600))
            if Task.isCancelled { return }
            let answer = try? await services.account.checkPassword(new)
            if !Task.isCancelled { verdict = answer }
        }
    }

    private func save() {
        guard ready, !busy else { return }
        busy = true
        wrongCurrent = false
        refused = nil
        error = nil
        Task {
            do {
                try await services.account.changePassword(old, new)
                router.toast("Password changed")
                dismiss()
            } catch let failure as DriveError where failure.code == "wrong_password" {
                wrongCurrent = true
            } catch let failure as DriveError where ["weak_password", "same_password", "password_breached"].contains(failure.code) {
                refused = failure.text
            } catch { self.error = error.words }
            busy = false
        }
    }
}
