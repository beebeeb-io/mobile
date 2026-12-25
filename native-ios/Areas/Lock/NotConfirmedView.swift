import BeebeebUIKit
import DriveCore
import DriveKit
import SwiftUI

/// Blocks the app until the words are saved or the account is deleted. Right after sign-up the service still has
/// the words: they are shown and ticked as saved, and nobody types them back. Without them (an account of the old app)
/// all 12 are typed to prove them.
struct NotConfirmedView: View {
    private enum Step { case loading, show, choice, verify }

    @Environment(\.services) private var services
    @Environment(\.isSceneCaptured) private var captured
    @Environment(\.theme) private var t
    @Environment(Router.self) private var router
    @State private var step = Step.loading
    /// The words the service gave, only on this screen.
    @State private var words: [String] = []
    @State private var typed = Array(repeating: "", count: 12)
    @State private var saved = false
    @State private var busy = false
    @State private var error: String?

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: Space.md) { content }
                .padding(.horizontal, 20).padding(.vertical, 24)
        }
        .scrollDismissesKeyboard(.interactively)
        .safeAreaInset(edge: .bottom) {
            VStack(spacing: Space.md) {
                ErrorLine(text: error)
                actions
            }
            .padding(.horizontal, 20).padding(.vertical, 12)
            .background(t.bg)
        }
        .background(t.bg)
        .sensoryFeedback(.error, trigger: error) { _, new in new != nil }
        .task { await load() }
    }

    @ViewBuilder private var content: some View {
        switch step {
        case .loading:
            if error == nil { ProgressView().frame(maxWidth: .infinity) } else { title("Your master key") }
        case .show:
            // The last step of the shared sign-up, which counts to five.
            StepProgress(step: 5, of: 5)
            title("Your master key")
            text("Your master key: 12 words. Your password only unlocks it on this device. Anyone with these words can open your files; without them, a forgotten password means the data is gone. Beebeeb can't recover it.")
            // WordsField keeps shown words out of screenshots; while the screen is recorded or mirrored they are not drawn.
            if captured {
                Label("Stop screen recording or mirroring to see your words.", systemImage: "eye.slash")
            } else {
                WordsField(.constant(words), mode: .show)
            }
            Label("Do not take a screenshot or a photo of these words, and do not paste them anywhere. Write them down.",
                  systemImage: "exclamationmark.triangle")
                .font(.footnote.weight(.semibold))
            Toggle("I have saved my master key somewhere safe, outside Beebeeb Drive.", isOn: $saved)
                .inkSwitch()
        case .choice:
            title("Confirm your master key")
            text("Beebeeb Drive closed before you finished setting up your account, so it can't show your master key again.")
            text("Your vault stays locked until you either confirm your master key or start over.")
        case .verify:
            title("Enter your master key")
            text("Enter all 12 words in order to confirm this is the account you created.")
            WordsField($typed, mode: .enter).disabled(busy)
        }
    }

    @ViewBuilder private var actions: some View {
        switch step {
        case .loading:
            if error != nil { PrimaryButton(title: "Try again") { Task { await load() } } }
        case .show:
            PrimaryButton(title: "Continue", busy: busy) { confirm(words) }
                .disabled(!saved || captured || words.isEmpty)
        case .choice:
            PrimaryButton(title: "I wrote it down, verify it") { error = nil; step = .verify }
            GlassButton(title: "I didn't save it, start over", role: .destructive) { router.present(.deleteAccount) }
        case .verify:
            PrimaryButton(title: "Verify master key", busy: busy) { confirm(typed) }
                .disabled(typed.contains(""))
            Button("Back") { error = nil; step = .choice }.disabled(busy)
        }
    }

    private func title(_ text: String) -> some View {
        Text(text).font(.largeTitle.bold()).accessibilityAddTraits(.isHeader)
    }

    private func text(_ text: String) -> some View {
        Text(text).foregroundStyle(t.textSecondary)
    }

    private func load() async {
        guard step == .loading else { return }
        error = nil
        do {
            words = try await services.session.newWords()
            step = .show
        } catch {
            // No answer says nothing about the words: stay and ask again.
            switch (error as? DriveError)?.kind {
            case .offline, .unreachable, .waitSeconds: self.error = error.words
            default: step = .choice
            }
        }
    }

    /// All 12: the ones just shown, or the ones typed.
    private func confirm(_ all: [String]) {
        guard !busy else { return }
        busy = true
        error = nil
        Task {
            do {
                try await services.session.confirmWords(Dictionary(uniqueKeysWithValues: all.enumerated().map { ($0.offset, $0.element) }))
                words = []
            } catch { self.error = error.words }
            busy = false
        }
    }
}
