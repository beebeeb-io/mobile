import DriveCore
import Foundation
import ManifestSQLite
import UIKit

/// The engine's own manifest, read only but for `sendAgain`.
enum Manifest {
    private static var path: String { URL.documentsDirectory.appending(path: "SQLite/beebeeb-backup.db").path }

    /// The photos this account's manifest says are stored, with the server file of each.
    static func sent(by user: String) -> [(asset: String, file: String)] {
        rows("""
            SELECT local_asset_id, remote_file_id, uploaded_account_id FROM backup_assets
            WHERE status = 'uploaded' AND remote_file_id IS NOT NULL
            """).filter { $0[2].isEmpty || $0[2] == user }.map { (asset: $0[0], file: $0[1]) }
    }

    /// Queues them again. A row changes only while it still names that file.
    static func sendAgain(_ lost: [(asset: String, file: String)]) {
        var db: OpaquePointer?
        defer { exsqlite3_close(db) }
        guard exsqlite3_open_v2(path, &db, SQLITE_OPEN_READWRITE, nil) == SQLITE_OK, let db else { return }
        exsqlite3_busy_timeout(db, 2000)
        guard exsqlite3_exec(db, "BEGIN IMMEDIATE", nil, nil, nil) == SQLITE_OK else { return }
        let now = Int64(Date().timeIntervalSince1970 * 1000)
        for row in lost { BackupManifestStore.requeueRemoteGone(db, assetId: row.asset, fileId: row.file, nowMs: now) }
        if exsqlite3_exec(db, "COMMIT", nil, nil, nil) != SQLITE_OK { exsqlite3_exec(db, "ROLLBACK", nil, nil, nil) }
    }

    static func rows(_ sql: String) -> [[String]] {
        var db: OpaquePointer?, statement: OpaquePointer?
        defer { exsqlite3_finalize(statement); exsqlite3_close(db) }
        guard exsqlite3_open_v2(path, &db, SQLITE_OPEN_READONLY, nil) == SQLITE_OK else { return [] }
        exsqlite3_busy_timeout(db, 2000)
        guard exsqlite3_prepare_v2(db, sql, -1, &statement, nil) == SQLITE_OK else { return [] }
        var rows: [[String]] = []
        while exsqlite3_step(statement) == SQLITE_ROW {
            rows.append((0..<exsqlite3_column_count(statement)).map { column in
                exsqlite3_column_text(statement, column).map { String(cString: $0) } ?? ""
            })
        }
        return rows
    }

    /// Server file id -> the photo on this iPhone it was made from, and that photo's date.
    static func uploaded() -> [String: (asset: String, created: String)] {
        Dictionary(rows("""
            SELECT remote_file_id, local_asset_id, created_at FROM backup_assets
            WHERE status IN ('uploaded', 'orphaned') AND remote_file_id IS NOT NULL
            """).map { ($0[0], (asset: $0[1], created: $0[2])) }, uniquingKeysWith: { $1 })
    }

    static func date(_ text: String) -> Date? {
        if text.isEmpty { return nil }
        if let ms = Double(text) { return Date(timeIntervalSince1970: ms / 1000) }
        var text = text.replacingOccurrences(of: " ", with: "T").replacing(#/\.\d+/#, with: "")
        if text.count == 19 { text += "Z" }
        return ISO8601DateFormatter().date(from: text)
    }
}

extension FileServiceHandle {
    /// With a `store`: from this iPhone's list, which also works offline. Without: from the server.
    func allChildren(of parent: String?, store: StoreHandle? = nil) throws -> [FileData] {
        var all: [FileData] = [], cursor: String?
        repeat {
            let page = try store.map { try childrenPage(store: $0, parentId: parent, sort: .name, after: cursor, limit: 500) }
                ?? listPage(parentId: parent, trashed: false, cursor: cursor, limit: 500)
            all += page.records()
            cursor = page.nextCursor()
        } while cursor != nil
        return all
    }

    /// Every file under a folder, at any depth; the device's own marker file is not one of them.
    func files(under folder: String) throws -> [FileData] {
        var queue = [folder], seen = Set<String>(), files: [FileData] = []
        while let next = queue.popLast() {
            guard seen.insert(next).inserted else { continue }
            for d in try allChildren(of: next) {
                if d.isFolder { queue.append(d.id) } else if d.name != ".device.json" { files.append(d) }
            }
        }
        return files
    }

    /// The folder Backups root, or nil. Core decides which one counts.
    func backupsRoot(store: StoreHandle? = nil) throws -> String? {
        let top = try allChildren(of: nil, store: store).filter(\.isFolder)
        switch try backupResolveRoot(candidates: top.map {
            BackupRootCandidate(id: $0.id, name: $0.name, isTrashed: $0.isTrashed, createdAtMs: $0.createdAtMs ?? 0, systemRole: $0.systemRole)
        }) {
        case .use(let id), .claim(let id, _): return id
        case .create: return nil
        }
    }
}

extension LiveContext {
    /// `Backups / <this iPhone> / <category>`, found or made. The one already in use stays, also when renamed or moved.
    func backupFolder(_ category: String, current: String?) async throws -> String {
        let device = UIDevice.current.name
        // Files learns of a Backups folder made here.
        defer { Task { await FilesLocation.publishBackupsRoot(self) } }
        // Only an answer that it is gone makes another one; without a connection the folder in use stays.
        if let current, !(await FileCore.of(self).isGone(current)) { return current }
        return try await core { client in
            let files = client.files()
            func child(_ name: String, of parent: String) throws -> String {
                try files.allChildren(of: parent).first { $0.isFolder && $0.name == name }?.id
                    ?? files.createFolder(name: name, parentId: parent).id
            }
            let root = try files.backupsRoot() ?? files.createFolder(name: backupRootName(), parentId: nil).id
            return try child(category, of: child(device, of: root))
        }
    }

    /// The `value` of an account preference; the server keeps some as JSON text.
    func preference(_ key: String) async throws -> [String: Any]? {
        let answer = try await send(AuthHttpRequest(method: "GET", path: "/api/v1/preferences/\(key)", bodyJson: nil,
                                                    needsSession: true, confirmToken: nil))
        if answer.status == 404 { return nil }
        guard answer.status < 300 else { throw DriveError(kind: .other, text: "Could not read your settings.") }
        let value = (try? JSONSerialization.jsonObject(with: Data(answer.bodyJson.utf8)) as? [String: Any])?["value"]
        if let text = value as? String { return try? JSONSerialization.jsonObject(with: Data(text.utf8)) as? [String: Any] }
        return value as? [String: Any]
    }

    func setPreference(_ key: String, _ value: [String: Any]) async throws {
        let body = String(decoding: try JSONSerialization.data(withJSONObject: ["value": value]), as: UTF8.self)
        let answer = try await send(AuthHttpRequest(method: "PUT", path: "/api/v1/preferences/\(key)", bodyJson: body,
                                                    needsSession: true, confirmToken: nil))
        guard answer.status < 300 else { throw DriveError(kind: .other, text: "Could not save your settings.") }
    }
}
