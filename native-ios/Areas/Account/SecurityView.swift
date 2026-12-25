import BeebeebUIKit
import DriveCore
import DriveKit
import SwiftUI

/// Sign-in and security (A52).
struct SecurityView: View {
    @Environment(\.services) private var services
    @State private var overview: SecurityOverview?
    @State private var factors: [CheckupFactor] = []
    @State private var twoStepOn: Bool?
    @State private var tracking: Bool?
    @State private var changingPassword = false
    @State private var confirmSignOut = false

    var body: some View {
        let known = factors.filter { CheckupView.title($0.key) != nil }
        List {
            Section {
                NavigationLink(value: Route.checkup) {
                    SettingsRow("Security checkup", symbol: "checkmark.shield",
                                value: known.isEmpty ? nil : "\(known.filter(\.done).count) of \(known.count)", leads: nil)
                }
            }
            Section {
                Button { changingPassword = true } label: {
                    SettingsRow("Password", symbol: "lock",
                                value: overview?.passwordChanged?.formatted(
                                    .relative(presentation: .named).locale(Locale(identifier: "en_GB"))))
                }
                .tint(.primary)
                link(.twoStepSetup, "Two-factor authentication", "shield", value: (overview?.twoStepOn ?? twoStepOn).map(onOff))
                link(.activity, "Sign-in activity", "waveform.path.ecg", value: tracking.map(onOff))
            } header: {
                SectionHead("Sign-in")
            }
            Section {
                link(.devices, "Devices and sessions", "iphone", value: overview.map { $0.sessions.formatted() })
                NavigationLink(value: Route.approveSignIn) {
                    SettingsRow("Approve a sign-in", symbol: "viewfinder", detail: "Let another device sign in", leads: nil)
                }
            } header: {
                SectionHead("Devices")
            }
            Section {
                Button(role: .destructive) { confirmSignOut = true } label: {
                    SettingsRow("Sign out of Drive", symbol: "rectangle.portrait.and.arrow.right", leads: nil)
                }
                .signOutQuestion($confirmSignOut)
            } header: {
                SectionHead("Sign out")
            } footer: {
                Text("Signing out of Drive signs out Drive on this iPhone only. The other Beebeeb apps stay signed in.")
            }
            Section {
                NavigationLink(value: Route.deleteAccount) {
                    SettingsRow("Delete your Beebeeb account", symbol: "trash", leads: nil).foregroundStyle(.red)
                }
            } header: {
                SectionHead("Delete")
            } footer: {
                Text("After you confirm by email you can still undo it for a time. After that it cannot be undone.")
            }
        }
        .navigationTitle("Sign-in and security")
        .navigationBarTitleDisplayMode(.large)
        .navigationDestination(isPresented: $changingPassword) { PasswordView() }
        // Runs again on every return to the page. A value that cannot be read leaves its row without one; the page it
        // opens says why.
        .task { await load() }
    }

    private func load() async {
        async let overview = try? services.account.security()
        async let factors = try? services.account.checkup()
        async let twoStep = try? services.account.twoStep.isOn()
        async let tracking = try? services.account.tracking()
        let values = await (overview, factors, twoStep, tracking)
        if Task.isCancelled { return }
        self.overview = values.0
        self.factors = values.1 ?? []
        twoStepOn = values.2
        self.tracking = values.3
    }

    private func onOff(_ on: Bool) -> String { on ? "On" : "Off" }

    private func link(_ route: Route, _ title: String, _ symbol: String, value: String?) -> some View {
        NavigationLink(value: route) { SettingsRow(title, symbol: symbol, value: value, leads: nil) }
    }
}
