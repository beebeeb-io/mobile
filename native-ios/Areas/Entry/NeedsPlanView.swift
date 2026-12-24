import BeebeebUIKit
import DriveCore
import DriveKit
import SwiftUI

/// No plan yet. No price or plan name here: buying is the paywall's (`.paywall`).
struct NeedsPlanView: View {
    @Environment(\.services) private var services
    @Environment(Router.self) private var router
    @Environment(\.scenePhase) private var phase
    @Environment(\.theme) private var t
    let email: String
    @State private var busy = false
    @State private var note: String?
    @State private var failure: String?

    var body: some View {
        EntryPage(symbol: "doc.text.fill", title: FirstBuild.on ? "No plan yet" : "Choose a plan",
                  text: FirstBuild.on ? "There is no plan on this account, and this test version doesn't sell plans. Beebeeb Drive continues here once there is one."
                      : "Your account is ready. Choose a plan, including the free trial. Beebeeb Drive continues here by itself.") {
            // Which account this is about, for someone who has more than one.
            Text("Signed in as \(email)").font(.footnote).foregroundStyle(t.textSecondary)
            if let note { Text(note).font(.subheadline) }
            ErrorLine(text: failure)
        } actions: {
            if !FirstBuild.on {
                PrimaryButton(title: "Choose a plan") {
                    if router.presented.isEmpty { router.present(.paywall) }
                }
            }
            GlassButton(title: busy ? "Checking..." : "Check again", action: check).disabled(busy)
            SignOutButton()
        }
        // A plan started elsewhere shows when the person comes back, one bought here when the paywall closes.
        .onChange(of: phase) { _, now in
            if now == .active { reread() }
        }
        .onChange(of: router.presented.isEmpty) { _, closed in
            if closed { reread() }
        }
    }

    private func reread() {
        Task { try? await services.session.refreshPlan() }
    }

    private func check() {
        guard !busy else { return }
        busy = true
        note = nil
        failure = nil
        Task {
            do {
                try await services.session.refreshPlan()
                if services.plan?.needsPlan == true { note = "There is no plan on this account yet." }
            } catch {
                failure = error.words
            }
            // Neither line takes the focus, so VoiceOver is told.
            if let line = note ?? failure { AccessibilityNotification.Announcement(line).post() }
            busy = false
        }
    }
}
