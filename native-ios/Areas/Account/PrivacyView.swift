import BeebeebUIKit
import DriveCore
import DriveKit
import SwiftUI

struct PrivacyView: View {
    @Environment(\.services) private var services
    @Environment(Router.self) private var router
    @State private var confirmFreeze = false
    @State private var busy = false
    @State private var freezeError: String?
    /// What the last tap made of it, until the account is read again.
    @State private var changed: Bool?

    private var frozen: Bool { changed ?? services.account.summary?.frozen ?? false }

    var body: some View {
        List {
            Section {
                NavigationLink(value: Route.activity) { Label("Sign-in activity", systemImage: "waveform.path.ecg") }
            } footer: {
                Text("Security logging of sign-ins and account changes, and the switch that turns it off.")
            }
            Section {
                NavigationLink(value: Route.export) { Label("Download my data", systemImage: "icloud.and.arrow.down") }
            } header: {
                Text("Your data")
            } footer: {
                Text("Exports account data, file metadata, shares, activity, and settings as a JSON ZIP. Stored file contents are not included. One export per day.")
            }
            Section {
                if frozen {
                    Button("Unfreeze my account", systemImage: "lock.open") { setFrozen(false) }.disabled(busy)
                } else {
                    Button("Freeze my account", systemImage: "lock", role: .destructive) { confirmFreeze = true }.disabled(busy)
                }
            } header: {
                Text("Restrict processing")
            } footer: {
                VStack(alignment: .leading) {
                    Text(frozen ? "Your account is frozen: all file operations are suspended until you unfreeze. GDPR Article 18."
                         : "Freezing suspends all file operations until you unfreeze. GDPR Article 18.")
                    ErrorLine(text: freezeError)
                }
            }
            Section {
                NavigationLink(value: Route.deleteAccount) {
                    Label("Delete my account", systemImage: "trash").foregroundStyle(.red)
                }
            } header: {
                Text("Delete account")
            } footer: {
                Text("Permanently destroys your encryption keys. We cannot recover your data: we do not have your keys. GDPR Article 17.")
            }
            Section {
                Text("You can access, export, or delete your data at any time. We do not use your data for marketing or automated decisions.")
                Link("Read our full privacy policy", destination: URL(string: "https://beebeeb.io/privacy")!)
            } header: {
                Text("Your rights")
            } footer: {
                Text("Questions? privacy@beebeeb.io, we respond within 72 hours. Operated by Initlabs B.V., Wijchen, Netherlands.")
            }
        }
        .navigationTitle("Privacy")
        .alert("Freeze account?", isPresented: $confirmFreeze) {
            Button("Freeze", role: .destructive) { setFrozen(true) }
            Button("Cancel", role: .cancel) {}
        } message: {
            Text("All file operations will be suspended until you unfreeze. Your data stays stored.")
        }
    }

    private func setFrozen(_ frozen: Bool) {
        busy = true
        freezeError = nil
        Task {
            do {
                if frozen { try await services.account.freeze() } else { try await services.account.unfreeze() }
                changed = frozen
                router.toast(frozen ? "Account frozen" : "Your account is not frozen.")
            } catch { freezeError = error.words }
            busy = false
        }
    }
}
