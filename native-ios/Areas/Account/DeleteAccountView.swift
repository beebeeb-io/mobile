import BeebeebAccountKit
import BeebeebUIKit
import DriveCore
import DriveKit
import LocalAuthentication
import SwiftUI

/// Delete the account (A58, A80 to A83).
struct DeleteAccountView: View {
    @Environment(\.services) private var services
    @Environment(Router.self) private var router

    var body: some View {
        LoadView({ try await services.account.deletion.overview() }) { DeleteFlow(overview: $0) }
            .navigationBarTitleDisplayMode(.large)
            // As a sheet (from the words screens) there is no Back; every step, and a failed load, can be closed.
            .toolbar {
                if let top = router.presented.last, top.route == .deleteAccount, top.path.isEmpty {
                    ToolbarItem(placement: .topBarTrailing) { Button("Close", systemImage: "xmark") { router.dismiss() } }
                }
            }
    }
}

private struct DeleteFlow: View {
    private enum Step { case what, code, renewal, plan, email, scheduled, cancelled }
    /// Where a plan that still blocks deletion is paid for.
    private enum PaidAt { case web, appStore, googlePlay }

    @State var overview: DeletionOverview
    @Environment(\.services) private var services
    @Environment(\.theme) private var t
    @Environment(\.dismiss) private var dismiss
    @Environment(\.openURL) private var openURL
    @Environment(\.scenePhase) private var phase
    @Environment(Router.self) private var router
    @Environment(\.purchaseAccess) private var purchase: PurchaseAccess?
    @ScaledMetric(relativeTo: .title) private var tile: CGFloat = 72
    @State private var step: Step
    @State private var confirmation = ""
    @State private var understood = false
    @State private var password = ""
    @State private var wrongPassword = false
    @State private var code = ""
    @State private var backup = false
    /// The server said that a store goes on charging for the plan.
    @State private var renewal: AppleRenewal?
    /// Where the plan that stops the deletion is paid for.
    @State private var paidAt: PaidAt?
    /// The person chose to go on all the same. Forgotten with this page.
    @State private var renewalKnown = false
    /// "I know, go on" waits a second after the page shows, so a second tap from step 1 cannot skip the notice.
    @State private var canGoOn = false
    @State private var confirmSignOut = false
    @State private var busy = false
    @State private var error: String?

    init(overview: DeletionOverview) {
        _overview = State(initialValue: overview)
        _step = State(initialValue: overview.scheduledUntil != nil ? .scheduled : overview.emailSent ? .email : .what)
    }

    var body: some View {
        Group {
            switch step {
            case .what: what
            case .code: secondFactor
            case .renewal: storePlan
            case .plan: planFirst
            case .email: email
            case .scheduled: scheduled
            case .cancelled: cancelled
            }
        }
        // Step 2 goes back to step 1, not out of the flow. Step 4 keeps Back: the person goes on using the app.
        .navigationBarBackButtonHidden(step == .code || step == .renewal || step == .plan || step == .cancelled || busy)
        .interactiveDismissDisabled(busy)
    }

    // MARK: A58

    private var ready: Bool { confirmation == "DELETE" && understood && !password.isEmpty }

    private var what: some View {
        FormPage("Delete your Beebeeb account?",
                 text: "After you confirm by email, you can still undo it until a date we show you. After that, it can't be undone.") {
            StepProgress(step: 1, of: 4)
            SectionHead("What gets deleted")
            VStack(alignment: .leading, spacing: Space.md) {
                SettingsRow("Every product's data", symbol: "folder", detail: "Drive, Pass, VPN, Chat and Mail", leads: nil)
                SettingsRow("Shared links", symbol: "link", detail: "Stop working when it is deleted", leads: nil)
                SettingsRow("Team access", symbol: "person.2", detail: "Memberships revoked", leads: nil)
                SettingsRow("Every device", symbol: "iphone", detail: "Signed out", leads: nil)
            }
            .padding(Space.lg)
            .background(t.card, in: RoundedRectangle(cornerRadius: Radius.xl))
            Text(["Audit logs are kept for 12 months.", stored].compactMap { $0 }.joined(separator: " "))
                .font(.footnote).foregroundStyle(t.textSecondary)
            VStack(alignment: .leading, spacing: Space.xs) {
                BBField(title: "Password", text: $password, secure: true,
                        error: wrongPassword ? "Incorrect password. Nothing was deleted." : nil)
                    .textContentType(.password)
                    .onChange(of: password) { wrongPassword = false }
                Text("Enter your password to continue.").font(.footnote).foregroundStyle(t.textSecondary)
            }
            BBField(title: "Type DELETE to confirm", text: $confirmation)
            Toggle("I understand my files are encrypted and cannot be recovered after deletion.", isOn: $understood)
                .font(.subheadline)
                .inkSwitch()
            ErrorLine(text: error)
        } buttons: {
            RedButton(title: "Continue", busy: busy) { proceed() }.disabled(!ready)
            QuietButton(title: "Cancel") { dismiss() }.disabled(busy)
        }
    }

    private var stored: String? {
        guard let files = overview.files, let bytes = overview.bytes else { return nil }
        return "Drive now holds \(files.formatted()) files, \(bytes.formatted(.byteCount(style: .file)))."
    }

    private func proceed() {
        if overview.needsCode {
            error = nil
            code = ""
            step = .code
        } else {
            run {
                // Without two-factor, Face ID guards this iPhone (A80); the server checks the password and the mailed link.
                // Whoever went on after the notice about Apple was asked already.
                if !renewalKnown { guard try await ownerConfirms() else { return } }
                try await request(nil)
            }
        }
    }

    /// Face ID or the passcode; false for a cancelled prompt. An iPhone without a passcode has nothing to ask.
    private func ownerConfirms() async throws -> Bool {
        guard LAContext().canEvaluatePolicy(.deviceOwnerAuthentication, error: nil) else { return true }
        do {
            return try await LAContext().evaluatePolicy(.deviceOwnerAuthentication, localizedReason: "Delete your Beebeeb account")
        } catch let failure as LAError where [.userCancel, .systemCancel, .appCancel].contains(failure.code) {
            return false
        }
    }

    // MARK: A80

    private var secondFactor: some View {
        FormPage("Confirm it's you",
                 text: backup ? "Enter one of your 8-digit backup codes." : "Enter a code from your authenticator app.") {
            StepProgress(step: 2, of: 4)
            CodeBoxes(code: $code, length: backup ? 8 : 6, failed: error != nil, id: "delete-code") { _ in }
                .id(backup)
                .fitsWidth()
                .onChange(of: code) { if !code.isEmpty { error = nil } }
            ErrorLine(text: error)
            Button(backup ? "Use your authenticator app" : "Use a backup code") {
                code = ""
                error = nil
                backup.toggle()
            }
            .buttonStyle(.borderless).underline()
        } buttons: {
            RedButton(title: "Continue", busy: busy) { run { try await request(code) } }
                .disabled(code.count < (backup ? 8 : 6))
        }
        .toolbar {
            ToolbarItem(placement: .cancellationAction) {
                Button("Back", systemImage: "chevron.backward") {
                    error = nil
                    step = .what
                }
                .disabled(busy)
            }
        }
    }

    private func request(_ code: String?) async throws {
        do {
            try await services.account.deletion.request(password, code: code, storeRenewalKnown: renewalKnown)
        } catch let failure as AppleRenewal {
            // The password and the code stay for "I know, go on": the server used neither.
            renewal = failure
            if failure.canContinue, !renewalKnown {
                if let store = failure.store { paidAt = store == .appStore ? .appStore : .googlePlay }
                step = .renewal
            } else {
                planFirst(store: failure.store)
            }
            return
        } catch let failure as DriveError where failure.code == "wrong_password" {
            // Also from step 2: the password is on step 1.
            wrongPassword = true
            self.code = ""
            step = .what
            return
        } catch let failure as DriveError where failure.code == "second_factor_required" {
            // Two-step was turned on meanwhile, or the code is asked after the notice.
            self.code = ""
            overview.needsCode = true
            step = .code
            return
        } catch let failure as DriveError where failure.code == "invalid_code" || failure.code == "wrong_code" {
            // After the notice the code can be wrong or run out: stay where the code is asked.
            self.code = ""
            if step == .renewal { overview.needsCode = true; step = .code }
            throw failure
        } catch let failure as DriveError where failure.code == "delete_subscription_active" {
            // A plan still paid: the store or the web has to be cancelled first.
            planFirst(store: nil)
            return
        } catch let failure as DriveError where Self.storeRefused.contains(failure.code) {
            planFirst(store: failure.code == "managed_by_apple" ? .appStore : .googlePlay)
            return
        } catch let failure as DriveError where failure.code == "delete_already_scheduled" || Self.unsure.contains(failure.kind) {
            // An answer that got lost, or the deletion is already planned: read what the server has.
            let now = try? await services.account.deletion.overview()
            if let now {
                overview = now
                if now.scheduledUntil != nil {
                    password = ""
                    self.code = ""
                    renewalKnown = false
                    step = .scheduled
                    return
                }
                if now.emailSent {
                    password = ""
                    self.code = ""
                    renewalKnown = false
                    step = .email
                    return
                }
            }
            throw failure
        }
        password = ""
        self.code = ""
        renewalKnown = false
        step = .email
    }

    private static let storeRefused: Set<String> = ["store_renewal_unconfirmed", "managed_by_apple", "managed_by_google", "managed_by_store"]
    private static let unsure: Set<DriveError.Kind> = [.offline, .unreachable, .other]

    // MARK: A plan that renews through a store

    /// Said once before the deletion is asked for: only the person can stop that plan.
    private var storePlan: some View {
        let store: BillingStore? = renewal?.store ?? (paidAt == .appStore ? BillingStore.appStore : paidAt == .googlePlay ? BillingStore.googlePlay : nil)
        let text = switch store {
        case .appStore?:
            "Your plan is paid through Apple, and deleting your account doesn't stop it: only you can, in your App Store subscriptions. Until you do, Apple keeps charging you."
        case .googlePlay?:
            "Your plan is paid through Google, and deleting your account doesn't stop it: only you can, in your Google Play subscriptions. Until you do, Google keeps charging you."
        default:
            "Your plan is paid in an app store, and deleting your account doesn't stop it: only you can, in the subscriptions of that store. Until you do, the store keeps charging you."
        }
        return FormPage("Delete your Beebeeb account?") {
            InfoBox(symbol: "creditcard", title: "Your account is not deleted yet.", text: text)
            ErrorLine(text: error)
        } buttons: {
            if let renewal {
                if store == .appStore, let url = renewal.manageURL {
                    GlassButton(title: "Open App Store subscriptions") { openURL(url) }
                }
                if renewal.canContinue {
                    RedButton(title: "I know, go on", busy: busy) {
                        renewalKnown = true
                        run { try await request(code.isEmpty ? nil : code) }
                    }
                    .disabled(!canGoOn)
                }
            }
            QuietButton(title: "Cancel") { dismiss() }.disabled(busy)
        }
        .toolbar {
            ToolbarItem(placement: .cancellationAction) {
                Button("Back", systemImage: "chevron.backward") {
                    error = nil
                    code = ""
                    renewalKnown = false
                    step = .what
                }
                .disabled(busy)
            }
        }
        // The title stays the same, so VoiceOver is told that the page changed.
        .onAppear {
            canGoOn = false
            AccessibilityNotification.ScreenChanged().post()
        }
        .task {
            try? await Task.sleep(for: .seconds(1))
            guard !Task.isCancelled else { return }
            canGoOn = true
        }
    }

    /// The server refused because the plan is still paid and nothing may go on: it is cancelled first, elsewhere.
    private func planFirst(store: BillingStore?) {
        password = ""
        code = ""
        renewalKnown = false
        paidAt = store.map { $0 == .appStore ? .appStore : .googlePlay }
        step = .plan
        guard paidAt == nil else { return }
        Task {
            // Where the plan is paid for: the same answer the plan page reads.
            guard let purchase, let answer = try? await purchase.billing() else { return }
            let source: PaidAt? = switch answer.source {
            case "apple": .appStore
            case "google_play": .googlePlay
            case "web": .web
            default: nil
            }
            if step == .plan, let source { paidAt = source }
        }
    }

    private var planFirst: some View {
        let note: (symbol: String, title: String, text: String) = switch paidAt {
        case .web?:
            ("globe", "Managed on the web", "Sign in to your account on the web and cancel the plan there.")
        case .appStore?:
            ("creditcard", "Paid in the App Store", "Cancel it in your App Store subscriptions.")
        case .googlePlay?:
            ("creditcard", "Paid in Google Play", "Cancel it in the Google Play subscriptions, on an Android device.")
        case nil:
            ("creditcard", "Where you bought it",
             "Cancel it in the place where you pay for it: the web, the App Store or Google Play. Can't find it? Write to support@beebeeb.io.")
        }
        return FormPage("Cancel your plan first",
                        text: "This account has a Beebeeb plan that is still being paid. Cancel it, then come back here. Nothing was deleted.") {
            InfoBox(symbol: note.symbol, title: note.title, text: note.text)
            ErrorLine(text: error)
        } buttons: {
            if paidAt == .appStore {
                GlassButton(title: "Open App Store subscriptions") { openURL(URL(string: "https://apps.apple.com/account/subscriptions")!) }
            }
            PrimaryButton(title: "I've cancelled it", busy: busy) {
                run {
                    let now = try await services.account.deletion.overview()
                    overview = now
                    if now.scheduledUntil != nil { step = .scheduled }
                    else if now.emailSent { step = .email }
                    else { step = .what }
                }
            }
            .disabled(busy)
            QuietButton(title: "Cancel") { dismiss() }.disabled(busy)
        }
    }

    // MARK: A81

    private var email: some View {
        FormPage("Check your email", text: "We sent a confirmation link to \(overview.email).") {
            StepProgress(step: 3, of: 4)
            InfoBox(symbol: "envelope", title: "Nothing is deleted until you use that link",
                    text: "If you didn't mean to do this, ignore the email: the link expires and nothing happens.")
            ResendLine {
                try await services.account.deletion.resend(code: nil)
                router.toast("A new link was sent.")
            }
            ErrorLine(text: error)
        } buttons: {
            GlassButton(title: "I've opened the link") {
                run {
                    try await check()
                    if step == .email { router.toast("The link has not been used yet.") }
                }
            }
            .disabled(busy)
            // The frame's "Cancel deletion" needs a server call that does not exist yet; an unused link expires by itself.
        }
        // Moves on by itself once the link is used, also when the app comes back from the mail.
        .task(id: phase) {
            while phase == .active && !Task.isCancelled {
                try? await Task.sleep(for: .seconds(5))
                if !Task.isCancelled { try? await check() }
            }
        }
    }

    private func check() async throws {
        let now = try await services.account.deletion.overview()
        overview = now
        if now.scheduledUntil != nil { step = .scheduled }
    }

    // MARK: A82

    private var scheduled: some View {
        let until = overview.scheduledUntil.map {
            "\($0.formatted(Date.FormatStyle(locale: Locale(identifier: "en_GB")).day().month(.wide))) at \($0.clockTime)"
        }
        return FormPage("Deletion scheduled", text: until.map { "Your account will be deleted after \($0)." }) {
            StepProgress(step: 4, of: 4)
            InfoBox(symbol: "clock", title: "You can undo it until then",
                    text: "The link in the email we sent to \(overview.email) undoes it too. You can also undo it here or by signing in. Until then everything works as usual.")
            Text("After that, every product's data is deleted and shredded. Then nothing can bring it back, not you, not Beebeeb.")
                .foregroundStyle(t.textSecondary)
            ErrorLine(text: error)
        } buttons: {
            PrimaryButton(title: "Undo deletion", busy: busy) {
                run {
                    // The server takes an undo only with the password again.
                    guard try await services.session.stepUp("Undo the account deletion") else { return }
                    try await services.account.deletion.cancel()
                    step = .cancelled
                }
            }
            QuietButton(title: "Sign out") { confirmSignOut = true }
                .signOutQuestion($confirmSignOut)
        }
    }

    // MARK: A83

    private var cancelled: some View {
        ContentUnavailableView {
            VStack(spacing: Space.md) {
                Image(systemName: "checkmark").font(.title).foregroundStyle(t.green)
                    .frame(width: tile, height: tile)
                    .background(t.greenTint, in: RoundedRectangle(cornerRadius: tile / 4, style: .continuous))
                    .accessibilityHidden(true)
                Text("Deletion cancelled").font(.title.weight(.bold)).accessibilityAddTraits(.isHeader)
            }
        } description: {
            Text("Your account is as it was. Nothing was deleted. We sent an email to say so.")
        }
        .safeAreaInset(edge: .bottom) {
            PrimaryButton(title: "Continue to Drive") {
                router.presented = []
                router.paths = [:]
                router.tab = .files
            }
            .padding(.horizontal, Space.lg).padding(.vertical, Space.sm)
        }
        .background(t.bg)
        .navigationTitle("")
        .onAppear { AccessibilityNotification.Announcement("Deletion cancelled").post() }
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
