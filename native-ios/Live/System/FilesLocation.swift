import DriveCore
import FileProvider
import Foundation
import SQLite3
import UIKit

/// Beebeeb inside Files: what `BeebeebCryptoModule.swift` did around the extension. The extension lists and
/// decrypts by itself; the app gives it consent, its key and the domain, and takes all three away.
private let appGroup = "group.io.beebeeb.shared"
private var group: UserDefaults? { UserDefaults(suiteName: appGroup) }
private var domain: NSFileProviderDomain {
    NSFileProviderDomain(identifier: NSFileProviderDomainIdentifier("io.beebeeb.files"), displayName: "Beebeeb Drive")
}
private let schemaKey = "io.beebeeb.fileProviderDomainSchema"
private let schema = "replicated-v6-cache-bootstrap"
private let authRequiredKey = "io.beebeeb.fileProvider.requireDeviceAuth"
private let unlockedUntilKey = "io.beebeeb.fileProvider.unlockedUntilMs"
// The extension's `FilesAppNotes` has the same two.
private let changedAtKey = "io.beebeeb.fileProvider.changedAt"
private let unsentPrefix = "io.beebeeb.fileProvider.unsent."

// MARK: - The cache gate today's backup engine and the extension share

extension FileProviderCacheDB {
    static let shared = FileProviderCacheDB(gate: .shared, owedStore: (
        get: { group?.bool(forKey: "io.beebeeb.fileprovider.cache-reset-owed.v1") ?? false },
        set: { group?.set($0, forKey: "io.beebeeb.fileprovider.cache-reset-owed.v1") }
    ))
}

extension BackupGateLifecycle {
    static let shared = BackupGateLifecycle(
        gate: .shared,
        interrupt: {
            ThumbnailQueueDB.shared.interruptInFlightStatement()
            FileProviderCacheDB.shared.interruptInFlightStatements()
        },
        waitForQuiet: { timeout in
            BackupSQLiteQuiesce.waitForAll(timeout: timeout, [
                { ThumbnailQueueDB.shared.waitForQuiet(timeout: $0) },
                { FileProviderCacheDB.shared.waitForQuiet(timeout: $0) },
            ])
        },
        payOwedReset: { DispatchQueue.global(qos: .utility).async { settleOwedFileProviderCacheReset() } }
    )
}

private func cacheURL() -> URL? {
    guard let container = FileManager.default.containerURL(forSecurityApplicationGroupIdentifier: appGroup) else { return nil }
    let folder = container.appendingPathComponent("file-provider-db", isDirectory: true)
    try? FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
    PlaintextStorageProtection.protect(folder)
    return PlaintextStorageProtection.migrateFileProviderCacheDatabaseIfNeeded(
        from: container.appendingPathComponent("file-provider-cache.sqlite"),
        to: folder.appendingPathComponent("file-provider-cache.sqlite"))
}

/// Empties the cache in place: the extension keeps the file open, so it is never unlinked.
private func resetCache() -> Bool {
    guard let url = cacheURL() else { return false }
    guard FileManager.default.fileExists(atPath: url.path) else { return true }
    return PlaintextStorageProtection.resetSQLiteInPlace(url, scope: FileProviderCacheDB.shared).ok
}

/// Pays a reset the background gate refused earlier, before anyone writes the next account's names.
@discardableResult
func settleOwedFileProviderCacheReset() -> Bool {
    FileProviderCacheDB.shared.settleOwedReset(resetCache, escalate: {
        // It keeps failing: take the extension's view away instead.
        NSFileProviderManager.remove(domain, mode: .removeAll) { _, _ in }
    })
}

// MARK: - The location

@MainActor enum FilesLocation {
    static var isOn: Bool {
        guard let group, group.bool(forKey: BeebeebKeychainCore.fileProviderTrustedMountKey) else { return false }
        return group.object(forKey: BeebeebKeychainCore.fileProviderEnabledKey) as? Bool ?? true
    }

    /// Only a mount that worked writes this.
    static var everMounted: Bool { group?.string(forKey: schemaKey) != nil }

    /// Told when `isOn` may have changed, whoever asked for it.
    static var changed: (() -> Void)?

    private static var tail: Task<Void, Never>?

    /// One change at a time: a turn-off that arrives during a mount runs after it, and Files ends off.
    private static func inTurn(_ work: @escaping @MainActor () async throws -> Void) async throws {
        let previous = tail
        let task = Task { @MainActor in
            await previous?.value
            try await work()
        }
        tail = Task { _ = try? await task.value }
        try await task.value
    }

    private static var failed: DriveError { DriveError(kind: .other, text: "Beebeeb Drive could not be set up in Files. Try again.") }

    private static func exists() async throws -> Bool {
        try await NSFileProviderManager.domains().contains { $0.identifier == domain.identifier }
    }

    /// The person switched Beebeeb off inside Files; iOS keeps it added.
    static func switchedOff() async -> Bool {
        guard isOn, let domains = try? await NSFileProviderManager.domains() else { return false }
        return domains.first { $0.identifier == domain.identifier }?.userEnabled == false
    }

    private static func consent(_ on: Bool) {
        group?.set(on, forKey: BeebeebKeychainCore.fileProviderEnabledKey)
        group?.set(on, forKey: BeebeebKeychainCore.fileProviderTrustedMountKey)
        group?.set(true, forKey: authRequiredKey)
        group?.set(0, forKey: unlockedUntilKey)
        changed?()
    }

    private static func clearCache() async -> Bool {
        group?.dictionaryRepresentation().keys
            .filter { $0.hasPrefix("io.beebeeb.fileProvider.enumerator.") || $0.hasPrefix(unsentPrefix) }
            .forEach { group?.removeObject(forKey: $0) }
        if let container = FileManager.default.containerURL(forSecurityApplicationGroupIdentifier: appGroup) {
            for name in ["BeebeebFileProvider", "FileProviderCache"] {
                try? FileManager.default.removeItem(at: container.appendingPathComponent(name))
            }
        }
        // A sign-out may hit the extension's lock: one retry.
        return await Task.detached {
            if resetCache() { return true }
            usleep(250_000)
            return resetCache()
        }.value
    }

    /// `reset` = a clean mount. Without it an existing domain stays: removing one drops what Files has not uploaded.
    static func mount(reset: Bool, still: @escaping @MainActor () -> Bool) async throws {
        try await inTurn {
            guard still() else { return }
            if reset { consent(true) }
            guard isOn, settleOwedFileProviderCacheReset() else { throw failed }
            var there = try await exists()
            if reset || !there || group?.string(forKey: schemaKey) != schema {
                let marker = PlaintextStorageProtection.purgePendingSnapshot()
                if there { _ = try await NSFileProviderManager.remove(domain, mode: .removeAll) }
                there = false
                guard await clearCache() else { throw failed }
                // The extension refuses to write while a purge is marked unfinished; this reset finished it.
                if let nonce = marker.clearableNonce { PlaintextStorageProtection.clearPurgePending(nonce: nonce) }
                else if marker.isPending { PlaintextStorageProtection.clearUnreadablePurgePendingMarker() }
            }
            if !there {
                guard isOn, still() else { return }
                try await NSFileProviderManager.add(domain)
                // A sign-out may have taken the consent while iOS was adding.
                guard isOn, still() else { _ = try await NSFileProviderManager.remove(domain, mode: .removeAll); return }
            }
            group?.set(schema, forKey: schemaKey)
            signal()
        }
    }

    static func unmount() async throws {
        try await inTurn {
            consent(false)
            group?.removeObject(forKey: "io.beebeeb.simulatorFileProviderMasterKey")
            KeychainManager.deleteFileProviderKey()
            if try await exists() { _ = try await NSFileProviderManager.remove(domain, mode: .removeAll) }
            guard await clearCache() else { throw failed }
        }
    }

    /// Gives the extension the id of the Backups folder, which Files then refuses to rename or delete
    /// (the old `setFileProviderProtectedFolder`). A mount empties the cache, so it is written after each one.
    static func publishBackupsRoot(_ c: LiveContext) async {
        guard isOn, let user = c.userID else { return }
        do {
            let root = try await c.core { try $0.files().backupsRoot() }
            // Core's own list can still be empty (first start after the update): then what was written before stays.
            guard let root, c.userID == user, isOn, !PlaintextStorageProtection.isPurgePending() else { return }
            if await Task.detached(operation: { writeBackupsRoot(root) }).value { signal() }
        } catch {}  // Not found out: what is there stays.
    }

    /// Items iOS has not uploaded yet, and their size. Throws when iOS cannot say: that is not "nothing waits".
    /// iOS lists only what the server already has once; a new file or folder is in the extension's own notes.
    /// `bytes` is nil when a new folder waits: how much is in it is not known, so `count` says too little.
    static func pending() async throws -> (count: Int, bytes: Int64?) {
        guard let manager = NSFileProviderManager(for: domain) else { throw failed }
        let enumerator = manager.enumeratorForPendingItems()
        defer { enumerator.invalidate() }
        let changed: (count: Int, bytes: Int64) = try await withCheckedThrowingContinuation { done in
            enumerator.enumerateItems(for: PendingItems(enumerator, done), startingAt: NSFileProviderPage.initialPageSortedByName as NSFileProviderPage)
        }
        let new = group?.dictionaryRepresentation().filter { $0.key.hasPrefix(unsentPrefix) } ?? [:]
        let sizes = new.values.map { ($0 as? NSNumber)?.int64Value ?? 0 }
        // The extension notes a folder with -1.
        return (changed.count + new.count, sizes.contains { $0 < 0 } ? nil : sizes.reduce(changed.bytes, +))
    }

    private static var telling: Task<Void, Never>?
    private static var told = Date.distantPast

    /// The server has something Files does not show yet: the extension lists again, also what it listed a moment ago.
    /// Every opened folder is then read again in full, so a long upload tells it seldom: at most every five minutes in
    /// front, where nobody looks at Files and `leaving` tells what waits, and at most twice a minute behind it.
    static func filesChanged() {
        guard isOn, telling == nil else { return }
        let active = UIApplication.shared.applicationState == .active
        let wait = (active ? 300 : 30) - Date.now.timeIntervalSince(told)
        guard active || wait > 0 else { return tell() }
        telling = Task {
            try? await Task.sleep(for: .seconds(max(1, wait)))
            if !Task.isCancelled { tell() }
        }
    }

    /// The person leaves, perhaps to Files: what waits is told now.
    static func leaving() { if telling != nil { tell() } }

    private static func tell() {
        telling?.cancel()
        telling = nil
        told = .now
        guard isOn else { return }
        group?.set(told.timeIntervalSince1970, forKey: changedAtKey)
        signal()
    }

    static func signal() {
        let manager = NSFileProviderManager(for: domain)
        manager?.signalEnumerator(for: .rootContainer) { _ in }
        manager?.signalEnumerator(for: .workingSet) { _ in }
    }

    /// After every unlock: the extension's own copy of the key, and Files' "sign in" throttle lifted.
    static func unlocked(_ key: MasterKeyHandle, user: String) async {
        guard isOn, !PlaintextStorageProtection.isPurgePending(),
              BeebeebKeychainCore.loadString(key: BeebeebKeychainCore.masterKeyOwnerKey) == user,
              BeebeebKeychainCore.loadString(key: BeebeebKeychainCore.sessionUserIdKey) == user,
              let manager = NSFileProviderManager(for: domain),
              var bytes = try? key.exportForKeychain() else { return }
        let outcome = KeychainManager.syncFileProviderWrappedKey(
            masterKeyBytes: bytes, label: BeebeebCryptoBridge.kMasterKeyLabel,
            allowed: { MainActor.assumeIsolated { isOn } && !PlaintextStorageProtection.isPurgePending() })
        bytes.resetBytes(in: 0..<bytes.count)
        if case .revoked = outcome { return }
        if case .notAllowed = outcome { return }
        try? await manager.signalErrorResolved(NSFileProviderError(.notAuthenticated))
        // Older builds parked Trash edits as cannotSynchronize; wake them once.
        let recovered = "files.cannotSynchronizeRecovery.v2"
        if group?.bool(forKey: recovered) != true,
           (try? await manager.signalErrorResolved(NSFileProviderError(.cannotSynchronize))) != nil {
            group?.set(true, forKey: recovered)
        }
        signal()
    }

    /// true when the extension told Files "Authentication Required" in the last 15 minutes. Forgets the record.
    static func takeAuthRequired() -> Bool {
        guard let url = cacheURL(), FileManager.default.fileExists(atPath: url.path),
              let section = FileProviderCacheDB.shared.enter() else { return false }
        var db: OpaquePointer?
        guard sqlite3_open_v2(url.path, &db, SQLITE_OPEN_READWRITE | SQLITE_OPEN_FULLMUTEX, nil) == SQLITE_OK, let db else {
            section.finish(closing: db)
            return false
        }
        defer { section.finish(closing: db) }
        section.attach(db)
        section.setBusyTimeout(db, milliseconds: 2000)
        var at: Double?
        var read: OpaquePointer?
        if sqlite3_prepare_v2(db, "SELECT value FROM sync_state WHERE key = 'files.authRequiredAt'", -1, &read, nil) == SQLITE_OK,
           sqlite3_step(read) == SQLITE_ROW, let text = sqlite3_column_text(read, 0) {
            at = Double(String(cString: text))
        }
        sqlite3_finalize(read)
        guard let at, section.admits else { return false }
        sqlite3_exec(db, "DELETE FROM sync_state WHERE key = 'files.authRequiredAt'", nil, nil, nil)
        let age = Date().timeIntervalSince1970 - at
        return age >= -60 && age <= 15 * 60
    }
}

/// The row `protected.backupsRootId` of the Files cache. true = written.
private func writeBackupsRoot(_ id: String) -> Bool {
    guard settleOwedFileProviderCacheReset(), let url = cacheURL(),
          let section = FileProviderCacheDB.shared.enter() else { return false }
    var db: OpaquePointer?
    let flags = SQLITE_OPEN_READWRITE | SQLITE_OPEN_CREATE | SQLITE_OPEN_FULLMUTEX
    guard sqlite3_open_v2(url.path, &db, flags, nil) == SQLITE_OK, let db else {
        section.finish(closing: db)
        return false
    }
    defer { section.finish(closing: db) }
    section.attach(db)
    section.setBusyTimeout(db, milliseconds: 2000)
    guard section.admits,
          sqlite3_exec(db, "CREATE TABLE IF NOT EXISTS sync_state (key TEXT PRIMARY KEY, value TEXT)", nil, nil, nil) == SQLITE_OK
    else { return false }
    let sql = "INSERT INTO sync_state(key, value) VALUES('protected.backupsRootId', ?) ON CONFLICT(key) DO UPDATE SET value = excluded.value"
    var statement: OpaquePointer?
    guard sqlite3_prepare_v2(db, sql, -1, &statement, nil) == SQLITE_OK else { return false }
    defer { sqlite3_finalize(statement) }
    sqlite3_bind_text(statement, 1, id, -1, unsafeBitCast(-1, to: sqlite3_destructor_type.self))
    return section.admits && sqlite3_step(statement) == SQLITE_DONE
}

private final class PendingItems: NSObject, NSFileProviderEnumerationObserver, @unchecked Sendable {
    private let enumerator: any NSFileProviderPendingSetEnumerator
    private let done: CheckedContinuation<(count: Int, bytes: Int64), Error>
    private var count = 0
    private var bytes: Int64 = 0

    init(_ enumerator: any NSFileProviderPendingSetEnumerator, _ done: CheckedContinuation<(count: Int, bytes: Int64), Error>) {
        self.enumerator = enumerator
        self.done = done
    }

    func didEnumerate(_ items: [any NSFileProviderItemProtocol]) {
        for item in items where item.isUploaded == false {
            count += 1
            bytes += item.documentSize??.int64Value ?? 0
        }
    }

    func finishEnumerating(upTo nextPage: NSFileProviderPage?) {
        if let nextPage { enumerator.enumerateItems(for: self, startingAt: nextPage) } else { done.resume(returning: (count, bytes)) }
    }

    func finishEnumeratingWithError(_ error: Error) { done.resume(throwing: error) }
}
