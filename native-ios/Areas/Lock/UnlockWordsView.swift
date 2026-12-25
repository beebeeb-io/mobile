import BeebeebUIKit
import DriveCore
import DriveKit
import SwiftUI

/// Signed in, but this iPhone does not hold the key: the 12 words bring it.
struct UnlockWordsView: View {
    @Environment(\.services) private var services
    @Environment(\.theme) private var t
    @Environment(Router.self) private var router
    /// "I've lost my master key": what can still be done (DI-A25).
    @State private var lost = false
    @State private var words = Array(repeating: "", count: 12)
    @State private var busy = false
    @State private var askSignOut = false
    @State private var error: String?

    var body: some View {
        if lost { exits } else { entry }
    }

    private var exits: some View {
        List {
            Section {
                VStack(alignment: .leading, spacing: Space.md) {
                    Text("We can't restore your keys").font(.largeTitle.bold()).accessibilityAddTraits(.isHeader)
                    Text("Beebeeb never holds your keys, so without your 12 words nothing here can be opened. This is what we can do.")
                        .foregroundStyle(t.textSecondary)
                }
                .listRowBackground(Color.clear)
                .listRowInsets(EdgeInsets())
            }
            Section {
                Button(role: .destructive) { router.present(.deleteAccount) } label: {
                    SettingsRow("Delete the account", symbol: "trash", detail: "Removes the account and its files.").foregroundStyle(.red)
                }
            } footer: {
                Text("Questions about billing or closing the account? Write to support@beebeeb.io with the account email. Never send your 12 words.")
            }
        }
        .safeAreaInset(edge: .bottom) {
            GlassButton(title: "I found my master key") { lost = false }
                .padding(.horizontal, 20).padding(.vertical, 12)
        }
    }

    private var entry: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: Space.md) {
                Text("Set up this device").font(.largeTitle.bold()).accessibilityAddTraits(.isHeader)
                Text("This iPhone doesn't have your encryption keys yet. Restore them to continue.")
                    .foregroundStyle(t.textSecondary)
                Text("Your password is right. Enter your 12 words (paste all 12 into any box).")
                    .font(.footnote).foregroundStyle(t.textSecondary)
                WordsField($words, mode: .enter).disabled(busy)
            }
            .padding(.horizontal, 20).padding(.vertical, 24)
        }
        .scrollDismissesKeyboard(.interactively)
        .safeAreaInset(edge: .bottom) {
            VStack(spacing: Space.md) {
                ErrorLine(text: error)
                PrimaryButton(title: "Restore keys", busy: busy) {
                    run { try await services.session.unlock(words: words) }
                }
                .disabled(words.contains(""))
                Button("I've lost my master key") { error = nil; lost = true }
                    .disabled(busy)
                Button("Use another account") { askSignOut = true }
                    .disabled(busy)
                    .signOutQuestion($askSignOut)
            }
            .padding(.horizontal, 20).padding(.vertical, 12)
            .background(t.bg)
        }
        .background(t.bg)
        .replaceKeyQuestion()
        .sensoryFeedback(.error, trigger: error) { _, new in new != nil }
    }

    private func run(_ work: @escaping @MainActor () async throws -> Void) {
        guard !busy else { return }
        busy = true
        error = nil
        Task {
            do { try await work() } catch { self.error = error.words }
            busy = false
        }
    }
}
