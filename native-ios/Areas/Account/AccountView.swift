import BeebeebAccountKit
import BeebeebUIKit
import DriveCore
import DriveKit
import SwiftUI

struct AccountView: View {
    @Environment(\.services) private var services
    @Environment(\.theme) private var t
    @Environment(Router.self) private var router
    @ScaledMetric(relativeTo: .body) private var side: CGFloat = 32
    @State private var editName = false
    @State private var editEmail = false
    @State private var words: WordsStatus?
    @State private var wordsError: Error?
    @State private var attempt = 0

    var body: some View {
        List {
            if let summary = services.account.summary {
                Section {
                    Button { editName = true } label: { nameRow(summary) }.tint(.primary)
                    Button { editEmail = true } label: { emailRow(summary) }.tint(.primary)
                } footer: {
                    if let newEmail = services.account.pendingEmail, newEmail != summary.email { Text("Tap your email to enter the code sent to \(newEmail).") }
                }
            }
            Section {
                wordsRow
            } header: {
                SectionHead("Recovery")
            } footer: {
                Text(wordsNote)
            }
            if let plan = services.plan {
                Section {
                    NavigationLink(value: Route.paywall) {
                        SettingsRow("Plan", symbol: "folder", value: value(plan), leads: nil)
                    }
                } header: {
                    SectionHead("Drive")
                } footer: {
                    if let notice = plan.notice { Text(notice) }
                }
            }
        }
        .navigationTitle("Account")
        .navigationBarTitleDisplayMode(.large)
        .navigationDestination(isPresented: $editName) { NameView() }
        .navigationDestination(isPresented: $editEmail) { ChangeEmailView(shown: $editEmail) }
        // Also runs on the way back from the words page, where they may have been added.
        .task(id: attempt) {
            wordsError = nil
            do { words = try await services.account.words.status() } catch {
                if !Task.isCancelled { wordsError = error }
            }
        }
    }

    private func nameRow(_ summary: AccountSummary) -> some View {
        HStack(spacing: Space.md) {
            Text(summary.name.split(separator: " ").prefix(2).compactMap(\.first).map(String.init).joined().uppercased())
                .font(.caption.weight(.bold)).foregroundStyle(.black)
                .frame(width: side, height: side)
                .background(Color.solid(light: 0xBFDBF8, dark: 0x83A8CF), in: Circle())
                .dynamicTypeSize(...DynamicTypeSize.xxxLarge)
                .accessibilityHidden(true)
            SettingsRow(summary.name.isEmpty ? "Add your name" : summary.name)
        }
    }

    private func emailRow(_ summary: AccountSummary) -> some View {
        HStack(spacing: Space.sm) {
            SettingsRow(summary.email, symbol: "envelope", leads: nil)
            if summary.emailVerified == false { Text("Not verified").foregroundStyle(t.redText) }
            Chevron()
        }
        .accessibilityElement(children: .combine)
    }

    @ViewBuilder private var wordsRow: some View {
        if FirstBuild.on {
            SettingsRow("Master key", symbol: "key", value: "Not in this version", leads: nil)
        } else if wordsError != nil {
            if (wordsError as? DriveError)?.kind == .offline {
                SettingsRow("Master key", symbol: "key", value: "Offline", leads: nil)
            } else {
                SettingsRow("Master key", symbol: "key", value: "Try again", leads: nil) { attempt += 1 }
            }
        } else if let words {
            NavigationLink(value: Route.words) {
                SettingsRow("Master key", symbol: "key", value: words == .stored ? "Show..." : words == .notStored ? "Add your 12 words" : "Hidden", leads: nil)
            }
        } else {
            SettingsRow("Master key", symbol: "key", value: "Loading...", leads: nil)
        }
    }

    private var wordsNote: String {
        if (wordsError as? DriveError)?.kind == .offline {
            return "You need a connection to see your 12 words here. Keep your 12 words on paper or in a password manager."
        }
        if wordsError != nil { return "Couldn't check whether your master key is stored. Keep your 12 words on paper or in a password manager." }
        return switch words {
        case .stored: "Your 12 words are stored encrypted in your account, and Beebeeb can't read them. Keep a copy outside Beebeeb too: you need them if you forget your password."
        case .notStored: "Your 12 words aren't stored in your account yet. Add them once, and you can see them here later."
        default: "Keep your 12 words on paper or in a password manager."
        }
    }

    private func value(_ plan: PlanInfo) -> String {
        let used = "\(plan.used.formatted(.byteCount(style: .file))) used"
        return plan.limit > 0 ? "\(plan.limit.formatted(.byteCount(style: .file))) · \(used)" : used
    }
}

/// A64.
private struct NameView: View {
    @Environment(\.services) private var services
    @Environment(\.dismiss) private var dismiss
    @FocusState private var focused: Bool
    @State private var name = ""
    @State private var busy = false
    @State private var error: String?

    private var clean: String { name.trimmingCharacters(in: .whitespacesAndNewlines) }

    var body: some View {
        FormPage("Name", text: "Shown to people you share with, in every Beebeeb app.") {
            BBField(title: "Name", text: $name, error: error)
                .textContentType(.name)
                .focused($focused).submitLabel(.done).onSubmit { save() }
                .onChange(of: name) {
                    if name.count > 64 { name = String(name.prefix(64)) }
                    error = nil
                }
        } buttons: {
            PrimaryButton(title: "Save", busy: busy) { save() }
        }
        .onAppear {
            name = services.account.summary?.name ?? ""
            focused = true
        }
    }

    private func save() {
        guard !busy else { return }
        guard !clean.isEmpty else {
            error = "A name can't be empty."
            return
        }
        busy = true
        Task {
            do {
                try await services.account.setName(clean)
                dismiss()
            } catch { self.error = error.words }
            busy = false
        }
    }
}

/// A65: the new address and the password. The code page follows.
private struct ChangeEmailView: View {
    /// Both pages of the change; false leaves them.
    @Binding var shown: Bool
    @Environment(\.services) private var services
    @FocusState private var field: Int?
    @State private var email = ""
    @State private var password = ""
    @State private var coding = false
    @State private var busy = false
    @State private var error: String?

    private var ready: Bool { !email.trimmingCharacters(in: .whitespaces).isEmpty && !password.isEmpty }

    var body: some View {
        FormPage("Change email", text: "We send a code to the new address. Your sign-in email changes once you enter it.") {
            BBField(title: "New email", text: $email)
                .textContentType(.emailAddress).keyboardType(.emailAddress)
                .focused($field, equals: 0).submitLabel(.next).onSubmit { field = 1 }
            VStack(alignment: .leading, spacing: Space.xs) {
                BBField(title: "Password", text: $password, secure: true, error: error)
                    .textContentType(.password)
                    .focused($field, equals: 1).submitLabel(.done).onSubmit { send() }
                Text("To confirm it's you.").font(.footnote).foregroundStyle(.secondary)
            }
        } buttons: {
            PrimaryButton(title: "Send code", busy: busy) { send() }.disabled(!ready)
        }
        .navigationDestination(isPresented: $coding) { EmailCodeView(shown: $shown) }
        .onAppear {
            // A code already on its way: the person only has to enter it.
            if let sentTo = services.account.pendingEmail, sentTo != services.account.summary?.email, email.isEmpty {
                email = sentTo
                coding = true
            } else {
                field = 0
            }
        }
    }

    private func send() {
        guard ready, !busy else { return }
        busy = true
        error = nil
        Task {
            do {
                try await services.account.changeEmail(email.trimmingCharacters(in: .whitespaces), password: password)
                password = ""
                coding = true
            } catch { self.error = error.words }
            busy = false
        }
    }
}

/// A66.
private struct EmailCodeView: View {
    @Binding var shown: Bool
    @Environment(\.services) private var services
    @Environment(Router.self) private var router
    @State private var code = ""
    @State private var busy = false
    @State private var error: String?

    var body: some View {
        FormPage("Check your new address", text: "We sent an 8-digit code to \(services.account.pendingEmail ?? "your new address").") {
            CodeBoxes(code: $code, length: 8, failed: error != nil, id: "email-change-code") { _ in }
                .fitsWidth()
            ErrorLine(text: error)
            ResendLine { try await services.account.resendEmailChangeCode() }
        } buttons: {
            PrimaryButton(title: "Confirm", busy: busy) { confirm() }.disabled(code.count < 8)
        }
        .onChange(of: code) { if !code.isEmpty { error = nil } }
    }

    private func confirm() {
        guard code.count == 8, !busy else { return }
        busy = true
        Task {
            do {
                try await services.account.confirmEmailChange(code)
                router.toast("Email changed")
                shown = false
            } catch { self.error = error.words }
            busy = false
        }
    }
}
