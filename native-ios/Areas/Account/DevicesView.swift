import BeebeebUIKit
import DriveCore
import DriveKit
import SwiftUI

/// Devices and sessions (A55, A56).
struct DevicesView: View {
    @Environment(\.services) private var services
    @Environment(\.theme) private var t
    @Environment(\.dynamicTypeSize) private var typeSize
    @State private var sessions: [DeviceSession]?
    @State private var target: DeviceSession?
    @State private var confirmOthers = false
    /// The session being signed out.
    @State private var ending: String?
    @State private var endingOthers = false
    @State private var error: String?

    var body: some View {
        List {
            Section {
                if let sessions {
                    if sessions.isEmpty { Text("No devices registered yet").foregroundStyle(.secondary) }
                    ForEach(sessions) { row($0) }
                } else if error == nil {
                    ProgressView().frame(maxWidth: .infinity)
                } else {
                    Button("Try again") { Task { await load() } }
                }
            } header: {
                Text("Every device that is signed in to your account.").textCase(nil)
            } footer: {
                ErrorLine(text: error)
            }
        }
        .safeAreaInset(edge: .bottom) {
            if sessions?.contains(where: { !$0.current }) == true {
                GlassButton(title: "Sign out everywhere else") { confirmOthers = true }
                    .disabled(ending != nil || endingOthers)
                    .padding(.horizontal, Space.lg).padding(.vertical, Space.sm)
                    .confirmationDialog("Sign out everywhere else?", isPresented: $confirmOthers, titleVisibility: .visible) {
                        Button("Sign out", role: .destructive) { endOthers() }
                        Button("Cancel", role: .cancel) {}
                    } message: {
                        Text("Every other device is signed out the next time it contacts Beebeeb. What they keep can be removed, also what was not uploaded yet.")
                    }
            }
        }
        .navigationTitle("Devices and sessions")
        .navigationBarTitleDisplayMode(.large)
        .refreshable { await load() }
        .task { await load() }
        .confirmationDialog("Sign out \(target?.name ?? "this device")?",
                            isPresented: Binding(get: { target != nil }, set: { if !$0 { target = nil } }),
                            titleVisibility: .visible, presenting: target) { session in
            Button("Sign out", role: .destructive) { end(session) }
                .accessibilityLabel("Sign out \(session.name)")
            Button("Cancel", role: .cancel) {}
        } message: { _ in
            Text("Beebeeb Drive on that device is signed out the next time it contacts Beebeeb. What it keeps there can be removed, also what was not uploaded yet.")
        }
    }

    @ViewBuilder private func row(_ session: DeviceSession) -> some View {
        let platform = platform(session.platform)
        let label = HStack(spacing: Space.sm) {
            SettingsRow(session.name, symbol: platform.symbol, detail: detail(session, platform.name), leads: nil)
            if !typeSize.isAccessibilitySize, let country = session.country {
                Text(country).font(.footnote.monospaced()).foregroundStyle(t.textSecondary)
            }
            if session.current {
                GreenPill("This iPhone")
            } else if ending == session.id {
                ProgressView()
            } else {
                Chevron()
            }
        }
        // This iPhone signs out from Sign-in and security.
        if session.current {
            label.accessibilityElement(children: .combine)
        } else {
            Button { target = session } label: { label }
                .tint(.primary)
                .disabled(ending != nil || endingOthers)
                .swipeActions {
                    // Not destructive by role: the row leaves only after the question.
                    Button("Sign out") { target = session }.tint(.red)
                }
                .accessibilityHint("Signs this device out")
        }
    }

    private func detail(_ session: DeviceSession, _ platform: String) -> String {
        var parts = [platform]
        if session.current {
            parts.append("now")
        } else if let seen = session.lastSeen {
            parts.append(seen.formatted(.relative(presentation: .named).locale(Locale(identifier: "en_GB"))))
        }
        // At large text the country has no room beside the name.
        if typeSize.isAccessibilitySize, let country = session.country { parts.append(country) }
        return parts.joined(separator: " · ")
    }

    private func platform(_ kind: String) -> (name: String, symbol: String) {
        switch kind.lowercased() {
        case "ios": ("iOS app", "iphone")
        case "android": ("Android app", "iphone")
        case "web": ("Web", "globe")
        case "cli": ("Command line", "terminal")
        case "desktop", "macos", "windows", "linux": ("Desktop app", "laptopcomputer")
        default: (kind.capitalized, "laptopcomputer")
        }
    }

    private func end(_ session: DeviceSession) {
        ending = session.id
        Task {
            do {
                try await services.account.endSession(session.id)
                // Gone even when the list cannot be read again.
                sessions?.removeAll { $0.id == session.id }
                await load()
            } catch { self.error = error.words }
            ending = nil
        }
    }

    private func endOthers() {
        endingOthers = true
        Task {
            do {
                try await services.account.endOtherSessions()
                sessions?.removeAll { !$0.current }
                await load()
            } catch { self.error = error.words }
            endingOthers = false
        }
    }

    private func load() async {
        error = nil
        do { sessions = try await services.account.sessions() } catch {
            if !Task.isCancelled { self.error = error.words }
        }
    }
}
