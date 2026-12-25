import BeebeebAccountKit
import DriveCore
import Foundation
import os

/// The account screens' backend over core's sign-in, sign-up and recovery flows.
@MainActor final class LiveAuth: AuthBackend {
    weak var session: LiveSession?
    private let c: LiveContext
    /// Waiting for the two-step code. `token` is the session a right code gave: that code is spent, so a retry goes on
    /// from there.
    private var signingIn: (flow: SignInFlow, token: String?)?
    /// `sent` is the password of a sign-up whose last answer has not come: the account may be there.
    private var signingUp: (flow: SignupFlowHandle, email: String, words: [String]?, sent: String?)?
    private var recovering: Recovery?
    private let lengths = OSAllocatedUnfairLock(initialState: (code: 8, password: 12))

    /// Core's flow is spent by its last request, so the e-mail and the words stay to prove them once more.
    private struct Recovery {
        enum Step { case ready, restart, unsure, code }
        let email: String
        let phrase: String
        /// `LiveSession.locks` from when the words were entered.
        let since: Int
        var flow: PhraseRecoveryHandle
        var step = Step.ready
    }

    init(_ c: LiveContext) { self.c = c }

    nonisolated var codeLength: Int { lengths.withLock { $0.code } }
    nonisolated var minLength: Int { lengths.withLock { $0.password } }

    /// Errors reach the screens as the codes AccountKit looks for.
    private func kit<T>(_ work: (LiveSession) async throws -> T) async throws -> T {
        do {
            guard let session else { throw DriveError(kind: .other, text: "") }
            return try await work(session)
        } catch let error as AccountKitError {
            throw error
        } catch {
            let error = DriveError(error)
            let code = switch error.kind {
            case .offline, .unreachable: "network"
            case .waitSeconds: "rate_limited"
            default:
                switch error.code {
                case "account_deleted", "account_locked", "wrong_words", "conflict": error.code
                case "invalid_phrase", "phrase_not_accepted": "wrong_words"
                case "invalid_credentials", "wrong_password": "wrong_password"
                // The proof of the e-mail address ran out: the code step gives a new one.
                case "wrong_code", "invalid_code", "ticket_expired": "invalid_code"
                // The password holds; signing in with it is the way on.
                case "partial_token_expired", "password_changed": "password_changed"
                case "password_too_short": "weak_password"
                case "password_breached": "password_breached"
                case "breach_check_blocked", "breach_check_missing", "breach_check_stale": "breach_check_failed"
                default: "failed"
                }
            }
            throw AccountKitError(code: code)
        }
    }

    private func policy() async throws -> AuthHttpResponse {
        let answer = try await c.send(signupPolicyRequest())
        let document = (try? JSONSerialization.jsonObject(with: Data(answer.bodyJson.utf8))) as? [String: Any]
        let policy = document?["policy"] as? [String: Any] ?? document
        let code = (policy?["email_code"] as? [String: Any])?["length"] as? Int
        let password = (policy?["password"] as? [String: Any])?["min_length"] as? Int
        lengths.withLock { $0 = (code ?? $0.code, password ?? $0.password) }
        return answer
    }

    // MARK: Sign in

    func signIn(email: String, password: String) async throws -> SignInStep {
        try await kit { session in
            signingUp = nil
            recovering = nil
            signingIn = nil
            switch try await send(email, password) {
            case let .signedIn(token):
                try await session.signedIn(token)
                return .done
            case let .secondFactor(flow):
                signingIn = (flow, nil)
                return .secondFactor
            }
        }
    }

    private enum Answer { case signedIn(String), secondFactor(SignInFlow) }

    private func send(_ email: String, _ password: String) async throws -> Answer {
        let flow = try SignInFlow(email: email, password: password)
        var request = try flow.start()
        while true {
            let answer = try await c.send(request)
            switch try await c.core({ _ in try flow.onResponse(response: answer) }) {
            case let .send(next): request = next
            case let .signedIn(token): return .signedIn(token)
            case .secondFactor: return .secondFactor(flow)
            }
        }
    }

    func verifySecondFactor(code: String) async throws {
        try await kit { session in
            guard let (flow, given) = signingIn else { throw DriveError(kind: .other, text: "") }
            let token: String
            if let given {
                token = given
            } else {
                let answer = try await c.send(flow.verifyRequest(code: code))
                token = try flow.onVerifyResponse(response: answer)
                guard signingIn != nil else { throw DriveError.silent }
                signingIn?.token = token
            }
            if let recovering {
                try await session.recovered(token, key: MasterKeyHandle.fromRecoveryPhrase(phrase: recovering.phrase),
                                            since: recovering.since)
                self.recovering = nil
            } else {
                try await session.signedIn(token)
            }
            signingIn = nil
        }
    }

    // MARK: Create an account

    func signUpStart(email: String) async throws {
        try await kit { session in
            // Before there is an account: afterwards there is no way back from it.
            try await session.askReplace()
            let flow = try SignupFlowHandle(policyResponse: await policy())
            let answer = try await c.send(flow.sendCode(email: email))
            try flow.onCodeSent(response: answer)
            signingUp = (flow, email, nil, nil)
        }
    }

    func resendCode() async throws {
        try await kit { session in
            guard let up = signingUp else { return try await session.post("/api/v1/auth/resend-verification") }
            let answer = try await c.send(up.flow.sendCode(email: up.email))
            try up.flow.onCodeSent(response: answer)
        }
    }

    func verifyEmail(code: String) async throws {
        try await kit { session in
            guard let up = signingUp else { return try await session.confirmEmail(code) }
            let answer = try await c.send(up.flow.verifyCode(code: code))
            try up.flow.onCodeVerified(response: answer)
        }
    }

    /// Core sends the acceptance once the account is there (`setPassword`).
    func acceptTerms() async throws {}

    func setPassword(_ password: String) async throws {
        try await kit { session in
            if try await signUpSettled(session) { return }
            guard var up = signingUp else { throw DriveError(kind: .other, text: "") }
            let flow = up.flow
            // Core makes the words before it takes a password; they are shown after the account is made.
            let words: [String]
            if let made = up.words {
                words = made
            } else {
                words = try flow.phraseWords()
                try flow.acknowledgePhraseSaved()
                up.words = words
                signingUp = up
            }
            if let breach = try flow.breachRequest(password: password) {
                let answer = try? await c.send(breach)
                _ = try flow.onBreachResponse(status: answer?.status, body: answer?.bodyJson ?? "")
            }
            _ = try await c.core { _ in try flow.setPassword(password: password, confirmation: password) }
            let start = try await c.core { _ in try flow.registerStart() }
            let started = try await c.send(start)
            let finish = try await c.core { _ in try flow.onRegisterStart(response: started) }
            signingUp?.sent = password
            session.keepSignUp(words, of: up.email)
            let made: SignupCreatedFfi
            do {
                let finished = try await c.send(finish)
                made = try await c.core { _ in try flow.onRegisterFinish(response: finished) }
            } catch {
                if try await signUpSettled(session) { return }
                throw error
            }
            signingUp = nil
            await session.signedUp(made.sessionToken, user: made.userId, email: up.email, key: made.masterKey, words: words)
            // The account exists from here: what follows may fail without undoing it.
            if let terms = try? flow.termsRequest() { _ = try? await c.send(terms) }
            try? await storeKeyEntry(flow, made.masterKey)
            flow.wipe()
        }
    }

    /// Finds out with a sign-in whether the account was made although its answer was lost. True = it was, and its words
    /// are on the screen. False = it was not. Throws while nobody can say: the next call asks again.
    private func signUpSettled(_ session: LiveSession) async throws -> Bool {
        guard let up = signingUp, let sent = up.sent, let words = up.words else { return false }
        var made = false
        do {
            if case let .signedIn(token) = try await send(up.email, sent) {
                made = try await session.signedUp(token, email: up.email, words: words)
            }
        } catch {
            guard DriveError(error).code == "invalid_credentials" else { throw error }
        }
        guard made else {
            // The words stay kept: the request can still arrive.
            signingUp?.sent = nil
            return false
        }
        signingUp = nil
        up.flow.wipe()
        return true
    }

    private func storeKeyEntry(_ flow: SignupFlowHandle, _ key: MasterKeyHandle) async throws {
        guard !FirstBuild.on else { return }
        let now = Int64(Date().timeIntervalSince1970 * 1000)
        guard let draft = try flow.keyEntryDraft(apiBase: c.apiBase.absoluteString, nowMs: now) else { return }
        let entry = KeyEntryFlowHandle()
        var step = try entry.storeDraft(master: key, draft: draft, nowMs: now)
        while !step.done, let request = step.request {
            let answer = try? await c.send(request)
            step = try entry.resume(status: answer?.status, bodyJson: answer?.bodyJson ?? "")
            if answer == nil { break }
        }
    }

    // MARK: Trouble signing in

    func recoverStart(email: String, words: [String]) async throws {
        try await kit { session in
            // From the lock screen only for the account that is on this iPhone.
            if [.locked, .needsWords].contains(session.state), let mine = session.accountEmail, mine.lowercased() != email.lowercased() {
                throw DriveError(kind: .refused, text: "Check your email address.")
            }
            let since = session.locks
            await recoverCancel()
            let phrase = words.map { $0.trimmingCharacters(in: .whitespacesAndNewlines).lowercased() }.joined(separator: " ")
            recovering = Recovery(email: email, phrase: phrase, since: since, flow: try await proved(email, phrase))
        }
    }

    private func proved(_ email: String, _ phrase: String) async throws -> PhraseRecoveryHandle {
        let flow = try PhraseRecoveryHandle(policyResponse: await policy(), email: email, phrase: phrase)
        let answer = try await c.send(flow.start())
        try flow.onStartResponse(response: answer)
        return flow
    }

    /// After an error the same call can be made again. The password did not change, except on
    /// `second_factor_required`, `password_changed` and `recovery_unsure` (no answer came: the next call finds out).
    func recoverFinish(newPassword: String) async throws {
        try await kit { session in
            if recovering?.step == .unsure, try await settled(session, newPassword, unknown: "recovery_unsure") { return }
            var again = false
            while true {
                guard let now = recovering else { throw DriveError.silent }
                if now.step != .ready {
                    again = true
                    recovering?.flow = try await provedAgain(now)
                    recovering?.step = .ready
                }
                guard let flow = recovering?.flow else { throw DriveError.silent }
                if let breach = try flow.breachRequest(password: newPassword) {
                    let answer = try await c.send(breach)
                    _ = try flow.onBreachResponse(status: answer.status, body: answer.bodyJson)
                }
                let register = try await c.core { _ in try flow.setPassword(password: newPassword, confirmation: newPassword) }
                // Core's flow goes one way from here.
                recovering?.step = .restart
                let finalize: AuthHttpRequest
                do {
                    let registered = try await c.send(register)
                    finalize = try await c.core { _ in try flow.onRegisterResponse(response: registered) }
                } catch {
                    if !again, DriveError(error).code == "recovery_expired" { continue }
                    throw error
                }
                LiveDefaults.shared.recoverySent = true
                guard let answer = try? await c.send(finalize), answer.status < 500 else {
                    recovering?.step = .unsure
                    if try await settled(session, newPassword, unknown: "recovery_unsure") { return }
                    throw AccountKitError(code: "network")
                }
                do {
                    if case let .signedIn(token, key) = try await c.core({ _ in try flow.onFinalizeResponse(response: answer) }) {
                        return try await finish(session, token, key)
                    }
                } catch let error as AccountKitError {
                    throw error
                } catch where !(200..<300).contains(answer.status) {
                    LiveDefaults.shared.recoverySent = false
                    if !again, DriveError(error).code == "recovery_expired" { continue }
                    throw error
                } catch {}
                // Changed, and no session came with it: two-step is on, or an older server.
                if try await settled(session, newPassword, unknown: "password_changed") { return }
                throw AccountKitError(code: "password_changed")
            }
        }
    }

    /// The words were right before, so a refusal now is the server's limit on recoveries.
    private func provedAgain(_ now: Recovery) async throws -> PhraseRecoveryHandle {
        do { return try await proved(now.email, now.phrase) } catch {
            if DriveError(error).code == "phrase_not_accepted" { throw AccountKitError(code: "rate_limited") }
            throw error
        }
    }

    /// Finds out with a sign-in whether the password is the new one. True = signed in, false = it did not change.
    private func settled(_ session: LiveSession, _ password: String, unknown: String) async throws -> Bool {
        guard let email = recovering?.email else { throw DriveError.silent }
        let answer: Answer
        do { answer = try await send(email, password) } catch {
            guard DriveError(error).code == "invalid_credentials" else { throw AccountKitError(code: unknown) }
            recovering?.step = .restart
            LiveDefaults.shared.recoverySent = false
            return false
        }
        switch answer {
        case let .signedIn(token): try await finish(session, token)
        case let .secondFactor(flow):
            guard recovering != nil else { throw DriveError.silent }
            recovering?.step = .code
            signingIn = (flow, nil)
            throw AccountKitError(code: "second_factor_required")
        }
        return true
    }

    /// Keeps the session and the key; `recoverOpen` opens the app.
    private func finish(_ session: LiveSession, _ token: String, _ key: MasterKeyHandle? = nil) async throws {
        guard let phrase = recovering?.phrase, let since = recovering?.since else { throw DriveError.silent }
        do {
            let key = try key ?? MasterKeyHandle.fromRecoveryPhrase(phrase: phrase)
            do { try await session.recovered(token, key: key, since: since) } catch where DriveError(error) != .silent {
                try await session.recovered(token, key: key, since: since)
            }
        } catch {
            // The password is the new one from here: no error may say that it did not change. Signing in with it is the way on.
            throw AccountKitError(code: "password_changed")
        }
        recovering = nil
    }

    func recoverOpen() async { await session?.openRecovered() }

    func recoverCancel() async {
        recovering = nil
        signingIn = nil
    }
}
