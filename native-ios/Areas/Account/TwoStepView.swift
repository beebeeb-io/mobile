import BeebeebAccountKit
import BeebeebUIKit
import DriveCore
import DriveKit
import SwiftUI

/// Two-factor authentication (A69 to A72).
struct TwoStepView: View {
    @Environment(\.services) private var services

    var body: some View {
        LoadView({
            let on = try await services.account.twoStep.isOn()
            // The dates and the count are extra: without them the page still turns two-factor on and off.
            return (try? await services.account.twoStep.status()) ?? TwoStepStatus(on: on)
        }) { TwoStepFlow(status: $0) }
            .navigationBarTitleDisplayMode(.large)
    }
}

private struct TwoStepFlow: View {
    @State var status: TwoStepStatus
    @Environment(\.services) private var services
    @Environment(\.theme) private var t
    @Environment(\.dismiss) private var dismiss
    @Environment(\.dynamicTypeSize) private var typeSize
    @Environment(Router.self) private var router
    @State private var key: (secret: String, url: URL)?
    @State private var backupCodes: [String]?
    @State private var turningOff = false
    @State private var turnedOff = false
    @State private var renewing = false
    @State private var confirmLeave = false
    @State private var code = ""
    @State private var busy = false
    @State private var error: String?

    var body: some View {
        Group {
            if let backupCodes {
                codes(backupCodes)
            } else if let key {
                setUp(key)
            } else if status.on {
                overview
            } else if let error {
                StatePage(symbol: "exclamationmark.triangle", title: "Could not load", text: error, action: ("Try again", { start() }))
                    .navigationTitle("Two-factor authentication")
            } else {
                ProgressView().navigationTitle("Two-factor authentication")
            }
        }
        // The backup codes show once: a tap or a swipe must not take the screen away without the question.
        .navigationBarBackButtonHidden(backupCodes != nil || busy)
        .interactiveDismissDisabled(backupCodes != nil)
        // Coming back to the screen keeps the key the person may already have in their app.
        .task { if !status.on && key == nil && backupCodes == nil && !busy { start() } }
        // Here and not on the status list: new codes replace that list while the sheet is still up.
        .sheet(isPresented: $renewing) {
            CodeSheet(title: "Make new backup codes?",
                      text: "The old codes stop working. Enter a code from your authenticator to confirm.",
                      action: "Make codes") { code in
                backupCodes = try await services.account.twoStep.newBackupCodes(code)
            }
        }
        // The page is left once the sheet is gone.
        .sheet(isPresented: $turningOff, onDismiss: { if turnedOff { dismiss() } }) {
            CodeSheet(title: "Turn off two-factor?",
                      text: "A new sign-in will then need only your password, which is less safe. Your backup codes stop working too. Enter a code from your authenticator to confirm.",
                      action: "Turn off", destructive: true) { code in
                try await services.account.twoStep.turnOff(code)
                router.toast("Two-factor authentication turned off.")
                turnedOff = true
            }
        }
    }

    // MARK: A71

    private var overview: some View {
        List {
            Section {
                HStack {
                    SettingsRow("Two-factor authentication", symbol: "shield", leads: nil)
                    GreenPill("On")
                        .accessibilityLabel("Two-factor on")
                }
                .accessibilityElement(children: .combine)
                if let added = status.added { LabeledContent("Added", value: added.dayText) }
                if let used = status.lastUsed { LabeledContent("Last used", value: used.detailText) }
            }
            Section {
                if let left = status.codesLeft {
                    SettingsRow("Codes left", symbol: "key",
                                detail: left <= 2 ? "Make new codes before you run out." : nil,
                                value: status.codesTotal.map { "\(left) of \($0)" } ?? "\(left)", leads: nil)
                        .foregroundStyle(left <= 2 ? t.redText : t.text)
                }
                SettingsRow("Make new backup codes", symbol: "arrow.clockwise") { renewing = true }
            } header: {
                SectionHead("Backup codes")
            } footer: {
                Text("Each backup code works once. Making new codes stops the old ones working.")
            }
            Section {
                SettingsRow("Move to a new authenticator", symbol: "arrow.clockwise") { setUpAgain() }.disabled(busy)
                Button(role: .destructive) { turningOff = true } label: {
                    SettingsRow("Turn off two-factor", symbol: "trash", leads: nil)
                }
                .disabled(busy)
            } footer: {
                VStack(alignment: .leading) {
                    Text("Lost your authenticator? Sign in with a backup code, another signed-in device or your master key.")
                    ErrorLine(text: error)
                }
            }
        }
        .navigationTitle("Two-factor authentication")
    }

    // MARK: A69

    private func setUp(_ key: (secret: String, url: URL)) -> some View {
        FormPage("Two-factor authentication", text: "Scan the QR code with your authenticator app, then enter the 6-digit code.") {
            let layout = typeSize.isAccessibilitySize ? AnyLayout(VStackLayout(alignment: .leading, spacing: Space.md))
                : AnyLayout(HStackLayout(spacing: Space.lg))
            layout {
                QRCode(Data(key.url.absoluteString.utf8), side: 156, label: "QR code for your authenticator app")
                manual(key)
            }
            CodeBoxes(code: $code, failed: error != nil, id: "two-step-code", autoFocus: false) { _ in }
                .fitsWidth()
                .onChange(of: code) { if !code.isEmpty { error = nil } }
            ErrorLine(text: error)
        } buttons: {
            PrimaryButton(title: "Turn on", busy: busy) { turnOn() }.disabled(code.count < 6)
        }
    }

    private func manual(_ key: (secret: String, url: URL)) -> some View {
        VStack(alignment: .leading, spacing: Space.sm) {
            Text("Or enter this key").font(.footnote).foregroundStyle(t.textSecondary)
            Text(grouped(key.secret)).font(.subheadline.monospaced()).foregroundStyle(t.textSecondary)
                .fixedSize(horizontal: false, vertical: true).privacySensitive()
            Button("Copy key") {
                services.system.copySecret(key.secret)
                router.toast("Key copied. The clipboard clears itself.")
            }
            .buttonStyle(.borderless).font(.subheadline.weight(.semibold)).underline()
            Link("Open in authenticator app", destination: key.url).font(.subheadline)
        }
    }

    private func grouped(_ secret: String) -> String {
        stride(from: 0, to: secret.count, by: 4).map { String(secret.dropFirst($0).prefix(4)) }.joined(separator: " ")
    }

    // MARK: A70

    private func codes(_ codes: [String]) -> some View {
        FormPage("Save your backup codes", text: "They won't be shown again. Each one works once if you lose your authenticator.") {
            CodeGrid(codes: codes)
            Button("Copy all codes", systemImage: "doc.on.doc") {
                let numbered = codes.enumerated().map { "\($0.offset + 1). \($0.element)" }
                services.system.copySecret((["Beebeeb backup codes"] + numbered).joined(separator: "\n"))
                router.toast("Backup codes copied. The clipboard clears itself.")
            }
            .buttonStyle(.glass)
            Text("Keep them apart from this iPhone: in a password manager or printed.")
                .font(.footnote).foregroundStyle(t.textSecondary)
        } buttons: {
            PrimaryButton(title: "I've saved them", busy: busy) { saved() }
        }
        .toolbar {
            ToolbarItem(placement: .cancellationAction) {
                Button("Back", systemImage: "chevron.backward") { confirmLeave = true }
            }
        }
        .confirmationDialog("Did you save your backup codes? They won't be shown again.", isPresented: $confirmLeave,
                            titleVisibility: .visible) {
            Button("Leave", role: .destructive) { dismiss() }
            Button("Cancel", role: .cancel) {}
        }
    }

    /// Back to the status, read again, so it counts the new codes.
    private func saved() {
        run {
            status = (try? await services.account.twoStep.status()) ?? status
            backupCodes = nil
        }
    }

    private func start() {
        run { key = try await services.account.twoStep.start() }
    }

    private func setUpAgain() {
        run {
            if try await services.session.stepUp("Set up two-factor authentication again") {
                code = ""
                key = try await services.account.twoStep.start()
            }
        }
    }

    private func turnOn() {
        guard code.count == 6, !busy else { return }
        run {
            backupCodes = try await services.account.twoStep.confirm(code)
            status.on = true
            key = nil
        }
    }

    private func run(_ work: @escaping @MainActor () async throws -> Void) {
        busy = true
        error = nil
        Task {
            do { try await work() } catch {
                self.error = (error as? DriveError)?.code == "invalid_code" ? "Invalid code. Try again." : error.words
                // On the page that is already on there is no other place for it.
                if key == nil && status.on { router.fail(error) }
            }
            busy = false
        }
    }
}

/// The backup codes, numbered, in two columns; one when the text is large. Each is read digit by digit.
private struct CodeGrid: View {
    @Environment(\.theme) private var t
    @Environment(\.dynamicTypeSize) private var typeSize
    let codes: [String]

    var body: some View {
        LazyVGrid(columns: Array(repeating: GridItem(.flexible()), count: typeSize.isAccessibilitySize ? 1 : 2), spacing: Space.md) {
            ForEach(Array(codes.enumerated()), id: \.offset) { index, code in
                HStack(spacing: Space.sm) {
                    Text(verbatim: "\(index + 1)").font(.caption.monospaced()).foregroundStyle(t.textTertiary)
                    Text(verbatim: code).font(.body.monospaced())
                    Spacer(minLength: 0)
                }
                .accessibilityElement(children: .ignore)
                .accessibilityLabel("Code \(index + 1): \(code.map(String.init).joined(separator: " "))")
            }
        }
        .padding(Space.lg)
        .background(t.card, in: RoundedRectangle(cornerRadius: Radius.xl))
        .privacySensitive()
    }
}
