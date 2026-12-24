import DriveCore
import Foundation
import LocalAuthentication
import Observation
import UIKit

/// The session, the key and the way out. Nothing is deleted because a check failed or the server did not answer:
/// only sign-out, a deleted account and another account's sign-in remove anything.
@Observable @MainActor final class LiveSession: SessionService {
    private(set) var state: SessionState = .starting
    private(set) var passwordQuestion: String?
    private(set) var signedOutNotice: String?
    private(set) var sessionEnded = false
    private(set) var justSignedUp = false
    private(set) var replacesKey = false

    @ObservationIgnored private let c: LiveContext
    @ObservationIgnored var takeover: (any TakeoverService)?
    @ObservationIgnored var readPlan: () async throws -> Void = {}
    @ObservationIgnored private var lockFlow: LockFlowHandle?
    @ObservationIgnored private var account: AccountSummary?
    var accountEmail: String? { account?.email }
    /// The key of a sign-up whose words are not confirmed yet.
    @ObservationIgnored private var held: MasterKeyHandle?
    @ObservationIgnored private var words: [String]?
    /// A recovery's session is open but not shown yet (`openRecovered`): `locks` from when its words were entered.
    @ObservationIgnored private var recoveryWaits: Int?
    /// Core said this run that the stored key is this account's.
    @ObservationIgnored private var proven = false
    @ObservationIgnored private var leaving = false
    @ObservationIgnored private var termsVersion: String?
    @ObservationIgnored private var asked: CheckedContinuation<Bool, Never>?
    @ObservationIgnored private var replaceAsked: CheckedContinuation<Bool, Never>?
    /// The device question that just opened the software copy; the Secure Enclave takes the same answer (`moveCopy`).
    @ObservationIgnored private var approved: LAContext?
    @ObservationIgnored private var leftAt: Date?
    /// Goes up when the time to lock again has passed, also with nothing open: an unlock from before that opens nothing.
    @ObservationIgnored private(set) var locks = 0
    /// `locks` when the right master password was typed on the lock screen and only the two-step code was missing.
    @ObservationIgnored private var afterCode: Int?

    private static let keyLabel = "io.beebeeb.master-key"

    private struct Me: Codable {
        var userId: String
        var email: String
        var name: String?
    }

    init(_ c: LiveContext) {
        self.c = c
        c.session = self
        let center = NotificationCenter.default
        center.addObserver(forName: UIApplication.didEnterBackgroundNotification, object: nil, queue: .main) { [weak self] _ in
            MainActor.assumeIsolated { self?.leftAt = .now }
        }
        center.addObserver(forName: UIApplication.willEnterForegroundNotification, object: nil, queue: .main) { [weak self] _ in
            MainActor.assumeIsolated { self?.relock() }
        }
    }

    // MARK: Start

    func start() async throws {
        state = .starting
        await begin()
    }

    /// The screen that asks stays and shows its own waiting.
    func retry() async throws { await begin() }

    private func begin() async {
        let token: String?
        do { token = try AppKeychain.read(AppKeychain.token) } catch {
            state = .storageError(DriveError(kind: .other, code: "storage", text: "Your session key lives in the iPhone Keychain, and it was locked or unavailable just now. Unlock your iPhone and try again. Nothing has been deleted."))
            return
        }
        if lockFlow == nil {
            lockFlow = try? LockFlowHandle.atStart(client: c.client, sessionStored: token != nil, askPasswordAtStart: false,
                                                   vaultClosed: false, appLock: true)
        }
        dropOldSignUps()
        // A sign-out or a deletion that was cut off halfway is finished first.
        if let left = LiveDefaults.shared.purging {
            leaving = true
            defer { leaving = false }
            c.token = token
            _ = await clearAccount(logout: left.isEmpty, deleted: left.isEmpty ? nil : left)
            if !left.isEmpty { signedOutNotice = "This account was deleted." }
            state = .signedOut
            return
        }
        guard let token else {
            // The old app removed the readable copies at every signed-out start, which finished a sign-out it left
            // halfway. The keys stay, and so do files that still have to be uploaded for an account that is here.
            let waits = (before != nil || hasKey) && !LiveDefaults.shared.waitingUploads.isEmpty
            do { if try AppKeychain.read(AppKeychain.account) == nil, !waits { _ = await purgeReadable(deleted: nil) } } catch {}
            keepEnded()
            return
        }
        c.token = token
        do {
            let me: Me = try await c.json("GET", "/api/v1/auth/me")
            if await needsRoom(for: me.userId), (try? await askNow()) == nil {
                // The session goes; the key and what waits stay.
                return await ended(DriveError(kind: .signedOut, code: "account_mismatch", text: ""))
            }
            try await arrive(token, me)
        } catch {
            let error = DriveError(error)
            if error.endsSession { return await ended(error) }
            if case let .waitSeconds(seconds) = error.kind {
                state = .wait(until: Date(timeIntervalSinceNow: Double(seconds)))
                return
            }
            // Away from the server, a key already known to be this account's still opens.
            if [.offline, .unreachable, .signedOut].contains(error.kind),
               let me = storedAccount, storedOwner == me.userId, hasKey {
                account = summary(me)
                state = closed
            } else {
                state = .unreachable(error)
            }
        }
    }

    /// A session the server answered for: whose it is, and what has to happen before the app opens.
    private func arrive(_ token: String, _ me: Me) async throws {
        await replace(with: me.userId)
        try keep(token, me)
        _ = try? await takeover?.run()
        if let step = await pendingStep() {
            state = .accountStep(step)
        } else if !hasKey {
            await askWords()
        } else {
            state = closed
        }
    }

    /// The key is here and nothing is open. The words of a sign-up come first; after a restart they are behind the lock.
    private var closed: SessionState {
        wordsPending && (words != nil || lostSignUps[account?.email.lowercased() ?? ""] == nil) ? .wordsNotConfirmed : .locked
    }

    /// This account's key is not here. The words of a sign-up whose answer was lost were never shown: those come first,
    /// and without an answer about them nothing else is asked.
    private func askWords() async {
        if let token = c.token, let email = account?.email {
            for kept in lostSignUps[email.lowercased()] ?? [] {
                do { if try await signedUp(token, email: email, words: kept.words) { return } } catch {
                    let error = DriveError(error)
                    switch error.kind {
                    case .offline, .unreachable: state = .unreachable(error); return
                    case let .waitSeconds(seconds): state = .wait(until: Date(timeIntervalSinceNow: Double(seconds))); return
                    default: continue
                    }
                }
            }
        }
        state = .needsWords
    }

    private var before: String? { storedOwner ?? BeebeebKeychainCore.loadString(key: BeebeebKeychainCore.sessionUserIdKey) }

    /// Another account's sign-in takes the one before off this iPhone; `makeRoom` asked. What tells the server goes with
    /// the session of the account before, where one is left.
    private func replace(with user: String) async {
        guard let before, before != user else { return }
        leaving = true
        defer { leaving = false }
        let new = c.token
        c.token = (try? AppKeychain.read(AppKeychain.token)) ?? nil
        _ = await clearAccount()
        c.token = new
    }

    /// The same keychain items as before, so the extensions and Pass keep working.
    private func keep(_ token: String, _ me: Me) throws {
        c.token = token
        account = summary(me)
        signedOutNotice = nil
        sessionEnded = false
        try AppKeychain.write(AppKeychain.token, token)
        if LiveDefaults.shared.recoverySent { LiveDefaults.shared.recoverySent = false }
        if let json = try? JSONEncoder().encode(me) { try? AppKeychain.write(AppKeychain.account, String(decoding: json, as: UTF8.self)) }
        try? BeebeebKeychainCore.storeString(token, key: BeebeebKeychainCore.sessionTokenKey)
        try? BeebeebKeychainCore.storeString(c.apiBase.absoluteString, key: BeebeebKeychainCore.apiBaseUrlKey)
        try? BeebeebKeychainCore.storeString(me.userId, key: BeebeebKeychainCore.sessionUserIdKey)
        try? KeychainManager.storeString(token, key: "io.beebeeb.backupToken")
        try? KeychainManager.storeString(c.apiBase.absoluteString, key: "io.beebeeb.serverURL")
    }

    private var storedAccount: Me? {
        ((try? AppKeychain.read(AppKeychain.account)) ?? nil).flatMap { try? JSONDecoder().decode(Me.self, from: Data($0.utf8)) }
    }

    private func summary(_ me: Me) -> AccountSummary { AccountSummary(userID: me.userId, email: me.email, name: me.name ?? "") }

    private var storedOwner: String? {
        ((try? AppKeychain.read(AppKeychain.owner)) ?? nil) ?? BeebeebKeychainCore.loadString(key: BeebeebKeychainCore.masterKeyOwnerKey)
    }

    /// False only when the keychain answered that there is no key this iPhone can open. In doubt there is one.
    private var hasKey: Bool {
        do { if try AppKeychain.read(AppKeychain.fallback) != nil { return true } } catch { return true }
        return enclaveHasKey
    }

    /// A wrapped key and the Secure Enclave key that opens it. The first moves to another iPhone, the second never does.
    private var enclaveHasKey: Bool {
        func holds(_ service: String, _ tag: Data) -> Bool {
            BeebeebKeychainCore.fetchWrappedBlobReportingStatus(service: service, label: Self.keyLabel).status != errSecItemNotFound
                && BeebeebKeychainCore.findSEKeyReportingStatus(tag: tag).status != errSecItemNotFound
        }
        #if DEBUG && targetEnvironment(simulator)
        if BeebeebKeychainCore.fetchWrappedBlob(service: "io.beebeeb.masterkey.simulator-software", label: Self.keyLabel) != nil { return true }
        #endif
        return holds(BeebeebKeychainCore.wrappedKeyService, BeebeebKeychainCore.seKeyTag)
            // Cut off while `KeychainManager` replaced the first: it goes on from the second.
            || UserDefaults.standard.bool(forKey: "io.beebeeb.accessControlMigration.pending")
            && holds(BeebeebKeychainCore.wrappedKeyServiceExt, BeebeebKeychainCore.seKeyTagExt)
    }

    /// No passcode on this iPhone: nothing to ask and nothing to lock with. Any other reason still asks.
    private static var noPasscode: Bool {
        var problem: NSError?
        return !LAContext().canEvaluatePolicy(.deviceOwnerAuthentication, error: &problem)
            && problem?.domain == LAError.errorDomain && problem?.code == LAError.passcodeNotSet.rawValue
    }

    // MARK: Another key is here

    /// Whether another account's key or files, or another key than `key`, would leave this iPhone.
    private func needsRoom(for user: String, key: MasterKeyHandle? = nil) async -> Bool {
        if let before, before != user { return await holdsAnother() }
        guard let key, hasKey else { return false }
        return !isKept(key)
    }

    /// Whether `key` is the one kept on this iPhone.
    private func isKept(_ key: MasterKeyHandle) -> Bool {
        guard let check = (try? AppKeychain.read(AppKeychain.check)) ?? nil else { return false }
        return (try? key.computeRecoveryCheck().base64EncodedString()) == check
    }

    /// The account before has its key here, or something that was not uploaded yet.
    private func holdsAnother() async -> Bool {
        if hasKey { return true }
        guard before != nil else { return false }
        if !LiveDefaults.shared.waitingUploads.isEmpty { return true }
        return await waitingInFiles() != 0
    }

    /// Changes made in the Files app that are not uploaded; nil = iOS did not say within two seconds.
    private func waitingInFiles() async -> Int? {
        guard FilesLocation.isOn else { return 0 }
        let (answers, answer) = AsyncStream<Int?>.makeStream()
        Task { answer.yield(try? await FilesLocation.pending().count) }
        Task {
            try? await Task.sleep(for: .seconds(2))
            answer.yield(nil)
        }
        for await count in answers { return count }
        return nil
    }

    /// The question before that; `LiveAuth` asks it before a sign-up. Throws on no.
    func askReplace() async throws { if await holdsAnother() { try await askNow() } }

    private func askNow() async throws {
        replaceAsked?.resume(returning: false)
        replacesKey = true
        guard await withCheckedContinuation({ replaceAsked = $0 }) else { throw DriveError.silent }
    }

    func answerReplace(_ yes: Bool) {
        replacesKey = false
        replaceAsked?.resume(returning: yes)
        replaceAsked = nil
    }

    /// On no the new session ends, and everything stays as it was.
    private func makeRoom(for user: String, key: MasterKeyHandle? = nil, token: String, previousToken: String?) async throws {
        guard await needsRoom(for: user, key: key) else { return }
        do { try await askNow() } catch {
            let logout = AuthHttpRequest(method: "POST", path: "/api/v1/auth/logout", bodyJson: nil, needsSession: true, confirmToken: nil)
            _ = try? await c.core { try $0.sendWithToken(request: logout, token: token) }
            // Nothing was written to the keychain yet: the session that was here before goes back. At a second try of a
            // recovery the one in memory is already the new one, which just ended: then it is the stored one.
            c.token = previousToken == token ? (try? AppKeychain.read(AppKeychain.token)) ?? nil : previousToken
            throw error
        }
    }

    private var wordsPending: Bool { ((try? AppKeychain.read(AppKeychain.phrase)) ?? nil) == "pending" }

    private func setWords(pending: Bool) {
        try? AppKeychain.write(AppKeychain.phrase, pending ? "pending" : "verified")
        LiveDefaults.shared.update { $0.wordsPending = pending }
    }

    // MARK: Signed in just now

    func signedIn(_ token: String) async throws {
        let old = c.token
        c.token = token
        let me: Me
        do { me = try await owner(of: token) } catch {
            c.token = old
            throw error
        }
        // Signing in again behind an app that is still open: its key is here, so it stays open.
        guard let mine = c.vaultKey else {
            let since = afterCode
            afterCode = nil
            try await makeRoom(for: me.userId, token: token, previousToken: old)
            try await arrive(token, me)
            // The password was typed on the lock screen: on with that unlock. Away for longer than the lock allows since
            // then, the password alone no longer opens it. What fails here shows at the next try there.
            if let since, state == .locked { try? await openStored(locks, proved: since == locks) }
            return
        }
        guard me.userId == account?.userID else {
            c.token = old
            throw DriveError(kind: .refused, text: "That password belongs to a different account.")
        }
        try keep(token, me)
        try await open(mine)
    }

    /// After a recovery, which brings the key; the server already proved it. Kept and opened, but not shown: the screens
    /// first say that the password is new. `since` is `locks` from when the words were entered.
    func recovered(_ token: String, key: MasterKeyHandle, since: Int) async throws {
        // Core lets go of the session before first: what the server still says about that one is not about this one.
        try? lockFlow?.signedOut()
        let old = c.token
        c.token = token
        // The recovery ended every session of this account, also the one kept here: the next start and the extensions go on with this one.
        if isKept(key) { c.keepSession(token) }
        let me: Me
        do { me = try await owner(of: token) } catch {
            // The words of another account: its recovery did not touch the session kept here, so that one goes back.
            if let check = (try? AppKeychain.read(AppKeychain.check)) ?? nil,
               (try? key.computeRecoveryCheck().base64EncodedString()) != check { c.token = old }
            throw error
        }
        try await makeRoom(for: me.userId, key: key, token: token, previousToken: old)
        await replace(with: me.userId)
        try keep(token, me)
        try save(key, owner: me.userId)
        setWords(pending: false)
        forgetSignUps(of: me.email)
        proven = true
        _ = try? await takeover?.run()
        try prepare(key)
        recoveryWaits = since
    }

    func openRecovered() async {
        guard let since = recoveryWaits else { return }
        recoveryWaits = nil
        // Away for longer than the lock allows since the words: the key is stored, and the lock asks for it.
        guard since == locks, !lockDue else { return closeUnseen() }
        await show()
    }

    /// Whose a new token is. Asked with that token: core may hold an ended session, or none.
    private func owner(of token: String) async throws -> Me {
        let request = AuthHttpRequest(method: "GET", path: "/api/v1/auth/me", bodyJson: nil, needsSession: true, confirmToken: nil)
        let answer = try await c.core { try $0.sendWithToken(request: request, token: token) }
        guard answer.status == 200 else { throw DriveError(answer) }
        let decoder = JSONDecoder()
        decoder.keyDecodingStrategy = .convertFromSnakeCase
        do { return try decoder.decode(Me.self, from: Data(answer.bodyJson.utf8)) }
        catch { throw DriveError(kind: .other, text: "The server's answer could not be read.") }
    }

    /// The account was made on this iPhone; its words are still to be written down. They come on the screen first:
    /// whatever fails after that, the account exists.
    func signedUp(_ token: String, user: String, email: String, key: MasterKeyHandle, words: [String]) async {
        await replace(with: user)
        let me = Me(userId: user, email: email)
        // Until they are confirmed: iOS can end the app while they are being written down.
        keepSignUp(words, of: email)
        c.token = token
        account = summary(me)
        held = key
        self.words = words
        justSignedUp = true
        proven = true
        setWords(pending: true)
        state = .wordsNotConfirmed
        try? keep(token, me)
        try? save(key, owner: user)
        _ = try? await takeover?.run()
    }

    /// A sign-up whose last answer was lost. False = the account was there before: a sign-up always gives the server what
    /// proves its key, so only that proof counts here.
    func signedUp(_ token: String, email: String, words: [String]) async throws -> Bool {
        let key: MasterKeyHandle
        do { key = try MasterKeyHandle.fromRecoveryPhrase(phrase: words.joined(separator: " ")) } catch { throw DriveError(error) }
        let me = try await owner(of: token), old = c.token
        c.token = token
        do {
            guard try await prove(key, user: me.userId, typed: true, kept: true) else {
                c.token = old
                return false
            }
        } catch {
            c.token = old
            throw error
        }
        await signedUp(token, user: me.userId, email: me.email, key: key, words: words)
        return true
    }

    private struct KeptWords: Codable {
        var words: [String]
        var date: Date
    }

    /// The words of a sign-up, from just before the server makes the account until they are confirmed: without them an
    /// answer that never comes would leave an account nobody can open. A second try with the same address has its own
    /// words, so all are kept until one opens the account.
    func keepSignUp(_ words: [String], of email: String) {
        store(signUps: (lostSignUps[email.lowercased()] ?? []).filter { $0.words != words } + [KeptWords(words: words, date: .now)], of: email)
    }

    private func forgetSignUps(of email: String) { store(signUps: [], of: email) }

    /// Words of an address that never signed in here go after a month.
    private func dropOldSignUps() {
        let mine = storedAccount?.email.lowercased()
        for (email, kept) in lostSignUps where email != mine {
            let recent = kept.filter { $0.date > .now.addingTimeInterval(-30 * 86_400) }
            if recent.count < kept.count { store(signUps: recent, of: email) }
        }
    }

    private func store(signUps: [KeptWords], of email: String) {
        var all = lostSignUps
        all[email.lowercased()] = signUps.isEmpty ? nil : signUps
        guard !all.isEmpty else {
            AppKeychain.delete(AppKeychain.signUp)
            return
        }
        guard let json = try? JSONEncoder().encode(all) else { return }
        try? AppKeychain.write(AppKeychain.signUp, String(decoding: json, as: UTF8.self), thisDeviceOnly: true)
    }

    private var lostSignUps: [String: [KeptWords]] {
        guard let json = (try? AppKeychain.read(AppKeychain.signUp)) ?? nil else { return [:] }
        return (try? JSONDecoder().decode([String: [KeptWords]].self, from: Data(json.utf8))) ?? [:]
    }

    /// The kept words that make `key`.
    private func keptWords(of key: MasterKeyHandle) -> [String]? {
        guard let email = account?.email, let check = try? key.computeRecoveryCheck() else { return nil }
        return lostSignUps[email.lowercased()]?.first {
            (try? MasterKeyHandle.fromRecoveryPhrase(phrase: $0.words.joined(separator: " ")).computeRecoveryCheck()) == check
        }?.words
    }

    func newWords() async throws -> [String] {
        guard let words else { throw DriveError(kind: .notFound, text: "The words are no longer on this iPhone.") }
        return words
    }

    func confirmWords(_ answers: [Int: String]) async throws {
        let answers = answers.mapValues { $0.trimmingCharacters(in: .whitespacesAndNewlines).lowercased() }
        var right = false
        if let words {
            right = !answers.isEmpty && answers.allSatisfy { words.indices.contains($0.key) && words[$0.key] == $0.value }
        } else if answers.count == 12 {
            var stored = (try? AppKeychain.read(AppKeychain.check)) ?? nil
            if stored == nil { stored = try await storedKey("Check your words")?.computeRecoveryCheck().base64EncodedString() }
            let phrase = (0..<12).map { answers[$0] ?? "" }.joined(separator: " ")
            right = (try? MasterKeyHandle.fromRecoveryPhrase(phrase: phrase).computeRecoveryCheck().base64EncodedString()) == stored && stored != nil
        }
        guard right else { throw DriveError(kind: .refused, code: "wrong_words", text: "That doesn't match your words. Check them and try again.") }
        // It could not be stored at the sign-up: once more.
        if let held, let account, !hasKey { try? save(held, owner: account.userID) }
        setWords(pending: false)
        words = nil
        if let account { forgetSignUps(of: account.email) }
        guard let held else {
            state = .locked
            return
        }
        self.held = nil
        try await open(held)
    }

    // MARK: Unlock and lock

    /// A sign-out that is under way or came in between: nothing is stored or opened after it.
    private func stillHere(_ user: String?) throws {
        guard LiveDefaults.shared.purging == nil, account?.userID == user else { throw DriveError.silent }
    }

    func unlock(_ reason: String) async throws {
        let since = locks, user = account?.userID
        try stillHere(user)
        afterCode = nil
        let key = try await storedKey(reason)
        try stillHere(user)
        guard let key else { return await askWords() }
        try await take(key, since)
    }

    func unlock(password: String) async throws {
        let since = locks, user = account?.userID
        try stillHere(user)
        afterCode = nil
        if c.token != nil || !sessionEnded {
            do { _ = try await confirm(password) } catch let error as DriveError where error == .sessionOver && sessionEnded {}
        }
        // Over before, or found out just now.
        if c.token == nil, sessionEnded {
            do { try await signInAgain(password: password) } catch let error as DriveError where error.code == "second_factor_required" {
                afterCode = since
                throw error
            }
        }
        try stillHere(user)
        try await openStored(since, proved: true)
    }

    /// Opens with the stored key after the right master password. `proved`: it was typed just now.
    private func openStored(_ since: Int, proved: Bool) async throws {
        let user = account?.userID
        let key: MasterKeyHandle?
        do { key = try await storedKey("Unlock Beebeeb Drive", proved: proved) } catch let error as DriveError where error != .silent {
            // The key is here and did not open: it stays, and so does the lock.
            throw locked("\(error.text) Your password is right. If this keeps happening, tap Forgot password? and use your 12 words.")
        }
        try stillHere(user)
        guard let key else { return await askWords() }
        try await take(key, since)
    }

    func unlock(words: [String]) async throws {
        let phrase = words.map { $0.trimmingCharacters(in: .whitespacesAndNewlines).lowercased() }.joined(separator: " ")
        let key: MasterKeyHandle
        do { key = try MasterKeyHandle.fromRecoveryPhrase(phrase: phrase) } catch { throw DriveError(error) }
        guard let account else { throw DriveError(kind: .signedOut, text: "Sign in first.") }
        let user = account.userID, since = locks
        try stillHere(user)
        guard try await prove(key, user: user, typed: true) else {
            throw DriveError(kind: .refused, code: "wrong_words", text: "This master key belongs to a different account. Enter the 12 words for the account you signed in with.")
        }
        if await needsRoom(for: user, key: key) { try await askNow() }
        try stillHere(user)
        try save(key, owner: user)
        setWords(pending: false)
        forgetSignUps(of: account.email)
        proven = true
        guard since == locks, !lockDue else {
            state = .locked
            return
        }
        try await open(key)
    }

    /// The stored key, after one Face ID or passcode question. nil = there is none here. `proved`: the master password was
    /// right just now, which opens the software copy without that question, as in the old app. The Secure Enclave asks
    /// by itself, always.
    private func storedKey(_ reason: String, proved: Bool = false) async throws -> MasterKeyHandle? {
        guard hasKey else { return nil }
        let label = Self.keyLabel
        approved = nil
        do {
            if let key = try softwareCopy() {
                if !proved, !Self.noPasscode {
                    let context = LAContext()
                    try await context.evaluatePolicy(.deviceOwnerAuthentication, localizedReason: reason)
                    approved = context
                }
                return key
            }
            guard var data = try await Task.detached(operation: { try KeychainManager.load(label: label) }).value else {
                throw KeychainError.readError(errSecItemNotFound)
            }
            defer { data.resetBytes(in: data.startIndex..<data.endIndex) }
            return try MasterKeyHandle.fromKeychainBytes(bytes: data)
        } catch KeychainError.vaultAuth(let why) {
            if why != .userCanceled, Self.noPasscode {
                throw locked("Your key is locked with an iPhone passcode, and this iPhone has none now. Set a passcode in iOS Settings and try again.")
            }
            switch why {
            case .userCanceled: throw DriveError.silent
            case .notWarm: throw locked("Secure Enclave is not ready. Tap Unlock to try again.")
            case .notAvailable: throw locked("Face ID is off for Beebeeb Drive or unavailable. Turn it on in iOS Settings.")
            case .biometryLockout: throw locked("Face ID is locked. Lock your iPhone, open it with your passcode and try again.")
            default: throw locked("Face ID didn't work. Try again.")
            }
        } catch let error as LAError {
            if [.userCancel, .systemCancel, .appCancel].contains(error.code) { throw DriveError.silent }
            throw locked("Face ID didn't work. Try again.")
        } catch {
            throw locked("Couldn't read this device's secure storage. Nothing has been deleted.")
        }
    }

    /// The copy outside the Secure Enclave, made when that did not take the key. It goes first; one that is not the key
    /// stored last is passed over while the enclave has another.
    private func softwareCopy() throws -> MasterKeyHandle? {
        guard let text = try AppKeychain.read(AppKeychain.fallback), var data = Data(base64Encoded: text) else { return nil }
        defer { data.resetBytes(in: data.startIndex..<data.endIndex) }
        let key = try MasterKeyHandle.fromKeychainBytes(bytes: data)
        guard let check = try AppKeychain.read(AppKeychain.check), enclaveHasKey else { return key }
        return try key.computeRecoveryCheck().base64EncodedString() == check ? key : nil
    }

    private func locked(_ text: String) -> DriveError { DriveError(kind: .locked, text: text) }

    /// `since` is `locks` from before the person was asked anything.
    private func take(_ key: MasterKeyHandle, _ since: Int) async throws {
        // Locked away from the words of a sign-up: unlocking goes back to them, not past them.
        if wordsPending {
            guard since == locks, !lockDue else { return }
            words = words ?? keptWords(of: key)
            state = .wordsNotConfirmed
            return
        }
        guard let user = account?.userID else { throw DriveError(kind: .signedOut, text: "Sign in first.") }
        if !proven {
            // Not this account's: the key stays where it is and the 12 words are asked.
            let mine = try await prove(key, user: user, typed: false)
            try stillHere(user)
            guard mine else { return await askWords() }
            proven = true
        }
        await moveCopy(key, owner: user)
        try stillHere(user)
        // Away for longer than the lock allows since the question: it is asked again.
        guard since == locks, !lockDue else { return }
        try await open(key)
    }

    /// Out of the software copy, once this iPhone has a passcode. Storing in the Secure Enclave says nothing about reading
    /// back, so the copy stays until the enclave has given the same key on the answer the person just gave.
    private func moveCopy(_ key: MasterKeyHandle, owner: String) async {
        guard !Self.noPasscode, ((try? AppKeychain.read(AppKeychain.fallback)) ?? nil) != nil else { return }
        guard let approved else {
            // Opened with the password: nothing to try the enclave with until the next Face ID.
            if !enclaveHasKey { try? save(key, owner: owner) }
            return
        }
        self.approved = nil
        guard var bytes = try? key.exportForKeychain() else { return }
        defer { bytes.resetBytes(in: bytes.startIndex..<bytes.endIndex) }
        var given = await Self.enclaveKey(approved)
        if given == nil, (try? stillHere(owner)) != nil, (try? save(key, owner: owner)) != nil { given = await Self.enclaveKey(approved) }
        // Another key in there: both stay.
        if given == bytes { AppKeychain.delete(AppKeychain.fallback) }
        if let count = given?.count { given?.resetBytes(in: 0..<count) }
    }

    /// What the Secure Enclave gives on an answer that is already there; it never asks. nil = nothing.
    private static func enclaveKey(_ approved: LAContext) async -> Data? {
        let label = keyLabel
        approved.interactionNotAllowed = true
        return await Task.detached { () -> Data? in
            #if DEBUG && targetEnvironment(simulator)
            return try? KeychainManager.load(label: label)
            #else
            if let key = BeebeebKeychainCore.loadMasterKey(label: label, mode: .primaryOnly, authContext: approved) { return key }
            // Just after a start it can need a moment.
            try? await Task.sleep(for: .milliseconds(700))
            return BeebeebKeychainCore.loadMasterKey(label: label, mode: .primaryOnly, authContext: approved)
            #endif
        }.value
    }

    /// Core's answer to whose key this is, asked before it is used. False = not this account's, or nothing says so.
    /// Throws when it takes a connection to tell. `kept`: words of a sign-up here, which the server can always tell.
    private func prove(_ key: MasterKeyHandle, user: String, typed: Bool, kept: Bool = false) async throws -> Bool {
        do { return try await ask(key, user: user, typed: typed, kept: kept) } catch { throw DriveError(error) }
    }

    private func ask(_ key: MasterKeyHandle, user: String, typed: Bool, kept: Bool) async throws -> Bool {
        var check = typed ? .bound : keyOwnerCheck(storedOwner: storedOwner, sessionUser: user)
        if check == .otherAccount { return false }
        // Asking for the public key changes what is asked, not what was known: a bound key stays bound without an answer.
        let bound = check == .bound
        let away = DriveError(kind: .unreachable, text: "Couldn't confirm this vault key belongs to your account. Check your connection and try again.")
        while true {
            let request = try keyOwnerRequest(check: check, key: key, sessionUser: user)
            guard let answer = try? await c.send(request) else {
                if bound && !typed { return true }
                throw away
            }
            switch try keyOwnerVerdict(check: check, key: key, response: answer) {
            case let .match(backfill):
                if let backfill { _ = try? await c.send(backfill) }
                return true
            case .mismatch: return false
            case .unverifiable: return !kept && (typed || bound)
            case .unreachable:
                if bound && !typed { return true }
                throw away
            case .askPublicKey: check = .unbound
            }
        }
    }

    private func save(_ key: MasterKeyHandle, owner: String) throws {
        do { try write(key, owner: owner) } catch { throw DriveError(error) }
    }

    private func write(_ key: MasterKeyHandle, owner: String) throws {
        var data = try key.exportForKeychain()
        defer { data.resetBytes(in: data.startIndex..<data.endIndex) }
        // First: it tells which of two stored keys is this one.
        try AppKeychain.write(AppKeychain.check, key.computeRecoveryCheck().base64EncodedString())
        // An enclave key from before can take this key and never give it back, so it makes room for a new one, with a copy
        // there meanwhile. Without a passcode the new one may not either: the copy stays. One that was here before, or of
        // a sign-up whose words are not confirmed, stays until the enclave has shown that it opens (`moveCopy`).
        let keepsCopy = try AppKeychain.read(AppKeychain.fallback) != nil || Self.noPasscode || wordsPending
        try AppKeychain.write(AppKeychain.fallback, data.base64EncodedString())
        KeychainManager.delete()
        if (try? KeychainManager.store(masterKeyBytes: data, label: Self.keyLabel)) != nil, !keepsCopy {
            AppKeychain.delete(AppKeychain.fallback)
        }
        keepOwner(owner)
    }

    private func keepOwner(_ owner: String) {
        try? AppKeychain.write(AppKeychain.owner, owner)
        try? BeebeebKeychainCore.storeString(owner, key: BeebeebKeychainCore.masterKeyOwnerKey)
    }

    private func open(_ key: MasterKeyHandle) async throws {
        if coreClosed { await ended(c.coreOver) }
        try prepare(key)
        await show()
        storeRecovered()
    }

    /// A recovery that broke off halfway has its session in memory only. Known to be this account's, the next start goes on with it.
    private func storeRecovered() {
        guard let token = c.token, let user = account?.userID,
              ((try? AppKeychain.read(AppKeychain.token)) ?? nil) != token else { return }
        Task {
            guard let me = try? await owner(of: token), me.userId == user, c.token == token, account?.userID == user else { return }
            sessionEnded = false
            c.keepSession(token)
        }
    }

    /// Core, the list and the key are ready; the screens do not know yet.
    private func prepare(_ key: MasterKeyHandle) throws {
        // Without a session only the file list and what is on this iPhone open.
        guard let account, c.token != nil || sessionEnded else { throw DriveError(kind: .signedOut, text: "Sign in first.") }
        do {
            if let token = c.token {
                _ = try c.client.adoptSession(accountId: account.userID, token: token, masterKey: key)
            }
            if lockFlow?.state() == .screenLocked { try lockFlow?.platformVerified() }
            try FileManager.default.createDirectory(at: LiveContext.storeFolder, withIntermediateDirectories: true)
            _ = PlaintextStorageProtection.protect(LiveContext.storeFolder)
            c.userID = account.userID
            c.store = try StoreHandle.open(path: c.storePath)
            c.vaultKey = key
        } catch {
            c.userID = nil
            throw DriveError(error)
        }
        keepOwner(account.userID)
    }

    private func show() async {
        guard let account, let key = c.vaultKey else { return }
        let asked = c.closes
        await c.closeDone()
        guard asked == c.closes else { return }
        guard c.token != nil else {
            state = .open(account)
            return
        }
        // Making the engine and opening its list can block for seconds, so the first use of both is never on the main thread.
        await Task.detached { _ = NativeBackupEngine.shared.expireKeptPendingMarks(trigger: "sign_in") }.value
        // Locked, ended or another unlock meanwhile: that one decides what is open.
        guard c.vaultKey === key, c.userID == account.userID, c.token != nil else { return }
        BeebeebCryptoBridge.setCachedMasterKey(key, ownerId: account.userID)
        let engine = NativeBackupEngine.shared
        engine.clearAccountMismatchStopReasonOnNewAuthentication()
        engine.clearOwnerUnconfirmedStopReasonOnNewAuthentication()
        engine.noteSignedInAccount(account.userID)
        await planFirst()
        // Ended or another account's meanwhile: what did that has set the screen.
        guard asked == c.closes, c.vaultKey != nil, c.userID == account.userID else { return }
        state = .open(account)
        await c.runOpened()
    }

    /// The plan decides which screen comes first, so it gets a moment. Slower than that, it follows.
    private func planFirst() async {
        let (answered, end) = AsyncStream<Void>.makeStream()
        Task {
            try? await readPlan()
            end.finish()
        }
        Task {
            try? await Task.sleep(for: .seconds(3))
            end.finish()
        }
        for await _ in answered {}
    }

    func lock() {
        guard case .open = state else { return }
        try? lockFlow?.lock(level: .screen)
        state = .locked
        guard c.userID != nil else { return }
        forgetOpen()
        c.runClosed()
    }

    private func forgetOpen() {
        recoveryWaits = nil
        c.userID = nil
        c.vaultKey = nil
        c.store = nil
        c.confirmed = nil
    }

    /// Core closes its vault when the server refuses the session, also for a request nothing here saw (an upload's).
    var coreClosed: Bool { c.token != nil && lockFlow?.state() == .vaultClosed }

    /// Away for longer than the lock allows.
    private var lockDue: Bool {
        guard let leftAt, LiveDefaults.shared.lockOn ?? true else { return false }
        return Date.now.timeIntervalSince(leftAt) >= Double(LiveDefaults.shared.lockDelay ?? 300) && !Self.noPasscode
    }

    private func relock() {
        c.storeSession()
        if coreClosed { Task { await ended(c.coreOver) } }
        let due = lockDue
        leftAt = nil
        guard due else { return }
        locks += 1
        switch state {
        case .open: lock()
        // The 12 words are covered too, unless no key is stored to come back to them with.
        case .wordsNotConfirmed: if hasKey { state = .locked }
        default:
            // An unlock still on its way, or a recovery on its last screen, has the key open.
            if c.vaultKey != nil { closeUnseen() }
        }
    }

    /// The key is open and the app does not show it yet: locked again.
    private func closeUnseen() {
        try? lockFlow?.lock(level: .screen)
        forgetOpen()
        state = .locked
        c.runClosed()
    }

    // MARK: The way out

    func signOut() async throws -> [String] {
        leaving = true
        defer { leaving = false }
        let stayed = await clearAccount(logout: true)
        state = .signedOut
        return stayed
    }

    /// The server ended the session: the key stays. A deleted account takes everything with it, and so does the owner
    /// ending this session from another device. A recovery sent from here ends it in the same words: then the key stays.
    func ended(_ error: DriveError) async {
        guard !leaving, c.token != nil else { return }
        leaving = true
        defer { leaving = false }
        if error.code == "account_deleted" {
            signedOutNotice = "This account was deleted."
            _ = await clearAccount(deleted: account?.userID ?? storedOwner)
        } else if error.code == DriveError.deviceRevoked.code, !LiveDefaults.shared.recoverySent {
            signedOutNotice = "This device was signed out from another device. Sign in again to continue."
            _ = await clearAccount()
        } else {
            c.token = nil
            // The refusal closed core's vault. Signed out there, the list and offline copies on this iPhone still open.
            try? lockFlow?.signedOut()
            AppKeychain.delete(AppKeychain.token)
            BeebeebKeychainCore.deleteString(key: BeebeebKeychainCore.sessionTokenKey)
            KeychainManager.deleteString(key: "io.beebeeb.backupToken")
            // Uploads, backup and sync stop here. An open app keeps the key and the list.
            await c.runClosed().value
            // A session and a key of two accounts: nothing stays open.
            guard error.code == "account_mismatch" else {
                if case .open = state {
                    sessionEnded = true
                } else {
                    forgetOpen()
                    keepEnded()
                }
                return await closeFiles()
            }
            // Without the account the next start offers nothing to unlock either.
            AppKeychain.delete(AppKeychain.account)
            forgetOpen()
            account = nil
            try? FileManager.default.removeItem(at: FileCore.cache)
            state = .signedOut
            return await closeFiles()
        }
        state = .signedOut
    }

    /// Files shows names and downloaded files outside the lock, so it goes with the session and comes back at the next
    /// unlock with one. Not while iOS holds a change that was not uploaded, or cannot say: removing would drop it.
    private func closeFiles() async {
        guard await waitingInFiles() == 0, c.token == nil else { return }
        try? await FilesLocation.unmount()
    }

    /// No session, but this account and its key are still on this iPhone: it unlocks, and only the password is needed
    /// to go on. Signed out by the person leaves neither.
    private func keepEnded() {
        guard let me = storedAccount, storedOwner == me.userId, hasKey, !wordsPending else {
            try? lockFlow?.signedOut()
            state = .signedOut
            return
        }
        account = summary(me)
        sessionEnded = true
        state = .locked
    }

    /// Core's sign-in with the password alone. An account with two-step goes through the sign-in screens, which
    /// also end here (`signedIn`).
    func signInAgain(password: String) async throws {
        guard let account else { throw DriveError(kind: .signedOut, text: "Sign in first.") }
        do {
            let flow = try SignInFlow(email: account.email, password: password)
            var request = try flow.start()
            while true {
                let answer = try await c.send(request)
                switch try await c.core({ _ in try flow.onResponse(response: answer) }) {
                case let .send(next): request = next
                case .secondFactor:
                    throw DriveError(kind: .refused, code: "second_factor_required", text: "Sign in with your two-step code.")
                case let .signedIn(token):
                    let me = try await owner(of: token)
                    guard me.userId == account.userID else {
                        throw DriveError(kind: .refused, text: "That password belongs to a different account.")
                    }
                    try stillHere(account.userID)
                    try keep(token, me)
                    // Read only now: the app can have locked while the server answered.
                    if let key = c.vaultKey { try await open(key) } else { state = .locked }
                    return
                }
            }
        } catch {
            let error = DriveError(error)
            if error.code == "account_deleted" {
                leaving = true
                defer { leaving = false }
                signedOutNotice = "This account was deleted."
                _ = await clearAccount(deleted: account.userID)
                state = .signedOut
                return
            }
            if error.code == "invalid_credentials" { throw DriveError(kind: .refused, code: "wrong_password", text: "Incorrect password.") }
            throw error
        }
    }

    /// Everything of the account off this iPhone. Returns what stayed behind.
    private func clearAccount(logout: Bool = false, deleted: String? = nil) async -> [String] {
        // Written down until the end, so that a start after a kill goes through it again.
        LiveDefaults.shared.purging = deleted ?? ""
        // While the session and the key are still there for those that need them.
        var stayed = await c.runSignOut()
        if logout, c.token != nil {
            let answer = try? await c.send(AuthHttpRequest(method: "POST", path: "/api/v1/auth/logout", bodyJson: nil, needsSession: true, confirmToken: nil))
            // 401: it was over already.
            if answer.map({ (200..<300).contains($0.status) || $0.status == 401 }) != true {
                stayed.append("the session on our server (end it under Devices when you sign in again)")
            }
        }
        c.token = nil
        forgetOpen()
        await c.runClosed().value
        try? lockFlow?.signedOut()

        // Also when a start finishes this and `account` was never read.
        for email in Set([account?.email, storedAccount?.email].compactMap { $0 }) { forgetSignUps(of: email) }
        KeychainManager.delete()
        BeebeebCryptoBridge.clearCachedMasterKey()
        let engine = NativeBackupEngine.shared
        engine.dropCachedMasterKeyHandle()
        engine.currentAccountId = nil
        engine.backupClientSessionId = nil
        if !AppKeychain.clear() { stayed.append("sign-in details") }
        for key in [BeebeebKeychainCore.sessionTokenKey, BeebeebKeychainCore.apiBaseUrlKey,
                    BeebeebKeychainCore.masterKeyOwnerKey, BeebeebKeychainCore.sessionUserIdKey] {
            BeebeebKeychainCore.deleteString(key: key)
        }
        KeychainManager.deleteString(key: "io.beebeeb.backupToken")
        KeychainManager.deleteString(key: "io.beebeeb.serverURL")

        if await purgeReadable(deleted: deleted) > 0 { stayed.append("temporary files") }
        if FileManager.default.fileExists(atPath: LiveContext.storeFolder.path),
           (try? FileManager.default.removeItem(at: LiveContext.storeFolder)) == nil {
            stayed.append("file list")
        }
        LiveDefaults.shared.clearAccount()
        LiveDefaults.shared.purging = nil

        account = nil
        sessionEnded = false
        held = nil
        words = nil
        proven = false
        justSignedUp = false
        termsVersion = nil
        return stayed
    }

    /// Today's purge of everything readable on disk, away from the main thread. How many things stayed.
    private func purgeReadable(deleted: String?) async -> Int {
        await Task.detached { () -> Int in
            let pending = PlaintextStorageProtection.markPurgePending()
            URLCache.shared.removeAllCachedResponses()
            PhotoPreviewSettingStore.clear()
            let manifest = NativeBackupEngine.shared.prepareForStoragePurge(
                mode: deleted == nil ? .signOut : .accountDeleted, deletedAccountIds: deleted.map { [$0] } ?? [])
            ThumbnailWorkerPool.shared.cancelAll()
            let queue = ThumbnailQueueDB.prepareForStoragePurge()
            let purge = PlaintextStorageProtection.purgeAll(
                pendingNonce: pending, preserving: manifest.kept.union(ThumbnailQueueDB.storagePurgePaths()),
                resetScope: FileProviderCacheDB.shared)
            return queue + purge.failed + (pending == nil ? 1 : 0)
        }.value
    }

    // MARK: Password

    func stepUp(_ reason: String) async throws -> Bool {
        asked?.resume(returning: false)
        return await withCheckedContinuation { waiting in
            asked = waiting
            passwordQuestion = reason
        }
    }

    func answerPassword(_ password: String?) async throws {
        if let password { c.confirmed = try await confirm(password) }
        passwordQuestion = nil
        asked?.resume(returning: password != nil)
        asked = nil
    }

    /// Core's password step-up. Returns the token that confirms one call.
    private func confirm(_ password: String) async throws -> String? {
        do {
            let flow = try StepUpFlow(password: password, purpose: nil, cliCode: nil)
            var request = try flow.start()
            while true {
                let answer = try await c.send(request)
                switch try await c.core({ _ in try flow.onResponse(response: answer) }) {
                case let .send(next): request = next
                case .confirmed:
                    // The session lives, so no recovery ended it.
                    if LiveDefaults.shared.recoverySent, let token = c.token, ((try? AppKeychain.read(AppKeychain.token)) ?? nil) == token { LiveDefaults.shared.recoverySent = false }
                    return try? flow.attachConfirmToken(path: "/api/v1/files/trash", bodyJson: "{}").confirmToken
                }
            }
        } catch {
            let error = DriveError(error)
            guard error.code == "invalid_credentials" else { throw error }
            // A session that is over is refused in the same words.
            if await sessionIsOver() { throw DriveError.sessionOver }
            throw DriveError(kind: .refused, code: "wrong_password", text: "Incorrect password.")
        }
    }

    /// Asks the server; true once everything here knows it too (`ended`).
    private func sessionIsOver() async -> Bool {
        guard let token = c.token else { return sessionEnded }
        do {
            _ = try await owner(of: token)
            return false
        } catch {
            let error = DriveError(error)
            guard error.endsSession else { return false }
            if c.token == token { await ended(error) }
            while leaving { try? await Task.sleep(for: .milliseconds(50)) }
            return true
        }
    }

    // MARK: Pass

    /// Pass keeps its session in its own keychain group, so there is none to take over.
    func continueAs() async throws -> AccountSummary? { nil }

    func acceptContinueAs() async throws {
        throw DriveError(kind: .notFound, text: "Sign in with your email and password.")
    }

    // MARK: Account steps

    private func pendingStep() async -> AccountStep? {
        guard let answer = try? await c.send(AuthHttpRequest(method: "GET", path: "/api/v1/onboarding", bodyJson: nil, needsSession: true, confirmToken: nil)),
              answer.status == 200, let step = accountStep(documentJson: answer.bodyJson) else { return nil }
        switch step {
        case .confirmEmail: return .confirmEmail
        case let .acceptTerms(version):
            termsVersion = version
            return .acceptTerms
        case .updateNeeded: return .updateNeeded
        case .unknown: return .unknown
        }
    }

    func finishStep(_ step: AccountStep) async throws {
        if step == .acceptTerms, let termsVersion { try await post("/api/v1/account/terms-acceptance", ["version": termsVersion]) }
        await begin()
    }

    func confirmEmail(_ code: String) async throws {
        try await post("/api/v1/auth/verify-email", ["code": code])
        await begin()
    }

    func post(_ path: String, _ body: [String: String]? = nil) async throws {
        let json = body.flatMap { try? JSONEncoder().encode($0) }.map { String(decoding: $0, as: UTF8.self) }
        let answer = try await c.send(AuthHttpRequest(method: "POST", path: path, bodyJson: json, needsSession: true, confirmToken: nil))
        guard (200..<300).contains(answer.status) else { throw DriveError(answer) }
    }

    // MARK: The rest

    func refreshPlan() async throws { try await readPlan() }

    func canSignUp() async throws -> Bool {
        let answer = try await c.send(signupPolicyRequest())
        guard answer.status == 200,
              let document = (try? JSONSerialization.jsonObject(with: Data(answer.bodyJson.utf8))) as? [String: Any] else {
            throw DriveError(answer)
        }
        let signup = document["signup"] as? [String: Any]
        let client = document["client"] as? [String: Any]
        // This app has no place for an invitation key.
        let pilot = (document["policy"] as? [String: Any])?["pilot_key"] as? [String: Any]
        return pilot?["required"] as? Bool != true && signup?["allowed"] as? Bool != false && (signup?["mode"] as? String ?? "native") == "native"
            && client?["status"] as? String != "update_required"
    }

    func diagnostics() async throws -> String {
        let info = Bundle.main.infoDictionary
        let server = try? await c.send(AuthHttpRequest(method: "GET", path: "/api/v1/region", bodyJson: nil, needsSession: false, confirmToken: nil))
        return """
            Beebeeb Drive \(info?["CFBundleShortVersionString"] as? String ?? "?") (\(info?["CFBundleVersion"] as? String ?? "?"))
            iOS \(UIDevice.current.systemVersion)
            Server \(c.apiBase.host() ?? "?"): \(server.map { "answered \($0.status)" } ?? "no answer")
            Signed in: \(c.token == nil ? "no" : "yes")
            """
    }
}
