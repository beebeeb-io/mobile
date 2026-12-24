import DriveCore
import Foundation
import Observation

/// Account, two-step, data export, deletion and the 12 words. Every rule is core's or the server's.
@MainActor @Observable final class LiveAccount: AccountService, TwoStepService, ExportService, DeletionService, WordsService {
    private(set) var summary: AccountSummary?
    /// Kept through a lock: the person is in their mail for the code.
    private(set) var pendingEmail: String?
    private let c: LiveContext
    /// Sent with the two-step secret, shown once the first code is right. Kept through a lock, as is the looked-up
    /// sign-in below: the person is in another app or at another device meanwhile.
    @ObservationIgnored private var backupCodes: [String] = []
    /// The waiting sign-in that was looked up, for `approve` and `deny`.
    @ObservationIgnored private var approval: (code: String, flow: ApprovalFlow)?

    var twoStep: any TwoStepService { self }
    var export: any ExportService { self }
    var deletion: any DeletionService { self }
    var words: any WordsService { self }

    init(_ c: LiveContext) {
        self.c = c
        c.onOpen { [weak self] in try? await self?.load() }
        c.onClose { [weak self] in self?.summary = nil }
        c.onSignOut("two-step setup") { [weak self] in
            self?.backupCodes = []
            self?.approval = nil
            self?.pendingEmail = nil
        }
    }

    // MARK: Account

    private struct Me: Decodable { let userId: String; let email: String; let totpEnabled: Bool?; let emailVerified: Bool?; let frozenAt: String? }
    private struct Profile: Decodable { let displayName: String? }

    private func load() async throws {
        let me: Me = try await c.json("GET", "/api/v1/auth/me")
        let profile: Profile? = try? await c.json("GET", "/api/v1/me/profile")
        let asked: Deletion? = try? await c.json("GET", "/api/v1/auth/account/deletion")
        guard c.userID != nil else { return }
        summary = AccountSummary(userID: me.userId, email: me.email, name: profile?.displayName ?? "", emailVerified: me.emailVerified,
                                 frozen: me.frozenAt != nil, deletionDate: asked.map(\.until) ?? summary?.deletionDate)
    }

    func setName(_ name: String) async throws {
        _ = try await run { try $0.setDisplayName(name: name) }
        summary?.name = name.trimmingCharacters(in: .whitespacesAndNewlines)
    }

    func changeEmail(_ email: String, password: String) async throws {
        let (check, key) = try binding()
        let done = try await run { try $0.changeEmail(newEmail: email, password: password, recoveryCheckB64: check, x25519PublicB64: key) }
        summary?.email = done.email ?? email
        pendingEmail = email.lowercased()
    }

    func changePassword(_ old: String, _ new: String) async throws {
        let (check, key) = try binding()
        let policy = try await policy()
        let breach = await breachCheck(new, policy: policy.bodyJson)?.handle
        c.changingPassword = true
        defer { c.changingPassword = false }
        let done = try await run {
            try $0.changePassword(current: old, newPassword: new, recoveryCheckB64: check, x25519PublicB64: key,
                                  onboardingStatus: policy.status, onboardingBody: policy.bodyJson, breachCheck: breach)
        }
        // The server ends the old session and hands out a new one.
        if let token = done.sessionToken { c.replaceSession(token) }
    }

    private func policy() async throws -> AuthHttpResponse {
        try await c.send(AuthHttpRequest(method: "GET", path: "/api/v1/onboarding", bodyJson: nil, needsSession: false, confirmToken: nil))
    }

    private func passwordRules(_ policy: String) -> [String: Any]? {
        let document = (try? JSONSerialization.jsonObject(with: Data(policy.utf8))) as? [String: Any]
        return (document?["policy"] as? [String: Any] ?? document)?["password"] as? [String: Any]
    }

    /// Core's words on it are a rule for the length, a meter and a verdict on the leak check.
    func checkPassword(_ password: String) async throws -> PasswordVerdict {
        let policy = try await policy()
        guard policy.status == 200 else { throw DriveError(policy) }
        let least = passwordRules(policy.bodyJson)?["min_length"] as? Int ?? 0
        let found = evaluatePassword(password: password, minLength: UInt32(clamping: least))
        guard found.meetsMinimum else {
            return PasswordVerdict(strong: false, text: "Use at least \(found.minLength) characters.")
        }
        switch await breachCheck(password, policy: policy.bodyJson)?.verdict {
        case .breached: return PasswordVerdict(strong: false, text: refusal("password_breached").text)
        case .checkFailedBlocked: return PasswordVerdict(strong: false, text: refusal("breach_check_blocked").text)
        case .clean, .checkFailedAllowed, .notRequired, nil: break
        }
        if found.strength == .strong { return PasswordVerdict(strong: true, text: "Strong.") }
        let text = switch found.hint {
        case .none: "Good."
        case .needMoreCharacters: "Good enough. More characters make it stronger."
        case .mixCaseAndAddNumberOrSymbol: "Good enough. Capitals and a number or symbol make it stronger."
        case .mixCase: "Good enough. Capitals and small letters make it stronger."
        case .addNumberOrSymbol: "Good enough. A number or symbol makes it stronger."
        }
        return PasswordVerdict(strong: found.strength == .good, text: text)
    }

    /// Asks the server's breach list with the five characters core gives. Whether an outage blocks is core's verdict.
    private func breachCheck(_ password: String, policy: String) async -> (handle: BreachCheckHandle, verdict: BreachVerdictDto?)? {
        guard let check = passwordRules(policy)?["breach_check"] as? [String: Any], let endpoint = check["endpoint"] as? String,
              endpoint.hasPrefix("/api/") else { return nil }
        let handle = BreachCheckHandle(password: password)
        let prefix = handle.prefix()
        var body: String?
        if let url = URL(string: endpoint.replacingOccurrences(of: "{prefix}", with: prefix), relativeTo: c.apiBase),
           let (data, response) = try? await URLSession.shared.data(from: url),
           (response as? HTTPURLResponse)?.statusCode == 200, data.count <= 262_144 {
            body = String(decoding: data, as: UTF8.self)
        }
        let verdict = try? handle.evaluate(requestedPrefix: prefix, body: body, failOpen: check["fail_open"] as? Bool ?? false)
        return (handle, verdict)
    }

    private func binding() throws -> (recoveryCheck: String, publicKey: String) {
        guard let key = c.vaultKey else { throw DriveError(kind: .locked, text: "Unlock Beebeeb Drive first.") }
        do {
            return (try key.computeRecoveryCheck().base64EncodedString(),
                    try deriveX25519Public(privateKey: key.deriveX25519Private()).base64EncodedString())
        } catch { throw DriveError(error) }
    }

    private struct Devices: Decodable {
        struct Device: Decodable { let id: String; let name: String?; let kind: String?; let lastActiveAt: String?; let isCurrent: Bool; let countryCode: String? }
        let devices: [Device]
    }

    func sessions() async throws -> [DeviceSession] {
        let answer: Devices = try await c.json("GET", "/api/v1/account/devices")
        return answer.devices.map {
            DeviceSession(id: $0.id, name: $0.name ?? "Unnamed device", platform: $0.kind ?? "", lastSeen: serverDate($0.lastActiveAt),
                          current: $0.isCurrent, country: $0.countryCode)
        }
    }

    private struct Nothing: Decodable {}

    func endSession(_ id: String) async throws {
        let _: Nothing = try await c.json("DELETE", "/api/v1/account/devices/\(id)")
    }

    private struct Tracking: Decodable { let trackingOptedIn: Bool }

    func tracking() async throws -> Bool {
        let answer: Tracking = try await c.json("GET", "/api/v1/me/tracking")
        return answer.trackingOptedIn
    }

    func setTracking(_ on: Bool) async throws {
        if on {
            _ = try await run { try $0.setActivityLogging(on: true, password: nil) }
        } else {
            try await confirmed("PUT", "/api/v1/me/tracking", "{\"opted_in\":false}")
        }
    }

    func freeze() async throws {
        let _: Nothing = try await c.json("POST", "/api/v1/me/freeze")
        summary?.frozen = true
    }

    func unfreeze() async throws {
        let _: Nothing = try await c.json("POST", "/api/v1/me/unfreeze")
        summary?.frozen = false
    }

    /// A call the server only takes with a fresh password confirmation: the view asks `stepUp` first.
    private func confirmed(_ method: String, _ path: String, _ body: String, token: String? = nil) async throws {
        guard let token = token ?? c.takeConfirmation() else { throw refusal("confirmation_required") }
        let answer = try await c.send(AuthHttpRequest(method: method, path: path, bodyJson: body, needsSession: true, confirmToken: token))
        guard (200..<300).contains(answer.status) else { throw DriveError(answer) }
    }

    // MARK: Email change, second step

    private struct Changed: Decodable { let email: String }

    func confirmEmailChange(_ code: String) async throws {
        do {
            let done: Changed = try await c.json("POST", "/api/v1/me/email/verify", ["code": code.filter(\.isNumber)])
            summary?.email = done.email
            summary?.emailVerified = true
            pendingEmail = nil
        } catch let error as DriveError where error.kind == .refused {
            throw refusal("invalid_code")
        }
    }

    func resendEmailChangeCode() async throws {
        let _: Nothing = try await c.json("POST", "/api/v1/me/email/resend")
    }

    // MARK: Sign-in and security

    private struct Security: Decodable {
        struct TwoFactor: Decodable { let totp: Bool }
        let passwordChangedAt: String?
        let twoFactor: TwoFactor
        let sessionsCount: Int
    }

    func security() async throws -> SecurityOverview {
        let answer: Security = try await c.json("GET", "/api/v1/account/security")
        return SecurityOverview(passwordChanged: serverDate(answer.passwordChangedAt), twoStepOn: answer.twoFactor.totp,
                                sessions: answer.sessionsCount)
    }

    func checkup() async throws -> [CheckupFactor] {
        let answer = try await c.send(AuthHttpRequest(method: "GET", path: "/api/v1/account/security-score", bodyJson: nil,
                                                      needsSession: true, confirmToken: nil))
        guard (200..<300).contains(answer.status) else { throw DriveError(answer) }
        let body = (try? JSONSerialization.jsonObject(with: Data(answer.bodyJson.utf8))) as? [String: Any]
        // Where the server says it does not know, the line is left out rather than shown as not done.
        let honest = body?["honest"] as? [String: Any] ?? [:]
        return (body?["factors"] as? [[String: Any]] ?? []).compactMap { factor in
            guard let key = factor["key"] as? String, let done = factor["satisfied"] as? Bool, !(honest[key] is NSNull) else { return nil }
            return CheckupFactor(key: key, done: done)
        }
    }

    private struct Activity: Decodable {
        struct Event: Decodable {
            let id: String; let type: String; let description: String; let device: String?; let countryCode: String?; let createdAt: String
        }
        let events: [Event]
    }

    func activity(after: String?) async throws -> Page<AccountEvent> {
        let offset = after.flatMap(Int.init) ?? 0
        let answer: Activity = try await c.json("GET", "/api/v1/me/activity?limit=50&offset=\(offset)")
        // Sign-in activity is never about files.
        let events = answer.events.compactMap { event -> AccountEvent? in
            guard !event.type.hasPrefix("file."), !event.type.hasPrefix("share."), let at = serverDate(event.createdAt) else { return nil }
            return AccountEvent(id: event.id, what: event.description, at: at, country: event.countryCode, device: event.device,
                                type: event.type)
        }
        return Page(items: events, next: answer.events.count == 50 ? String(offset + 50) : nil)
    }

    func endOtherSessions() async throws {
        _ = try await run { try $0.revokeOtherSessions() }
    }

    // MARK: Approve a sign-in

    func approvalRequest(_ code: String) async throws -> ApprovalRequest {
        do {
            let flow = try ApprovalFlow(code: code)
            let answer = try await c.send(flow.start())
            let facts = try flow.onLookupResponse(response: answer)
            approval = (code, flow)
            return ApprovalRequest(code: code, country: facts.country, address: facts.ip, requested: serverDate(facts.requestedAt),
                                   expires: serverDate(facts.expiresAt), device: facts.deviceName, app: facts.client, os: facts.os)
        } catch { throw approvalError(error) }
    }

    private func approvalFlow(_ request: ApprovalRequest) throws -> ApprovalFlow {
        guard let approval, approval.code == request.code else { throw DriveError(kind: .notFound, text: "Enter the code again.") }
        return approval.flow
    }

    private static let approvalUnknown = DriveError(kind: .other, code: "result_unknown",
        text: "No answer came back. The other device can be signed in already. Check Devices and sessions.")

    /// Sends one step. No answer: core says whether it can be repeated or whether the outcome is unknown.
    private func sendApproval(_ request: AuthHttpRequest, _ flow: ApprovalFlow) async throws -> AuthHttpResponse {
        do { return try await c.send(request) } catch let lost {
            do { try flow.onUnanswered() } catch {
                approval = nil
                throw Self.approvalUnknown
            }
            throw lost
        }
    }

    func approve(_ request: ApprovalRequest, password: String) async throws {
        let flow = try approvalFlow(request)
        guard let key = c.vaultKey else { throw DriveError(kind: .locked, text: "Unlock Beebeeb Drive first.") }
        do {
            var next = try await off { try flow.approve(typedCode: request.code, password: password, masterKey: key) }
            while true {
                let answer = try await sendApproval(next, flow)
                let step = try await off { try flow.onResponse(response: answer) }
                guard case let .send(more) = step else { break }
                next = more
            }
            approval = nil
        } catch {
            let failed = approvalError(error)
            // Before the claim core has the request under review again: the same tap can be repeated.
            guard !flow.codeMatches(typed: request.code) else { throw failed }
            approval = nil
            // The claim went out and the server gave no clear answer.
            if failed.kind == .unreachable { throw Self.approvalUnknown }
            throw failed
        }
    }

    func deny(_ request: ApprovalRequest) async throws {
        let flow = try approvalFlow(request)
        do {
            let answer = try await sendApproval(flow.deny(), flow)
            try flow.onDenyResponse(response: answer)
            approval = nil
        } catch { throw approvalError(error) }
    }

    private func approvalError(_ error: Error) -> DriveError {
        let error = DriveError(error)
        return switch error.code {
        case "request_not_found": DriveError(kind: .notFound, code: error.code, text: "That code is wrong, used or expired.")
        case "already_handled": DriveError(kind: .conflict, code: error.code, text: "Another device already answered this request.")
        case "invalid_credentials": refusal("wrong_password")
        default: error
        }
    }

    // MARK: Two-step

    func isOn() async throws -> Bool {
        let me: Me = try await c.json("GET", "/api/v1/auth/me")
        return me.totpEnabled ?? false
    }

    private struct Setup: Decodable { let secret: String; let qrUri: String; let backupCodes: [String] }

    /// Not core's flow: it forgets the enrollment after one wrong code, and the person must be able to try again.
    /// When two-step is already on, the view has asked `stepUp` first and its token goes with the request.
    func start() async throws -> (secret: String, url: URL) {
        let answer = try await c.send(AuthHttpRequest(method: "POST", path: "/api/v1/auth/2fa/setup", bodyJson: "{}",
                                                      needsSession: true, confirmToken: c.takeConfirmation()))
        guard (200..<300).contains(answer.status) else { throw DriveError(answer) }
        let decoder = JSONDecoder()
        decoder.keyDecodingStrategy = .convertFromSnakeCase
        guard let setup = try? decoder.decode(Setup.self, from: Data(answer.bodyJson.utf8)), let url = URL(string: setup.qrUri) else {
            throw DriveError(kind: .other, text: "Two-step setup could not start. Try again.")
        }
        backupCodes = setup.backupCodes
        return (setup.secret, url)
    }

    func confirm(_ code: String) async throws -> [String] {
        do {
            let _: Nothing = try await c.json("POST", "/api/v1/auth/2fa/enable", ["code": code.filter(\.isNumber)])
        } catch let error as DriveError where error.kind == .refused {
            throw refusal("invalid_code")
        }
        defer { backupCodes = [] }
        return backupCodes
    }

    func turnOff(_ code: String) async throws {
        _ = try await run { try $0.totpDisable(code: code) }
    }

    private struct TwoFactor: Decodable {
        let enabled: Bool; let addedAt: String?; let lastUsedAt: String?; let backupCodesLeft: Int?; let backupCodesTotal: Int?
    }

    func status() async throws -> TwoStepStatus {
        let answer: TwoFactor = try await c.json("GET", "/api/v1/me/two-factor")
        return TwoStepStatus(on: answer.enabled, added: serverDate(answer.addedAt), lastUsed: serverDate(answer.lastUsedAt),
                             codesLeft: answer.backupCodesLeft, codesTotal: answer.backupCodesTotal)
    }

    func newBackupCodes(_ code: String) async throws -> [String] {
        try await run { try $0.regenerateBackupCodes(code: code) }.backupCodes
    }

    // MARK: Export

    private struct Exports: Decodable {
        struct Export: Decodable {
            let exportId: String; let status: String; let fileCount: Int?; let totalBytes: Int64?; let expiresAt: String?
            let downloadUrl: String?
        }
        let exports: [Export]
    }

    private func latestExport() async throws -> Exports.Export? {
        let answer: Exports = try await c.json("GET", "/api/v1/me/data-export")
        return answer.exports.first
    }

    func state() async throws -> ExportState {
        guard let export = try await latestExport() else { return ExportState(phase: .none) }
        let expires = serverDate(export.expiresAt)
        let phase: ExportState.Phase = switch export.status {
        case "ready": expires.map { $0 < .now } == true ? .none : .ready
        case "failed": .failed
        case "expired": .none
        default: .building
        }
        return ExportState(phase: phase, files: export.fileCount, bytes: export.totalBytes, expires: expires)
    }

    func request() async throws {
        do {
            let _: Nothing = try await c.json("POST", "/api/v1/me/data-export")
        } catch let error as DriveError where error.kind == .conflict {
            throw DriveError(kind: .refused, code: "export_limit", text: "One export per day. Try again later.")
        }
    }

    func open() async throws -> URL {
        let failed = DriveError(kind: .other, code: "export", text: "This export is no longer available. Request a new one.")
        // The link carries its own token.
        guard let export = try await latestExport(), let link = export.downloadUrl,
              let url = URL(string: link, relativeTo: c.apiBase) else { throw failed }
        do {
            let (file, response) = try await URLSession.shared.download(from: url)
            guard (response as? HTTPURLResponse)?.statusCode == 200 else { throw failed }
            // The name's prefix is what sign-out and "Temporary files" sweep.
            let kept = URL.cachesDirectory.appending(path: "beebeeb-data-export-\(export.exportId).zip")
            try? FileManager.default.removeItem(at: kept)
            try FileManager.default.moveItem(at: file, to: kept)
            return kept
        } catch { throw DriveError(error) }
    }

    // MARK: Deletion

    private struct Deletion: Decodable {
        let state: String; let shredAfter: String?; let cancelUntil: String?
        /// nil = not scheduled.
        var until: Date? { state == "scheduled" ? serverDate(cancelUntil ?? shredAfter) : nil }
    }

    func overview() async throws -> DeletionOverview {
        let me: Me = try await c.json("GET", "/api/v1/auth/me")
        let asked: Deletion = try await c.json("GET", "/api/v1/auth/account/deletion")
        let used = try? await c.core { try $0.files().storageUsage().usedBytes }
        // The link in the e-mail schedules it: this is where the app hears of it.
        summary?.deletionDate = asked.until
        return DeletionOverview(email: me.email, bytes: used, emailSent: asked.state != "none", needsCode: me.totpEnabled ?? false,
                                scheduledUntil: asked.until)
    }

    func request(_ password: String, code: String?, storeRenewalKnown: Bool) async throws {
        _ = try await run {
            storeRenewalKnown ? try $0.deleteAccountKnowingStoreRenewal(password: password, code: code)
                : try $0.deleteAccount(password: password, code: code)
        }
    }

    /// The server asks no password and no code to mail the link again.
    func resend(code: String?) async throws {
        let _: Nothing = try await c.json("POST", "/api/v1/auth/account/delete-resend")
    }

    func cancel() async throws {
        let asked: Deletion = try await c.json("GET", "/api/v1/auth/account/deletion")
        switch asked.state {
        case "none": return
        // The server cannot withdraw a link that was not used yet, so this must not read as cancelled.
        case "requested":
            throw DriveError(kind: .refused, text: "Nothing is scheduled yet. Don't use the link in the email: it expires by itself within 24 hours.")
        default:
            // The server wants the password again for this: asked here when the screen did not.
            var token = c.takeConfirmation()
            if token == nil { token = try await c.confirmation("Confirm with your password to undo deleting your account") }
            try await confirmed("POST", "/api/v1/auth/account/delete-cancel", "{}", token: token)
            summary?.deletionDate = nil
        }
    }

    // MARK: 12 words

    func status() async throws -> WordsStatus {
        guard !FirstBuild.on else { return .hidden }
        // The account page asks this: an account that could not be read at unlock is read now.
        if summary == nil { try? await load() }
        let now = Int64(Date.now.timeIntervalSince1970 * 1000)
        switch try await keyEntry({ try $0.status(master: $1, nowMs: now) }).status {
        case .stored: return .stored
        case .notStored: return .notStored
        case .hidden, nil: return .hidden
        }
    }

    func reveal() async throws -> [String] {
        guard let words = try await keyEntry({ try $0.reveal(master: $1) }).words else {
            throw DriveError(kind: .notFound, text: "Your 12 words cannot be shown now.")
        }
        return words
    }

    func add(_ words: [String]) async throws {
        if summary == nil { try await load() }
        guard let user = c.userID, let email = summary?.email else { throw DriveError(kind: .locked, text: "Unlock Beebeeb Drive first.") }
        let phrase = words.map { $0.trimmingCharacters(in: .whitespaces).lowercased() }.joined(separator: " ")
        let base = c.apiBase.absoluteString
        let now = Int64(Date.now.timeIntervalSince1970 * 1000)
        _ = try await keyEntry {
            try $0.storeWords(master: $1, words: phrase, email: email, apiBase: base, userId: user, nowMs: now)
        }
    }

    private func keyEntry(_ begin: @escaping @Sendable (KeyEntryFlowHandle, MasterKeyHandle) throws -> KeyEntryStep) async throws -> KeyEntryStep {
        guard !FirstBuild.on else { throw DriveError(kind: .refused, text: "This test version doesn't keep or show your 12 words.") }
        guard let key = c.vaultKey else { throw DriveError(kind: .locked, text: "Unlock Beebeeb Drive first.") }
        let flow = KeyEntryFlowHandle()
        do {
            var step = try await off { try begin(flow, key) }
            while !step.done, let request = step.request {
                let answer = try? await c.send(request)
                step = try await off { try flow.resume(status: answer?.status, bodyJson: answer?.bodyJson ?? "") }
            }
            return step
        } catch let KeyEntryFfiError.KeyEntry(code) {
            throw refusal(code)
        }
    }

    // MARK: Core's account flows

    /// Codes a bare flow refusal carries on its own; every other code is explained by the server's answer.
    private static let generalCodes: Set<String> = ["server", "server_error", "statement_timeout", "unauthorized", "forbidden", "invalid_request"]
    private static let storeCodes: Set<String> = ["store_renewal_unconfirmed", "managed_by_apple", "managed_by_google", "managed_by_store"]

    /// Runs one flow to its end over core's request door, as the account package does: core judges each answer, and the
    /// store, the sentence and the wait of a refusal are read from the answer the same way for every account screen.
    private func run(_ begin: @escaping @Sendable (AccountFlowHandle) throws -> AccountFlowStep) async throws -> AccountFlowOutcome {
        let flow = AccountFlowHandle()
        defer { flow.abandon() }
        var step = try await off { try begin(flow) }
        while !step.done {
            let answer = try await c.send(AuthHttpRequest(method: step.method, path: step.path,
                                                          bodyJson: step.bodyJson.isEmpty ? nil : step.bodyJson,
                                                          needsSession: true, confirmToken: step.confirmToken))
            do {
                step = try await off { try flow.resume(status: answer.status, bodyText: answer.bodyJson, retryAfterSecs: answer.retryAfterSecs) }
            } catch let AccountFlowFfiError.Failed(code, wait, store) {
                throw explained(code: code, wait: wait, store: store, answer: answer)
            }
        }
        guard let outcome = step.outcome else { throw refusal("protocol") }
        return outcome
    }

    /// The first of `code` and `error` that reads as a stable code, as the account package reads a refused answer.
    private static func ownCode(_ answer: AuthHttpResponse) -> String? {
        let body = (try? JSONSerialization.jsonObject(with: Data(answer.bodyJson.utf8))) as? [String: Any]
        return ["code", "error"].compactMap { body?[$0] as? String }.first { $0.range(of: "^[a-z][a-z0-9_]{2,63}$", options: .regularExpression) != nil }
    }

    /// What a refusal means to the person: a store that keeps charging, a wait, a signed-out session, or the code itself.
    private func explained(code: String, wait: UInt64?, store: String?, answer: AuthHttpResponse) -> Error {
        let body = (try? JSONSerialization.jsonObject(with: Data(answer.bodyJson.utf8))) as? [String: Any] ?? [:]
        let own = (200..<300).contains(answer.status) ? nil : Self.ownCode(answer)
        if own == "account_deleted" { return DriveError(kind: .signedOut, code: "account_deleted", text: "This account was deleted.") }
        if answer.status == 429 {
            return DriveError(kind: .waitSeconds(Int(answer.retryAfterSecs ?? wait ?? 30)), code: "rate_limited",
                              text: "Too many tries. Wait \(Int(answer.retryAfterSecs ?? wait ?? 30)) seconds and try again.")
        }
        if code == "unauthorized" { return DriveError.sessionOver }
        let named = !Self.generalCodes.contains(code) ? code : (own.flatMap { Self.generalCodes.contains($0) ? nil : $0 } ?? code)
        if Self.storeCodes.contains(named) {
            return renewal(named, store: store, body: body, answer: answer)
        }
        if !Self.generalCodes.contains(code) || (own != nil && !Self.generalCodes.contains(own!)) {
            return refusal(named, wait: wait, status: Int(answer.status))
        }
        switch answer.status {
        case 403: return DriveError(kind: .refused, code: own ?? code, text: "That isn't allowed on this account.")
        case 404: return refusal("not_found", wait: nil, status: 404)
        case 409: return refusal("conflict", wait: nil, status: 409)
        default: return refusal("server_error", wait: wait, status: Int(answer.status))
        }
    }

    /// A plan a store keeps charging for: the notice tells which store, and whether going on gets past it.
    private func renewal(_ code: String, store: String?, body: [String: Any], answer: AuthHttpResponse) -> AppleRenewal {
        let named = store ?? body["store"] as? String
        let billing: BillingStore? = switch named {
        case "apple", "managed_by_apple": .appStore
        case "google_play", "managed_by_google", "managed_by_store": .googlePlay
        default: code == "managed_by_apple" ? .appStore : ["managed_by_google", "managed_by_store"].contains(code) ? .googlePlay : nil
        }
        let canContinue = body["can_continue"] as? Bool == true
        return AppleRenewal(manageURL: body["manage_url"] as? String, canContinue: canContinue, store: billing)
    }

    private func refusal(_ code: String, wait: UInt64? = nil, status: Int? = nil) -> DriveError {
        if code == "rate_limited" || wait != nil {
            let seconds = Int(wait ?? 30)
            return DriveError(kind: .waitSeconds(seconds), code: code, text: "Too many tries. Wait \(seconds) seconds and try again.")
        }
        let text = switch code {
        case "wrong_password": "Incorrect password."
        case "invalid_code": "That code isn't right."
        case "weak_password": "Choose a stronger password."
        case "same_password": "The new password is the same as the current one."
        case "password_breached": "This password is in a data breach. Choose another one."
        case "breach_check_blocked", "breach_check_missing": "We couldn't check this password. Try again in a moment."
        case "name_empty": "Enter a name."
        case "name_too_long": "That name is too long."
        case "invalid_email": "That email address isn't right."
        case "email_in_use": "That email address is already used."
        case "second_factor_required": "Enter your two-step code."
        case "confirmation_required": "Confirm with your password, then try again."
        case "words_do_not_match": "Those 12 words aren't right for this account."
        case "store_renewal_unconfirmed", "managed_by_apple", "managed_by_google", "managed_by_store":
            "Your plan is still being paid. Only you can stop it in the App Store or Google Play. Nothing was deleted."
        case "delete_subscription_active": "Cancel your plan first. Nothing was deleted."
        case "delete_already_scheduled": "Deletion is already planned."
        case "delete_email_failed": "The email couldn't be sent. Try again."
        case "delete_not_scheduled": "Nothing is scheduled to delete."
        case "link_invalid": "That link isn't right or has expired."
        case "nothing_to_cancel": "There is nothing to cancel."
        case "current_device": "That is this device."
        case "device_not_found": "That device isn't on this account any more."
        case "no_email_change": "There is no email change waiting."
        case "password_locked": "Too many tries. Wait a moment and try again."
        case "unauthorized": "You've been signed out. Sign in again."
        case "opaque_unavailable": "This can't be done right now. Try again in a moment."
        case "server_error": "Beebeeb isn't answering. Try again in a moment."
        case "protocol": "Something went wrong. Try again."
        case "out_of_order": "Something went wrong. Try again."
        case "not_found": "It isn't there anymore."
        case "conflict": "It changed in the meantime. Try again."
        case "offline": "Couldn't reach Beebeeb. Check your connection and try again."
        default: "Something went wrong. Try again."
        }
        let kind: DriveError.Kind
        switch code {
        case "offline": kind = .offline
        case "unauthorized": kind = .signedOut
        case "server_error": kind = .unreachable
        case "delete_already_scheduled", "conflict": kind = .conflict
        case "delete_subscription_active": kind = .refused
        case "not_found": kind = .notFound
        default: kind = status.flatMap { (s: Int) -> DriveError.Kind? in s >= 500 ? .unreachable : s == 404 ? .notFound : nil } ?? .refused
        }
        return DriveError(kind: kind, code: code, text: text)
    }
}

/// Core's key stretching takes seconds: never on the main thread.
private func off<T: Sendable>(_ work: @escaping @Sendable () throws -> T) async throws -> T {
    try await Task.detached(priority: .userInitiated) { try work() }.value
}

/// The server's RFC 3339 times, with or without a fraction.
private func serverDate(_ text: String?) -> Date? {
    guard let text else { return nil }
    return (try? Date(text, strategy: Date.ISO8601FormatStyle(includingFractionalSeconds: true))) ?? (try? Date(text, strategy: .iso8601))
}
