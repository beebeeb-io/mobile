import BeebeebUIKit
import DriveCore
import DriveKit
import SwiftUI

/// Security checkup (A84, A84a). The server computes the factors; the app only shows them.
struct CheckupView: View {
    @Environment(\.services) private var services
    @Environment(\.theme) private var t
    @State private var factors: [CheckupFactor]?
    @State private var sessions: Int?
    @State private var authenticator = false
    @State private var error: String?
    @State private var attempt = 0

    static func title(_ key: String) -> String? {
        switch key {
        case "email_verified": "Email verified"
        case "two_factor_enabled": "Two-factor authentication"
        case "all_devices_recognized": "Devices and sessions"
        default: nil
        }
    }

    var body: some View {
        let known = factors?.filter { Self.title($0.key) != nil }
        Group {
            if let known {
                list(todo: known.filter { !$0.done }, done: known.filter(\.done))
            } else if let error {
                StatePage(symbol: "exclamationmark.triangle", title: "Could not load", text: error, action: ("Try again", { attempt += 1 }))
            } else {
                SkeletonList(rows: 3)
            }
        }
        .navigationTitle("Security checkup")
        .navigationBarTitleDisplayMode(.large)
        // Checked again each time the page shows, so a fix moves its row to Done.
        .task(id: attempt) {
            error = nil
            do {
                factors = try await services.account.checkup()
                sessions = try? await services.account.security().sessions
                // The factor also counts a passkey.
                authenticator = (try? await services.account.twoStep.isOn()) ?? false
            } catch {
                if !Task.isCancelled { self.error = error.words }
            }
        }
    }

    private func list(todo: [CheckupFactor], done: [CheckupFactor]) -> some View {
        List {
            Section {
                HStack(spacing: Space.lg) {
                    Gauge(value: Double(done.count), in: 0...Double(max(done.count + todo.count, 1))) {
                        EmptyView()
                    } currentValueLabel: {
                        Text(done.count.formatted())
                    }
                    .gaugeStyle(.accessoryCircularCapacity)
                    .accessibilityHidden(true)
                    VStack(alignment: .leading) {
                        Text("\(done.count) of \(done.count + todo.count) done").font(.headline)
                        Text(todo.isEmpty ? "Nothing to do." : todo.count == 1 ? "One thing to do." : "\(todo.count) things to do.")
                            .font(.subheadline).foregroundStyle(t.textSecondary)
                    }
                }
                .listRowBackground(Color.clear)
                .accessibilityElement(children: .combine)
            } header: {
                Text("What keeps your account safe. Checked each time you open this page.").textCase(nil)
            }
            if !todo.isEmpty {
                Section { ForEach(todo) { row($0) } } header: { SectionHead("To do") }
            }
            if !done.isEmpty {
                Section { ForEach(done) { row($0) } } header: { SectionHead("Done") }
            }
        }
    }

    @ViewBuilder private func row(_ factor: CheckupFactor) -> some View {
        let (route, symbol, todo, state): (Route, String, String, String?) = switch factor.key {
        case "email_verified": (.account, "envelope", "Verify your email", services.account.summary?.email)
        case "two_factor_enabled": (.twoStepSetup, "shield", "Add a second factor", authenticator ? "Authenticator app" : "On")
        default: (.devices, "iphone", "Review your active sessions", sessions.map { "\($0) signed in" })
        }
        NavigationLink(value: route) {
            HStack {
                SettingsRow(Self.title(factor.key) ?? "", symbol: symbol, detail: factor.done ? state : todo, leads: nil)
                if factor.done {
                    Image(systemName: "checkmark").accessibilityLabel("done")
                }
            }
        }
    }
}
