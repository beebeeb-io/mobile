import BeebeebUIKit
import DriveCore
import DriveKit
import SwiftUI
import UIKit

struct NotificationsSettings: View {
    @Environment(\.services) private var services
    @Environment(\.scenePhase) private var phase
    @Environment(\.openURL) private var openURL
    @Environment(\.dynamicTypeSize) private var typeSize
    @Environment(\.theme) private var t
    @Environment(Router.self) private var router
    @State private var permission: PermissionState?
    @State private var asking = false
    @State private var alertsAsked = false

    private var offInIOS: Bool { permission == .denied }
    /// Anything arrives only when iOS allows it and the app's own switch is on.
    private var on: Bool { permission?.allows == true && services.settings.notifications.push }

    var body: some View {
        List {
            Section {
                if offInIOS {
                    let layout = typeSize.isAccessibilitySize ? AnyLayout(VStackLayout(alignment: .leading, spacing: Space.sm))
                        : AnyLayout(HStackLayout(spacing: Space.md))
                    layout {
                        label("Notifications are off", "Turned off for Beebeeb Drive in iOS Settings")
                            .accessibilityElement(children: .combine)
                            .frame(maxWidth: .infinity, alignment: .leading)
                        // Beebeeb's notification page in iOS Settings, not its general one.
                        Button("Open Settings") { openURL(URL(string: UIApplication.openNotificationSettingsURLString)!) }
                            .buttonStyle(.bordered).buttonBorderShape(.capsule).tint(.primary)
                    }
                } else {
                    Toggle(isOn: Binding(get: { on }, set: set)) { label("Allow notifications", "Also controlled in iOS Settings. Off stops security alerts too.") }
                        .inkSwitch()
                        .disabled(permission == nil || asking)
                }
            } footer: {
                Text("No marketing, ever.").sectionText()
            }
            Section {
                LabeledContent("New sign-ins and security changes", value: offInIOS ? "Off in iOS" : on || permission == nil ? "Always on" : "Off")
            } header: {
                SectionHead("Security")
            } footer: {
                Text(offInIOS ? "These can't be turned off here, but iOS isn't showing any Beebeeb Drive notifications right now."
                     : on || permission == nil ? "These can't be turned off here, so you always hear if someone else gets in."
                     : "Notifications are off, so nothing arrives.")
                    .sectionText()
            }
            Section {
                toggle("Shared with you", "When someone shares a file with you", \.shareReceived)
                toggle("File updates", "When a file changes on another device", \.fileUpdated)
                toggle("Storage warnings", "When you're close to your limit", \.storageWarning)
            } header: {
                SectionHead("Your account")
            }
            .disabled(!on || asking)
            Section {
                toggle("Backup finished", "When a backup completes", \.backupComplete)
                toggle("Backup needs attention", "Such as open Beebeeb Drive to continue", \.needsAttention)
                toggle("Daily summary", "New photos backed up that day", \.dailySummary)
                toggle("Weekly check-in", "When no new photos were found", \.weeklyCheckIn)
            } header: {
                SectionHead("Backups on this iPhone")
            }
            .disabled(!on || asking)
        }
        .task(id: phase) { if let state = try? await services.system.permission(.notifications) { permission = state } }
        // Security alerts have no switch any more: one that was turned off earlier is turned back on.
        .onChange(of: services.settings.notifications.newDeviceLogin, initial: true) { _, on in
            // Once: a refusal puts it back, which must not ask again and again.
            guard !on, !alertsAsked else { return }
            alertsAsked = true
            save(\.newDeviceLogin, true)
        }
    }

    private func set(_ on: Bool) {
        guard on else { return save(\.push, false) }
        router.attempt($asking) {
            let state = try await services.system.ask(.notifications)
            // A refusal turns the top row into "Notifications are off" (0750b), with the way to iOS Settings.
            permission = state
            if state.allows { try await change(\.push, true) }
        }
    }

    private func save(_ key: WritableKeyPath<NotificationSettings, Bool>, _ value: Bool) {
        router.attempt($asking) { try await change(key, value) }
    }

    private func change(_ key: WritableKeyPath<NotificationSettings, Bool>, _ value: Bool) async throws {
        var new = services.settings.notifications
        new[keyPath: key] = value
        try await services.settings.saveNotifications(new)
    }

    private func label(_ title: String, _ detail: String) -> some View {
        VStack(alignment: .leading, spacing: 2) {
            Text(title).font(.body.weight(.semibold))
            Text(detail).font(.footnote).foregroundStyle(t.textSecondary)
        }
    }

    private func toggle(_ title: String, _ detail: String, _ key: WritableKeyPath<NotificationSettings, Bool>) -> some View {
        Toggle(isOn: Binding(get: { services.settings.notifications[keyPath: key] }, set: { save(key, $0) })) {
            label(title, detail)
        }
        .inkSwitch()
    }
}
