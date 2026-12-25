import BeebeebUIKit
import DriveCore
import DriveKit
import LocalAuthentication
import SwiftUI

/// App lock (0716, 0716b): on or off, and how long away before it locks. Every change asks who you are first.
struct AppLockSettingsView: View {
    @Environment(\.services) private var services
    @Environment(\.dynamicTypeSize) private var typeSize
    @Environment(\.theme) private var t
    @State private var busy = false
    @State private var error: String?

    var body: some View {
        let settings = services.settings
        let on = settings.canLock && settings.lockOn
        let biometry = Self.biometry
        Form {
            Section {
                Toggle(isOn: Binding(get: { on }, set: setLock)) {
                    Text("App lock")
                    Text("Ask for \(biometry) when you open Beebeeb Drive")
                }
                .inkSwitch()
                .disabled(busy || !settings.canLock)
            } footer: {
                VStack(alignment: .leading, spacing: Space.xs) {
                    Text(settings.canLock ? "Your iPhone passcode works if \(biometry) doesn't."
                         : "Set up Face ID or an iPhone passcode in iPhone Settings to lock Beebeeb Drive.")
                        .sectionText()
                    ErrorLine(text: error)
                    // Off: no delay, and the explanation follows the passcode line.
                    if !on { explanation.padding(.top, Space.sm) }
                }
            }
            if on {
                Section {
                    delayPicker.disabled(busy)
                        .listRowInsets(typeSize.isAccessibilitySize ? nil : EdgeInsets())
                        .listRowBackground(typeSize.isAccessibilitySize ? nil : Color.clear)
                } header: {
                    SectionHead("Lock again after")
                } footer: {
                    explanation
                }
            }
        }
        .navigationTitle("App lock")
        .navigationBarTitleDisplayMode(.inline)
    }

    private var explanation: some View {
        // A new backup only starts under the lock where that was allowed.
        let backups = services.backup.settings.whileLocked ? " Backups keep running while it's locked." : ""
        return Text("This is a privacy lock for the app's screens. Someone holding your unlocked iPhone can't open Beebeeb Drive. The Files app follows your iPhone's own lock.\(backups)")
            .sectionText()
    }

    /// Segments; a list at the large text sizes, where four do not fit side by side.
    @ViewBuilder private var delayPicker: some View {
        let current = services.settings.lockDelay
        // A time kept from the old app (1 or 15 minutes) stays visible as its own choice until another is picked.
        let choices = Set([0, 300, 1800, 3600, current]).sorted()
        let picker = Picker("Lock again after", selection: Binding(get: { current }, set: setDelay)) {
            ForEach(choices, id: \.self) { Text($0 == 0 ? "Immediately" : "\($0 / 60) min").tag($0) }
        }
        .labelsHidden()
        if typeSize.isAccessibilitySize { picker.pickerStyle(.inline) } else { picker.pickerStyle(.segmented) }
    }

    private static var biometry: String {
        let context = LAContext()
        _ = context.canEvaluatePolicy(.deviceOwnerAuthenticationWithBiometrics, error: nil)
        return context.biometryType == .touchID ? "Touch ID" : "Face ID"
    }

    private func setLock(_ on: Bool) {
        proven(on ? "Turn on app lock" : "Turn off app lock") {
            if on { services.settings.lockDelay = 300 }
            services.settings.lockOn = on
        }
    }

    private func setDelay(_ seconds: Int) {
        guard seconds != services.settings.lockDelay else { return }
        proven("Change app lock") { services.settings.lockDelay = seconds }
    }

    /// Applies only after Face ID (or the passcode), as the frame says; a cancelled prompt changes nothing and says nothing.
    private func proven(_ reason: String, _ apply: @escaping @MainActor () -> Void) {
        guard !busy else { return }
        busy = true
        error = nil
        Task {
            do {
                if try await LAContext().evaluatePolicy(.deviceOwnerAuthentication, localizedReason: reason) { apply() }
            } catch let failure as LAError where [.userCancel, .systemCancel, .appCancel].contains(failure.code) {
            } catch { self.error = error.words }
            busy = false
        }
    }
}
