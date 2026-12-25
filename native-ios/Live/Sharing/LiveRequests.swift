import DriveCore
import Foundation

@MainActor final class LiveRequests: RequestsService {
    private let c: LiveContext
    /// Each request's upload link, as last read or made; its key is in it, so it stays in memory.
    private var urls: [String: URL] = [:]

    init(_ c: LiveContext) {
        self.c = c
        c.onClose { [weak self] in self?.urls = [:] }
    }

    func list(after: String?) async throws -> Page<FileRequest> {
        let app = c.webApp
        let rows = try await c.shares { try $0.fileRequests(appUrl: app) }
        for row in rows { urls[row.id] = row.url.flatMap { URL(string: $0) } }
        return Page(items: rows.map { row in
            FileRequest(id: row.id, title: row.title, note: row.description, folder: row.targetFolderId,
                        maxFiles: Int(row.maxFiles ?? 0), maxBytes: row.maxTotalBytes.map { Int64($0) },
                        files: Int(row.filesReceived), bytes: Int64(row.totalBytesReceived), created: unixDate(row.createdAt),
                        expires: unixDate(row.expiresAt), closed: row.state == .revoked)
        })
    }

    func create(_ options: RequestOptions) async throws -> FileRequest {
        let app = c.webApp
        let created = try await c.shares {
            try $0.createFileRequest(appUrl: app, title: options.title, description: options.note, targetFolderId: options.folder,
                                     maxFiles: options.maxFiles.map { UInt32($0) }, maxTotalBytes: options.maxBytes.map { UInt64($0) },
                                     expiresInSecs: options.expiresInSeconds.map { UInt64($0) })
        }
        urls[created.shareId] = URL(string: created.link)
        return FileRequest(id: created.shareId, title: options.title, note: options.note, folder: options.folder,
                           maxFiles: options.maxFiles ?? 0, maxBytes: options.maxBytes, created: Date(),
                           expires: options.expiresInSeconds.map { Date(timeIntervalSinceNow: TimeInterval($0)) })
    }

    func link(_ request: FileRequest) async throws -> URL? {
        if urls[request.id] == nil { _ = try await list(after: nil) }
        return urls[request.id]
    }

    func close(_ request: FileRequest) async throws {
        let id = request.id
        try await c.shares { try $0.closeFileRequest(id: id) }
    }

    /// Hidden, not deleted: what came in through a request opens with that request's key.
    func remove(_ request: FileRequest) async throws {
        struct Answer: Decodable {}
        let _: Answer = try await c.json("POST", "/api/v1/file-requests/\(request.id)/hide")
        urls[request.id] = nil
    }
}
