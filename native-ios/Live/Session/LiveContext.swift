import DriveCore
import Foundation

/// What every live service shares. `userID`, `store` and `vaultKey` are nil unless the app is open.
@MainActor final class LiveContext {
    let apiBase: URL
    let client: NativeClientHandle
    var userID: String?
    var store: StoreHandle?
    var vaultKey: MasterKeyHandle?
    /// The session token, so a request can go out before the key is open.
    var token: String? {
        // What core reported about the session before this one is not about the new one.
        didSet { if token != oldValue { _ = Self.reported(events) } }
    }
    /// Set while the password changes: the server ends the old session before the new token is here.
    var changingPassword = false
    /// The token of the last password confirmation; it pays for one call (`takeConfirmation`).
    var confirmed: String?
    weak var session: LiveSession?
    weak var transfers: LiveTransfers?
    /// What core's engine reports; read after every core call.
    private let events: EventStreamHandle

    private var opened: [@MainActor () async -> Void] = []
    private var closed: [@MainActor () async -> Void] = []
    private var changed: [@MainActor () async -> Void] = []
    /// Goes up at every close: an opening that began before it does not go on.
    private(set) var closes = 0
    private var closing: Task<Void, Never>?
    private var changeWaiting = false
    private var changePending = false
    private var clearers: [(name: String, needsServer: Bool, clear: @MainActor () async throws -> Void)] = []

    init() {
        let info = Bundle.main.infoDictionary
        apiBase = URL(string: info?["BBApiBase"] as? String ?? "") ?? URL(string: "https://api.beebeeb.io")!
        client = try! NativeClientHandle(configuration: NativeClientConfiguration(
            apiBase: apiBase.absoluteString, clientName: "mobile-ios",
            clientVersion: info?["CFBundleShortVersionString"] as? String ?? "0.0.0", appId: "io.beebeeb.app",
            keychainService: "io.beebeeb.app.core", keychainAccessGroup: "R8352WDJJR.io.beebeeb.shared",
            runtimeProfile: .application), secretAccess: nil)
        events = client.events()
    }

    /// Core's store of the signed-in account.
    var storePath: String { Self.storeFolder.appending(path: "\(userID ?? "none").sqlite").path }
    static let storeFolder = URL.applicationSupportDirectory.appending(path: "DriveLive/store")

    func takeConfirmation() -> String? {
        defer { confirmed = nil }
        return confirmed
    }

    /// Asks for the password and returns the token for one call.
    func confirmation(_ reason: String) async throws -> String? {
        guard try await session?.stepUp(reason) == true else { throw DriveError.silent }
        return takeConfirmation()
    }

    /// A core call, off the main thread. Errors come back as `DriveError`.
    func core<T: Sendable>(_ work: @escaping @Sendable (NativeClientHandle) throws -> T) async throws -> T {
        let client = client, events = events, sent = token
        let (result, reported) = await withCheckedContinuation { done in
            DispatchQueue.global(qos: .userInitiated).async {
                let result = Result { try work(client) }
                done.resume(returning: (result, Self.reported(events)))
            }
        }
        if sent == token {
            // An expired session may have been seen by the upload loop alone, which only reports it here.
            if reported.mismatch { accountMismatch() } else if reported.expired { ended(coreOver) }
        }
        do { return try result.get() } catch {
            if case ServiceError.SessionExpired = error, sent == token { ended(coreOver) }
            // The app itself only locks core's screen (ScreenLocked). Core closes its vault when the server refused the session, and a call after that hears only of the vault.
            if case ServiceError.VaultClosed = error, sent != nil {
                let over = coreOver
                if sent == token, session?.coreClosed == true { ended(over); throw over }
                if token == nil { throw over }
            }
            throw DriveError(error)
        }
    }

    /// How the session that core held ended. Not about one that core never had.
    var coreOver: DriveError { client.sessionRevoked() ? .deviceRevoked : .sessionOver }

    /// Takes core's waiting events: what the server said about the session.
    private nonisolated static func reported(_ events: EventStreamHandle) -> (mismatch: Bool, expired: Bool) {
        var found = (mismatch: false, expired: false)
        while let event = try? events.next(timeoutMs: 0) {
            found.mismatch = found.mismatch || event.kind == "account_mismatch"
            found.expired = found.expired || event.kind == "session_expired"
        }
        return found
    }

    /// The session and the vault key belong to two accounts: the app closes, as the old one did.
    func accountMismatch() {
        ended(DriveError(kind: .signedOut, code: "account_mismatch",
                         text: "This session does not match the account of the vault key on this device."))
    }

    /// Core's request door. Any HTTP status comes back as an answer.
    func send(_ r: AuthHttpRequest) async throws -> AuthHttpResponse {
        let sent = self.token
        let opened = vaultKey
        let token = opened == nil && r.needsSession ? sent : nil
        let answer = try await core { client in
            if let token { try client.sendWithToken(request: r, token: token) } else { try client.send(request: r) }
        }
        if r.needsSession, sent == self.token {
            let error = DriveError(answer)
            // These answer 401 to a wrong password too; the first code is never about one.
            let proves = r.path.hasPrefix("/api/v1/auth/confirm") || r.path.hasPrefix("/api/v1/auth/password-proof/")
            if answer.status == 401, error.code == "device_revoked" {
                ended(error)
            } else if proves {
                return answer
            } else if (answer.status == 401 && ["unauthorized", "session_expired"].contains(error.code))
                || (answer.status == 403 && error.code == "account_deleted") {
                ended(error)
            } else if answer.status == 409, error.code == "account_mismatch" {
                accountMismatch()
            } else if (200..<300).contains(answer.status), let opened, opened === vaultKey, LiveDefaults.shared.recoverySent,
                      ((try? AppKeychain.read(AppKeychain.token)) ?? nil) == sent {
                // An unlock after the recovery was sent, and the session lives: that recovery did not end it.
                LiveDefaults.shared.recoverySent = false
            }
        }
        return answer
    }

    private func ended(_ error: DriveError) {
        guard !changingPassword || error.code == "account_mismatch" else { return }
        let sent = token
        // Not for a session that came after the one that was refused.
        Task { if sent == token { await session?.ended(error) } }
    }

    /// Only where core has no typed call. Keys are snake_case on the wire, camelCase in Swift.
    func json<T: Decodable>(_ method: String, _ path: String, _ body: (any Encodable)? = nil) async throws -> T {
        let encoder = JSONEncoder()
        encoder.keyEncodingStrategy = .convertToSnakeCase
        let decoder = JSONDecoder()
        decoder.keyDecodingStrategy = .convertFromSnakeCase
        let sent = try body.map { String(decoding: try encoder.encode($0), as: UTF8.self) }
        let answer = try await send(AuthHttpRequest(method: method, path: path, bodyJson: sent, needsSession: true, confirmToken: nil))
        guard (200..<300).contains(answer.status) else { throw DriveError(answer) }
        do { return try decoder.decode(T.self, from: Data((answer.bodyJson.isEmpty ? "{}" : answer.bodyJson).utf8)) }
        catch { throw DriveError(kind: .other, text: "The server's answer could not be read.") }
    }

    private var unstored: String?
    /// Writes this session's token where the next start and the extensions read it; what a locked iPhone refused is tried again at every return to the app.
    func keepSession(_ token: String) { unstored = token; storeSession() }
    func storeSession() {
        guard let token = unstored else { return }
        guard token == self.token else { unstored = nil; return }
        try? BeebeebKeychainCore.storeString(token, key: BeebeebKeychainCore.sessionTokenKey)
        try? KeychainManager.storeString(token, key: "io.beebeeb.backupToken")
        if (try? AppKeychain.write(AppKeychain.token, token)) != nil { unstored = nil }
    }

    /// The server handed out a new session token (a password change) and ended the one before: there is no way back to that one.
    func replaceSession(_ token: String) {
        guard let previous = self.token, previous != token else { return }
        self.token = token
        // Locked meanwhile: the next unlock gives core the token.
        if let userID, let vaultKey { _ = try? client.adoptSession(accountId: userID, token: token, masterKey: vaultKey) }
        keepSession(token)
    }

    /// Puts a readable file of ours into the vault through the upload queue. The queue takes the file over.
    /// `trail` as in `FilesService.newFolder`.
    func upload(_ file: URL, in folder: FileID?, trail: [FileID]? = nil) async throws -> FileItem {
        guard let transfers else { throw DriveError(kind: .locked, text: "Unlock Beebeeb Drive to upload.") }
        return try await transfers.take(file, into: folder, trail: trail ?? [folder].compactMap { $0 })
    }

    /// The server has something the open lists do not show yet. Calls close together are answered once, and one that
    /// arrives while the lists are being read is answered by one more round after it.
    func filesChanged() {
        if changeWaiting { changePending = true; return }
        changeWaiting = true
        Task {
            repeat {
                changePending = false
                for run in changed { await run() }
            } while changePending
            changeWaiting = false
        }
    }

    func onFilesChanged(_ run: @escaping @MainActor () async -> Void) { changed.append(run) }
    func onOpen(_ run: @escaping @MainActor () async -> Void) { opened.append(run) }
    func onClose(_ run: @escaping @MainActor () async -> Void) { closed.append(run) }
    /// `needsServer`: it tells the server something, so it goes before the ones that only remove.
    func onSignOut(_ name: String, needsServer: Bool = false, _ clear: @escaping @MainActor () async throws -> Void) {
        clearers.append((name, needsServer, clear))
    }

    func runOpened() async {
        let asked = closes
        for run in opened where asked == closes { await run() }
    }

    @discardableResult func runClosed() -> Task<Void, Never> {
        closes += 1
        let before = closing
        let task = Task {
            for run in closed { await run() }
            await before?.value
        }
        closing = task
        return task
    }

    /// Until everything that closes has closed: what it takes away must not be what the next unlock opened.
    func closeDone() async { await closing?.value }

    /// The session still works while this runs. Every clearer runs; the names of what could not be cleared.
    func runSignOut() async -> [String] {
        var stayed: [String] = []
        for clearer in clearers.filter(\.needsServer) + clearers.filter({ !$0.needsServer }) {
            do { try await clearer.clear() } catch { stayed.append(clearer.name) }
        }
        return stayed
    }
}
