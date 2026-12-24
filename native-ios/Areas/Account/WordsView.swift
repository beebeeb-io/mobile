import BeebeebUIKit
import DriveCore
import DriveKit
import SwiftUI
import UIKit

/// The 12 words (desktop-settings-2026-12, A-key-*): see them, or add them once when the account has none stored.
struct WordsView: View {
    @Environment(\.services) private var services
    @State private var attempt = 0

    var body: some View {
        LoadView({ try await services.account.words.status() }) { status in
            switch status {
            case .stored: StoredWords()
            case .notStored: AddWords()
            case .hidden:
                StatePage(symbol: "eye.slash", title: "Master key hidden",
                          text: FirstBuild.on ? "This test version doesn't keep or show your 12 words."
                              : "Your 12 words cannot be shown now. Travel mode may be hiding your vaults.",
                          action: ("Try again", { attempt += 1 }))
                    .navigationTitle("Master key")
            }
        }
        .id(attempt)
        .navigationBarTitleDisplayMode(.large)
    }
}

private struct StoredWords: View {
    @Environment(\.services) private var services
    @Environment(\.scenePhase) private var phase
    @Environment(\.dismiss) private var dismiss
    @Environment(Router.self) private var router
    @State private var asked = false
    @State private var words: [String] = []
    @State private var showing: Task<Void, Never>?
    @State private var saving = false
    @State private var busy = false
    @State private var error: String?

    var body: some View {
        List {
            if words.isEmpty {
                Section {
                    Button("Show master key", systemImage: "eye") { show() }.disabled(busy)
                } footer: {
                    VStack(alignment: .leading) {
                        Text("Your 12 words are stored encrypted in your account, and Beebeeb can't read them. Keep a copy outside Beebeeb too: you need them if you forget your password.")
                        ErrorLine(text: error)
                    }
                }
            } else {
                Section {
                    WordsField(.constant(words), mode: .show).privacySensitive()
                } header: {
                    Text("These 12 words open your account if you forget your password. Beebeeb can't read or recover them.").textCase(nil)
                }
                Section {
                    Label {
                        VStack(alignment: .leading) {
                            Text("Anyone with these words can open your account")
                            Text("Write them on paper or keep them in a password manager. Don't send them to anyone.")
                                .font(.footnote).foregroundStyle(.secondary)
                        }
                    } icon: {
                        Image(systemName: "exclamationmark.circle").foregroundStyle(.red)
                    }
                }
                Section {
                    Button("Copy", systemImage: "doc.on.doc") {
                        services.system.copySecret(words.joined(separator: " "))
                        router.toast("Copied. The clipboard clears itself.")
                    }
                    Button("Save as file...", systemImage: "square.and.arrow.down") { saving = true }
                    Button("Print", systemImage: "printer") { printWords() }
                } footer: {
                    Text("Hidden again when you leave this page. Copied words are cleared after 60 seconds.")
                }
                Section {
                    PrimaryButton(title: "Done") { dismiss() }
                        .listRowBackground(Color.clear).listRowInsets(EdgeInsets())
                }
            }
        }
        .navigationTitle("Your master key")
        // Coming from "Show..." the question comes at once; after that the button asks.
        .task {
            if !asked {
                asked = true
                show()
            }
        }
        .fileExporter(isPresented: $saving, item: words.joined(separator: " "), contentTypes: [.plainText],
                      defaultFilename: "beebeeb-master-key") { result in
            if case .failure(let failure) = result, let text = failure.words { router.toast(text) }
        }
        .onDisappear { hide() }
        .onChange(of: phase) { if phase == .background { hide() } }
    }

    /// Also stops a reveal on its way, so the words cannot appear after the page was left.
    private func hide() {
        showing?.cancel()
        words = []
    }

    private func show() {
        busy = true
        error = nil
        showing = Task {
            do {
                if try await services.session.stepUp("Show your master key") {
                    let found = try await services.account.words.reveal()
                    if !Task.isCancelled { words = found }
                }
            } catch {
                if !Task.isCancelled { self.error = error.words }
            }
            busy = false
        }
    }

    private func printWords() {
        let printer = UIPrintInteractionController.shared
        let job = UIPrintInfo(dictionary: nil)
        job.jobName = "Beebeeb master key"
        job.outputType = .grayscale
        printer.printInfo = job
        printer.printFormatter = UISimpleTextPrintFormatter(
            text: words.enumerated().map { "\($0.offset + 1). \($0.element)" }.joined(separator: "\n"))
        // The shared printer would keep the words after printing.
        printer.present(animated: true) { printer, _, _ in printer.printFormatter = nil }
    }
}

private struct AddWords: View {
    @Environment(\.services) private var services
    @Environment(\.dismiss) private var dismiss
    @Environment(Router.self) private var router
    @State private var words = Array(repeating: "", count: 12)
    @State private var busy = false
    @State private var error: String?

    var body: some View {
        List {
            Section {
                WordsField($words, mode: .enter).disabled(busy)
            } header: {
                Text("Enter the master key you saved at sign-up. You only do this once.").textCase(nil)
            } footer: {
                VStack(alignment: .leading) {
                    Text("You can paste all 12 words at once. They are checked and encrypted on this iPhone, so Beebeeb can't read them.")
                    ErrorLine(text: error)
                }
            }
            Section {
                PrimaryButton(title: "Add master key", busy: busy) { add() }
                    .disabled(words.contains(""))
                    .listRowBackground(Color.clear).listRowInsets(EdgeInsets())
                Button("Cancel") { dismiss() }.disabled(busy)
                    .frame(maxWidth: .infinity).listRowBackground(Color.clear)
            }
        }
        .navigationTitle("Add your 12 words")
    }

    private func add() {
        busy = true
        error = nil
        Task {
            do {
                try await services.account.words.add(words)
                words = Array(repeating: "", count: 12)
                router.toast("Master key added")
                dismiss()
            } catch {
                self.error = (error as? DriveError)?.code == "words_do_not_match"
                    ? "These words don't match your master key. Check them against what you saved. Nothing was stored." : error.words
            }
            busy = false
        }
    }
}
