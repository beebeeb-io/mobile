import DriveCore
import Foundation
import Observation

@MainActor @Observable final class LiveSharing: SharingService {
    private(set) var preparing: LinkPreparing?
    @ObservationIgnored private let c: LiveContext
    /// Opened links by token; core holds the key and passphrase that save them.
    @ObservationIgnored private var received: [String: ReceivedLinkHandle] = [:]
    /// What was downloaded from a link and is not in the uploads yet, by token: a link that works once gives it once.
    @ObservationIgnored private var fetched: [String: URL] = [:]
    private typealias Shown = (id: String, key: Data, fingerprint: String)
    /// By address, the new key the warning was about.
    @ObservationIgnored private var warned: [String: Data] = [:]
    /// By address, the new key core found while sharing; the next warning is about it.
    @ObservationIgnored private var changed: [String: Data] = [:]
    /// By address, the key of who shares something with this account, as its newest invite gives it.
    @ObservationIgnored private var senders: [String: Data] = [:]
    /// By address, the person and the key whose number was last on the screen.
    @ObservationIgnored private var shown: [String: Shown] = [:]

    /// Names by address, for the lists; "" = this person gives none.
    @ObservationIgnored private var names: [String: String] = [:]
    /// The opened names of what others share, by invite id.
    @ObservationIgnored private var titles: [String: String] = [:]

    private nonisolated static let folder = URL.cachesDirectory.appending(path: "DriveLive/received", directoryHint: .isDirectory)

    init(_ c: LiveContext) {
        self.c = c
        // A save cut off by the app being ended leaves its readable copy behind.
        try? FileManager.default.removeItem(at: Self.folder)
        c.onClose { [weak self] in
            self?.received = [:]
            self?.names = [:]
            self?.titles = [:]
        }
        c.onSignOut("saved links") { [weak self] in
            // Public keys, kept through a lock: a number is often compared on a call, and its page is still there after.
            self?.warned = [:]
            self?.changed = [:]
            self?.senders = [:]
            self?.shown = [:]
            self?.received = [:]
            self?.fetched = [:]
            if FileManager.default.fileExists(atPath: Self.folder.path) { try FileManager.default.removeItem(at: Self.folder) }
        }
    }

    // MARK: Lists

    func withMe(after: String?) async throws -> Page<SharedWithMe> {
        let store = try c.openStore()
        let all = try await c.shares { try $0.incomingInvites(store: store) }
        keepSenders(all)
        let rows = all.filter(Self.through)
        let files = FileCore.of(c)
        files.sharedNow(rows.map(\.itemId))
        await openNames(rows)
        let people = await names(of: rows.map(\.email))
        return Page(items: rows.map { row in
            let name = row.name ?? titles[row.id] ?? Self.name(row)
            // What others share only opens here, whatever the role.
            let item = FileItem(id: row.itemId, name: name, isFolder: row.isFolder, size: Int64(row.sizeBytes ?? 0),
                                kind: row.isFolder ? .folder : FileKind(name: name, mime: nil), shared: true, readOnly: true,
                                offline: files.offline(row.itemId), sharedWithMe: true)
            return SharedWithMe(id: row.id, item: item, from: row.email, date: unixDate(row.createdAt), role: Self.role(row.permission),
                                expires: unixDate(row.expiresAt), fromName: people[row.email])
        })
    }

    private func keepSenders(_ rows: [ShareInviteData]) {
        for row in rows.sorted(by: { ($0.createdAt ?? 0) < ($1.createdAt ?? 0) }) {
            if let key = row.senderPublicKey { senders[normalizeEmail(raw: row.email)] = key }
        }
    }

    /// Each name is opened once while the app is open. One that does not open leaves the plain words for it.
    private func openNames(_ rows: [ShareInviteData]) async {
        guard let store = try? c.openStore() else { return }
        let sealed = rows.filter { $0.name == nil && titles[$0.id] == nil }.map(\.id)
        for start in stride(from: 0, to: sealed.count, by: 8) {
            if Task.isCancelled { return }
            let ids = Array(sealed[start..<min(start + 8, sealed.count)])
            let custody = FolderCustody.shared.memory()
            let found = try? await c.shares {
                try $0.sharedNames(store: store, inviteIds: ids, custodySeen: custody.seen, custodyUnreadable: custody.unreadable,
                                   custody: FolderCustody.shared)
            }
            // Locked meanwhile: nothing readable stays.
            guard c.userID != nil, c.vaultKey != nil else { return }
            if let found { titles.merge(found) { _, new in new } }
        }
    }

    /// Each person is asked for once while the app is open. A name that cannot be had leaves the address.
    private func names(of emails: [String]) async -> [String: String] {
        let new = Set(emails.filter { names[$0] == nil })
        await withTaskGroup(of: (String, String?).self) { group in
            for email in new {
                group.addTask { [weak self] in
                    guard let answer = try? await self?.contact(email) else { return (email, nil) }
                    return (email, answer.displayName ?? "")
                }
            }
            for await (email, name) in group { if let name, c.userID != nil { names[email] = name } }
        }
        return names.filter { !$0.value.isEmpty }
    }

    func byMe(after: String?) async throws -> Page<ShareLink> {
        let app = c.webApp
        let shared = try await sharedFolders()
        let rows = try await c.shares { try $0.myLinks(appUrl: app) + (shared ? $0.folderLinks(appUrl: app, folderId: nil) : []) }
        var folders: [String: String] = [:]
        for id in Set(rows.filter(\.isFolder).map(\.itemId)) {
            folders[id] = try? await c.core { try $0.files().get(id: id) }.name
        }
        let views = await viewOnly(), limits = shared ? await limits() : [:]
        return Page(items: rows.map { Self.link($0, folderName: folders[$0.itemId], viewOnly: views, limits: limits) }
            .sorted { ($0.created ?? .distantPast) > ($1.created ?? .distantPast) })
    }

    func links(of id: FileID) async throws -> [ShareLink] {
        let app = c.webApp
        let file = try await c.core { try $0.files().get(id: id) }
        let shared = file.isFolder ? try await sharedFolders() : false
        let rows = try await c.shares { shares in
            if !file.isFolder { return try shares.myLinks(appUrl: app).filter { $0.itemId == id && !$0.isBundle } }
            return shared ? try shares.folderLinks(appUrl: app, folderId: id) : []
        }
        let views = await viewOnly(), limits = shared ? await limits() : [:]
        return rows.map { Self.link($0, folderName: file.name, viewOnly: views, limits: limits) }
    }

    /// The storage limits of the folder links and what is used of them. Core's rows do not carry these.
    private func limits() async -> [String: FolderLimit] {
        struct Mine: Decodable { let links: [FolderLimit] }
        let mine: Mine? = try? await c.json("GET", "/api/v1/shares/folder-links")
        return Dictionary((mine?.links ?? []).map { ($0.id, $0) }) { first, _ in first }
    }
    private struct FolderLimit: Decodable { let id: String; let capBytes: Int64?; let capUsedBytes: Int64? }

    /// The file links the server marks "Can view". Core's rows do not carry it.
    private func viewOnly() async -> Set<String> {
        struct Mine: Decodable {
            struct Share: Decodable { let id: String; let access: String? }
            let shares: [Share]
        }
        let mine: Mine? = try? await c.json("GET", "/api/v1/shares/mine")
        return Set((mine?.shares ?? []).filter { $0.access == "view" }.map(\.id))
    }

    func invites() async throws -> [Invite] {
        let store = try c.openStore()
        let (incoming, sent) = try await c.shares { (try $0.incomingInvites(store: store), try $0.sentInvites()) }
        keepSenders(incoming)
        let people = await names(of: (incoming + sent).map(\.email))
        return incoming.map { Self.invite($0, incoming: true, person: people[$0.email]) }
            + sent.map { Self.invite($0, incoming: false, person: people[$0.email]) }
    }

    func members(_ id: FileID) async throws -> [ShareMember] {
        let invites = try await c.shares { try $0.sentInvites() }.filter { $0.itemId == id && Self.live($0) }
        // Someone who was invited twice is one person, with the most that any of the invites gives.
        var members: [ShareMember] = [], seen: Set<String> = []
        for row in invites where seen.insert(normalizeEmail(raw: row.email)).inserted {
            let all = invites.filter { normalizeEmail(raw: $0.email) == normalizeEmail(raw: row.email) }
            let through = all.contains(where: Self.through)
            let roles = all.filter { !through || Self.through($0) }.map { Self.role($0.permission) }
            members.append(ShareMember(id: row.id, folder: id, email: row.email,
                                       role: roles.contains(.edit) ? .edit : roles.contains(.add) ? .add : .view,
                                       name: (try? await contact(row.email))?.displayName,
                                       pending: !through, claimed: !through && all.contains { $0.state == .claimed }))
        }
        return members
    }

    private nonisolated static func live(_ row: ShareInviteData) -> Bool { [.approved, .active, .pending, .claimed].contains(row.state) }
    private nonisolated static func through(_ row: ShareInviteData) -> Bool { [.approved, .active].contains(row.state) }

    /// Every invite of one person on one file or folder, whatever became of it.
    private func rows(_ email: String, _ item: FileID) async throws -> [ShareInviteData] {
        let person = normalizeEmail(raw: email)
        return try await c.shares { try $0.sentInvites() }.filter { $0.itemId == item && normalizeEmail(raw: $0.email) == person }
    }

    /// The same access on each of a person's invites: the server goes by any of them.
    private func give(_ role: FolderRole, _ rows: [ShareInviteData]) async throws {
        let level = Self.permission(role)
        for id in rows.filter({ Self.live($0) && Self.role($0.permission) != role }).map(\.id) {
            try await c.shares { try $0.setInvitePermission(inviteId: id, permission: level) }
        }
    }

    func activity(_ folder: FileID?, after: String?) async throws -> Page<FolderEvent> {
        // The server keeps and hands out folder activity only where shared folders are on.
        guard try await sharedFolders() else { return Page(items: []) }
        let app = c.webApp
        let folders = try await c.shares { shares in
            var ids = [folder].compactMap { $0 }
            if folder == nil {
                ids = Array(Set(try shares.folderLinks(appUrl: app, folderId: nil).map(\.itemId)
                                + shares.sentInvites().filter(\.isFolder).map(\.itemId)))
            }
            return try ids.compactMap { id in
                // A shared folder in Trash has no activity to read; the others still show theirs.
                do { return (id: id, rows: try shares.folderActivity(folderId: id, limit: 50)) } catch ServiceError.InvalidInput where folder == nil {
                    return nil
                }
            }
        }
        // Of one folder, its name is on the page already.
        var titles: [FileID: String] = [:]
        if folder == nil { for found in folders where !found.rows.isEmpty { titles[found.id] = try? await FileCore.of(c).known(found.id).name } }
        return Page(items: folders.flatMap { found in found.rows.compactMap { row in
            let kind: FolderEvent.Kind? = switch row.kind {
            case "files_added": .added
            case "items_renamed": .renamed
            case "items_moved": .moved
            case "items_deleted": .deleted
            default: nil
            }
            guard let kind else { return nil }
            let who = (kind == .added ? row.label ?? row.actor : row.actor) ?? ""
            let first = unixDate(row.firstAt) ?? .distantPast
            return FolderEvent(id: row.id, kind: kind, who: who, count: Int(row.itemCount), first: first,
                               last: unixDate(row.lastAt) ?? first, folder: titles[found.id])
        } }.sorted { $0.last > $1.last })
    }

    // MARK: Changes

    /// The share mark in the file lists, fetched without holding up the screen that made the change.
    private func marksChanged(_ id: FileID) {
        Task { await FileCore.of(c).sharesChanged(id) }
    }

    func createLink(_ id: FileID, _ options: LinkOptions) async throws -> ShareLink {
        let app = c.webApp
        let file = try await c.core { try $0.files().get(id: id) }
        // The web page does not honour "Can view" yet: better no link than one that offers a download.
        if !file.isFolder && !options.canDownload {
            throw DriveError(kind: .refused, text: "A view-only link isn't available yet. Choose Can download to make a link.")
        }
        // Core trims a file link's password: one of only spaces would make a link without any.
        if let typed = options.passphrase, typed.trimmingCharacters(in: .whitespacesAndNewlines).count < 4 {
            throw DriveError(kind: .refused, text: "The password needs at least 4 characters.")
        }
        let shared = file.isFolder ? try await sharedFolders() : false
        if file.isFolder, !shared, options.role ?? .view != .view {
            throw DriveError(kind: .refused, text: "A folder link can only be view only for now. Choose Can view.")
        }
        // Without shared folders the snapshot below looks at each file itself.
        if !file.isFolder || shared { try await shareable(file) }
        let hours = options.expiresInHours.map { UInt32($0) }
        let opens = options.maxOpens.map { UInt32($0) }
        let passphrase = options.passphrase
        let created: CreatedLinkData
        if shared {
            preparing = LinkPreparing(done: 0, total: 0)
            defer { preparing = nil }
            let level = Self.level(options.role ?? .view)
            let label = options.label
            let cap = options.maxBytes.map { UInt64($0) }
            let custody = FolderCustody.shared.memory()
            let store = try c.openStore()
            do {
                created = try await c.shares {
                    try $0.createFolderLink(store: store, appUrl: app, folderId: id, accessLevel: level, label: label, expiresInHours: hours,
                                            capBytes: cap, maxOpens: opens, passphrase: passphrase, custodySeen: custody.seen,
                                            custodyUnreadable: custody.unreadable, custody: FolderCustody.shared)
                }
            } catch { throw await misplaced(file, error) ?? error }
        } else if file.isFolder {
            preparing = LinkPreparing(done: 0, total: 0)
            defer { preparing = nil }
            created = try await snapshot(id, hours: hours, opens: opens, passphrase: passphrase)
        } else {
            created = try await c.shares {
                try $0.createLink(appUrl: app, fileId: id, expiresInHours: hours, maxOpens: opens, passphrase: passphrase)
            }
        }
        // Core's call cannot be stopped halfway: a cancelled link is taken back.
        if Task.isCancelled {
            let share = created.shareId
            try await Task { try await c.shares { shared ? try $0.revokeFolderLink(id: share) : try $0.revokeLink(id: share) } }.value
            throw CancellationError()
        }
        let item = FileItem(id: id, name: file.name, isFolder: file.isFolder, size: Int64(file.sizeBytes),
                            kind: file.isFolder ? .folder : FileKind(name: file.name, mime: file.mimeType), shared: true)
        marksChanged(id)
        // A folder link without shared folders is a bundle of files: it is not revoked or changed as a folder link.
        let bundle = file.isFolder && !shared
        return ShareLink(id: created.shareId, item: bundle ? nil : item, url: URL(string: created.link), created: Date(),
                         expires: options.expiresInHours.map { Date(timeIntervalSinceNow: TimeInterval($0) * 3600) },
                         maxOpens: options.maxOpens, hasPassphrase: passphrase != nil,
                         label: bundle ? "Shared files" : options.label,
                         role: shared ? options.role ?? .view : nil, maxBytes: shared ? options.maxBytes : nil, isBundle: bundle,
                         leftOut: Int(created.leftOut))
    }

    /// A file sent in by someone else is sealed under a key of its own, and an older one under another form of its id.
    /// Core would hand on the key derived from the id as it is now, and the other person could not open it. A folder's
    /// key opens its name.
    private func shareable(_ file: FileData) async throws {
        guard let key = c.vaultKey else { throw DriveError(kind: .locked, text: "Unlock Beebeeb Drive first.") }
        func opens(_ id: FileID, _ name: String) -> Bool {
            !name.hasPrefix("{") || (try? key.ownerFileKeyForName(fileId: id, nameEncrypted: name))?.convention == .string
        }
        guard file.isFolder else {
            if opens(file.id, file.nameEncrypted) { return }
            throw DriveError.unshareable
        }
        var shared: Set<FileID>?
        func check(_ id: FileID, _ name: String) async throws {
            if opens(id, name) { return }
            // Added by someone the folder is shared with: its key is in the folder already, and the server keeps that one.
            if shared == nil { shared = try await keys(of: file.id) }
            if shared?.contains(id) != true { throw DriveError.unshareable }
        }
        try await check(file.id, file.nameEncrypted)
        // Core leaves out what came through a file request, and counts it.
        var other = 0, requested = 0
        try await eachItem(in: file.id) { row in
            if row.isRequested {
                requested += 1
                return
            }
            other += 1
            try await check(row.id, row.nameEncrypted)
        }
        // Holds nothing but what came in through a file request: their senders keep the key of their files.
        // An empty folder keeps its share.
        if other == 0 && requested > 0 { throw DriveError.unshareable }
    }

    /// The files a shared folder already holds a key for; none when it is not shared.
    private func keys(of folder: FileID) async throws -> Set<FileID> {
        struct Row: Decodable { let fileId: String }
        struct Listing: Decodable { let keys: [Row]; let nextCursor: String? }
        var found: Set<FileID> = [], cursor: String?
        do {
            repeat {
                let page: Listing = try await c.json("GET", "/api/v1/shared-folders/\(folder)/keys?limit=1000\(cursor.map { "&cursor=\($0)" } ?? "")")
                found.formUnion(page.keys.map(\.fileId))
                cursor = page.nextCursor
            } while cursor?.isEmpty == false
        } catch let error as DriveError where error.kind == .notFound {}
        return found
    }

    private struct ListedFile: Decodable {
        let id: String
        let nameEncrypted: String
        let isFolder: Bool
        let isTrashed: Bool?
        let senderEphemeralPubkey: String?
        let wrappedContentKey: String?
        /// Came through a file request: its content has a key of its own, also after it got another name here.
        var isRequested: Bool { senderEphemeralPubkey?.isEmpty == false && wrappedContentKey?.isEmpty == false }
    }

    /// Everything in a folder and in the folders below it, as the server has it now.
    private func eachItem(in folder: FileID, _ run: (ListedFile) async throws -> Void) async throws {
        struct Listing: Decodable { let files: [ListedFile]; let nextCursor: String? }
        var plain = CharacterSet.alphanumerics
        plain.insert(charactersIn: "-._")
        var folders = [folder]
        while let parent = folders.popLast() {
            var cursor: String?
            repeat {
                try Task.checkCancellation()
                let after = cursor?.addingPercentEncoding(withAllowedCharacters: plain).map { "&cursor=\($0)" } ?? ""
                let page: Listing = try await c.json("GET", "/api/v1/files?parent_id=\(parent)&limit=500\(after)")
                for row in page.files where row.isTrashed != true {
                    if row.isFolder { folders.append(row.id) }
                    try await run(row)
                }
                cursor = page.nextCursor
            } while cursor?.isEmpty == false
        }
    }

    /// Why the server takes no share of this folder, when that is for where it is: core passes on only that it refused.
    private func misplaced(_ folder: FileData, _ error: Error) async -> DriveError? {
        guard let refused = error as? DriveError, refused.kind == .other, refused.code.isEmpty else { return nil }
        let above = await above(folder.id)
        if (above + [folder]).contains(where: { $0.systemRole == "backups_root" }) {
            return DriveError(kind: .refused, text: "Folders in Backups can't be shared. You can share a single file.")
        }
        let app = c.webApp
        let shared = try? await c.shares { shares in
            Set(try shares.sentInvites().filter { $0.isFolder && Self.live($0) }.map(\.itemId)
                + shares.folderLinks(appUrl: app, folderId: nil).filter { $0.state != .revoked }.map(\.itemId))
        }
        guard let others = shared?.subtracting([folder.id]) else { return nil }
        var nested = above.contains { others.contains($0.id) }
        for id in others where !nested { nested = await self.above(id).contains { $0.id == folder.id } }
        return nested ? DriveError(kind: .refused, text: "A folder inside or above this one is already shared. Stop sharing that one first.") : nil
    }

    /// The folders an item is in.
    private func above(_ id: FileID) async -> [FileData] {
        let files = FileCore.of(c)
        var chain: [FileData] = [], next = (try? await files.known(id))?.parentId
        while let parent = next, chain.count < 64, let folder = try? await files.known(parent) {
            chain.append(folder)
            next = folder.parentId
        }
        return chain
    }

    func folderSharing() async throws -> Bool { try await sharedFolders() }

    private func sharedFolders() async throws -> Bool {
        struct Flags: Decodable { let flags: [String: Bool] }
        let answer: Flags = try await c.json("GET", "/api/v1/feature-flags/evaluate")
        return answer.flags["shared_folders_v1"] == true
    }

    /// Where shared folders are off, a folder link is what the old app made: one bundle of the files in it now.
    private func snapshot(_ folder: FileID, hours: UInt32?, opens: UInt32?, passphrase: String?) async throws -> CreatedLinkData {
        guard let key = c.vaultKey else { throw DriveError(kind: .locked, text: "Unlock Beebeeb Drive first.") }
        var items: [BundleItemFfi] = [], leftOut: UInt32 = 0
        try await eachItem(in: folder) { row in
            if row.isFolder { return }
            if row.isRequested { return leftOut += 1 }
            guard items.count < 256 else {
                throw DriveError(kind: .refused, text: "A link covers up to 256 files. This folder has more.")
            }
            // A name from before names were sealed has no key convention to find.
            let found = row.nameEncrypted.hasPrefix("{")
                ? try? key.ownerFileKeyForName(fileId: row.id, nameEncrypted: row.nameEncrypted).key
                : try? key.deriveFileKey(fileId: Data(row.id.utf8))
            guard let fileKey = found else { throw DriveError.unshareable }
            items.append(BundleItemFfi(fileId: row.id, position: UInt32(items.count), fileKey: fileKey))
        }
        guard !items.isEmpty else {
            if leftOut > 0 { throw DriveError.unshareable }
            throw DriveError(kind: .refused, text: "Nothing to share yet.")
        }
        let flow = try CreateLinkFlow.bundle(appUrl: c.webApp, items: items, masterKey: key, expiresInHours: hours,
                                             maxOpens: opens, passphrase: passphrase)
        var request = try flow.start()
        while true {
            try Task.checkCancellation()
            let answer = try await c.send(request)
            let step: LinkStepFfi
            do { step = try flow.onResponse(response: answer) } catch {
                if (200..<300).contains(answer.status) { throw error }
                throw DriveError(answer)
            }
            switch step {
            case let .send(next): request = next
            case let .created(shareId, link, display): return CreatedLinkData(shareId: shareId, link: link, display: display, leftOut: leftOut)
            }
        }
    }

    func setPaused(_ link: ShareLink, _ on: Bool) async throws {
        struct Body: Encodable { let paused: Bool }
        struct Answer: Decodable {}
        let _: Answer = try await c.json("PATCH", "/api/v1/shares/folder-links/\(link.id)", Body(paused: on))
    }

    func revoke(_ link: ShareLink) async throws {
        let id = link.id, isFolder = link.item?.isFolder == true
        try await c.shares { isFolder ? try $0.revokeFolderLink(id: id) : try $0.revokeLink(id: id) }
        if let item = link.item?.id { marksChanged(item) }
    }

    func invite(_ email: String, to id: FileID, _ role: FolderRole) async throws -> Int {
        try await notStopped(email)
        let store = try c.openStore()
        let file = try await c.core { try $0.files().get(id: id) }
        // A second invite would be a second access: who has one only gets the role that was chosen.
        let here = try await rows(email, id).filter(Self.live)
        if !here.isEmpty {
            if file.isFolder { try await give(role, here) }
            if here.contains(where: Self.through) { return 0 }
            if let claimed = here.first(where: { $0.state == .claimed })?.id {
                if !file.isFolder { try await shareable(file) }
                return try stored(try await c.shares {
                    try $0.answerInvite(store: store, inviteId: claimed, accept: true, itemId: id, email: email)
                }, email).leftOut
            } else if let waiting = here.first?.id {
                // Not answered yet: the email goes out again.
                struct Answer: Decodable {}
                let _: Answer = try await c.json("POST", "/api/v1/shares/invites/\(waiting)/resend")
            }
            return 0
        }
        try await shareable(file)
        let answer: InviteAnswer
        if file.isFolder {
            // Read now; unreadable stops the invite.
            let write = try await sharedFolders()
            let custody = FolderCustody.shared.memory()
            do {
                answer = try await c.shares {
                    try $0.createFolderInvite(store: store, folderId: id, email: email, sharedFoldersWrite: write,
                                              custodySeen: custody.seen, custodyUnreadable: custody.unreadable,
                                              custody: FolderCustody.shared)
                }
            } catch {
                if let limit = await inviteLimit(id, error) { throw limit }
                throw await misplaced(file, error) ?? error
            }
        } else {
            do { answer = try await c.shares { try $0.createInvite(store: store, fileId: id, email: email) } } catch {
                throw await inviteLimit(id, error) ?? error
            }
        }
        let invite = try stored(answer, email)
        marksChanged(id)
        if file.isFolder, role != .view {
            let level = Self.permission(role)
            try await c.shares { try $0.setInvitePermission(inviteId: invite.id, permission: level) }
        }
        return invite.leftOut
    }

    /// The server's own limits on invites, which waiting half a minute does not lift.
    private func inviteLimit(_ item: FileID, _ error: Error) async -> DriveError? {
        guard case .waitSeconds = (error as? DriveError)?.kind,
              let sent = try? await c.shares({ try $0.sentInvites() }) else { return nil }
        if sent.filter({ $0.itemId == item }).count >= 20 {
            return DriveError(kind: .refused, text: "This has the most invites it can have. Remove someone first.")
        }
        func since(_ seconds: Int64) -> Int { sent.filter { ($0.createdAt ?? 0) > Int64(Date().timeIntervalSince1970) - seconds }.count }
        if since(86_400) >= 200 { return DriveError(kind: .refused, text: "You've sent the most invites for one day. Try again tomorrow.") }
        if since(3600) >= 50 { return DriveError(kind: .refused, text: "You've sent the most invites for one hour. Try again in an hour.") }
        return nil
    }

    /// Read now: an answer that cannot be had stops what is being shared. It holds for the address too: someone whose
    /// access was removed is no contact any more.
    private func notStopped(_ email: String) async throws {
        let marks = try await marks()
        if stopped(marks, email, try await contact(email)?.userId) {
            throw DriveError(kind: .refused, code: "safety_stopped",
                             text: "Your safety numbers didn't match, so this person can't be invited until they do.")
        }
    }

    func answer(_ invite: Invite, _ accept: Bool) async throws {
        let store = try c.openStore()
        let id = invite.id
        // Approving hands over the key, as inviting does.
        if accept, !invite.incoming {
            try await notStopped(invite.email)
            if let item = invite.itemID, !invite.isFolder { try await shareable(try await c.core { try $0.files().get(id: item) }) }
        }
        let item = invite.itemID, email = invite.email
        _ = try stored(try await c.shares {
            try $0.answerInvite(store: store, inviteId: id, accept: accept, itemId: item, email: email)
        }, email)
    }

    func setRole(_ member: ShareMember, _ role: FolderRole) async throws {
        try await give(role, try await rows(member.email, member.folder))
    }

    /// Done only when every invite of this person on this item is gone.
    func remove(_ member: ShareMember) async throws {
        // An invite whose item is not known is taken back by itself.
        let ids = member.folder.isEmpty ? [member.id] : try await rows(member.email, member.folder).map(\.id)
        var failed: Error?
        for id in ids {
            do { try await c.shares { try $0.removeInvite(inviteId: id) } } catch { failed = failed ?? error }
        }
        marksChanged(member.folder)
        guard let failed else { return }
        // One that another device took away first is gone too.
        let left = try await c.shares { try $0.sentInvites() }.map(\.id)
        if ids.contains(where: left.contains) { throw failed }
    }

    func leave(_ shared: SharedWithMe) async throws {
        let answer = try await c.send(AuthHttpRequest(method: "POST", path: "/api/v1/shares/invites/\(shared.id)/leave",
                                                      bodyJson: nil, needsSession: true, confirmToken: nil))
        // 404: not mine, or left before. Done once the list read again no longer has it.
        if answer.status == 404 {
            let still = try await withMe(after: nil).items.contains { $0.id == shared.id }
            if still { throw DriveError(answer) }
            return
        }
        guard (200..<300).contains(answer.status) else { throw DriveError(answer) }
        // The list read again lets go of what was kept of it.
        Task { _ = try? await withMe(after: nil) }
    }

    func setExpiry(_ link: ShareLink, hours: Int?) async throws {
        // "never" has to be sent as null, not left out.
        let body = "{\"expires_in_hours\":\(hours.map(String.init) ?? "null")}"
        let answer = try await c.send(AuthHttpRequest(method: "PATCH", path: "/api/v1/shares/folder-links/\(link.id)",
                                                      bodyJson: body, needsSession: true, confirmToken: nil))
        guard (200..<300).contains(answer.status) else { throw DriveError(answer) }
    }

    // MARK: A person's key

    private static let matchKey = "safety_numbers"

    /// What the person said after comparing, per contact and per address, sealed under this account's key: the server keeps it
    /// and can neither read it nor write one.
    private func marks() async throws -> [String: String] {
        try await c.preference(Self.matchKey) as? [String: String] ?? [:]
    }

    /// The answer, the key it was said about, and in an address's answer whose key that is.
    private func said(_ marks: [String: String], _ about: String) -> (match: Bool, key: String, user: String?)? {
        // Only a sealed envelope counts: core reads anything else as a plain name.
        guard let sealed = marks[about], sealed.hasPrefix("{"), let key = c.vaultKey,
              let text = try? key.decryptName(fileId: about, nameEncrypted: sealed) else { return nil }
        let parts = text.split(separator: " ").map(String.init)
        return parts.count >= 2 ? (parts[0] == "match", parts[1], parts.count > 2 ? parts[2] : nil) : nil
    }

    private func stopped(_ marks: [String: String], _ email: String, _ user: String?) -> Bool {
        [normalizeEmail(raw: email), user].compactMap { $0 }.contains { said(marks, $0)?.match == false }
    }

    /// The person behind an address with their key now. The server names contacts only; someone who is none any more is
    /// asked for by the id kept with what was said about them.
    private func person(_ email: String) async throws -> Contact? {
        if let found = try await contact(email) { return found }
        guard let id = said(try await marks(), normalizeEmail(raw: email))?.user else { return nil }
        struct Answer: Decodable { let publicKey: String }
        do {
            let answer: Answer = try await c.json("GET", "/api/v1/auth/public-key/\(id)")
            return Contact(userId: id, x25519PublicKey: answer.publicKey, displayName: nil)
        } catch let error as DriveError where error.kind == .notFound { return nil }
    }

    /// The key of a person, and core's safety number for the two of us.
    private func number(_ person: Contact) async throws -> (shown: Shown, digits: String)? {
        guard let key = c.vaultKey, let own = c.userID,
              let peer = person.x25519PublicKey.flatMap({ Data(base64Encoded: $0) }) else { return nil }
        let id = person.userId
        let number = try await c.core { _ in
            try shareSafetyNumber(masterKey: key, ownUserId: own, peerUserId: id, peerPublicKey: peer)
        }
        return ((id, peer, number.peerFingerprint.base64EncodedString()), number.digits)
    }

    private static func groups(_ digits: String) -> [String] {
        let digits = digits.filter(\.isNumber)
        return stride(from: 0, to: digits.count, by: 5).map { String(digits.dropFirst($0).prefix(5)) }
    }

    func safetyNumber(_ email: String) async throws -> SafetyNumber {
        guard let person = try await person(email), let found = try await number(person) else {
            throw Self.noNumber
        }
        let address = normalizeEmail(raw: email)
        // The number of the account this address had before says nothing about the new key.
        if let new = warned[address], new != found.shown.key { throw Self.noNumber }
        let contact = try await contact(email) != nil
        let marks = try await marks()
        let answer = said(marks, person.userId), stopped = stopped(marks, email, person.userId)
        // A page that is gone does not change the number another one shows.
        try Task.checkCancellation()
        shown[address] = found.shown
        return SafetyNumber(groups: Self.groups(found.digits),
                            // "They match" holds only for the key it was said about.
                            compared: !stopped && answer?.match == true && answer?.key == found.shown.fingerprint, stopped: stopped,
                            contact: contact)
    }

    private static let noNumber = DriveError(
        kind: .notFound, text: "This person has no safety number yet. Ask them to share something with you first. Their number shows here after that.")

    private static let checkAgain = DriveError(kind: .refused, text: "Check this person's new number again.")

    /// About the key whose number was on the screen, not one asked for again.
    func setSafetyMatch(_ email: String, _ match: Bool) async throws {
        let address = normalizeEmail(raw: email)
        guard let seen = shown[address] else { throw Self.checkAgain }
        var all = try await marks()
        guard let key = c.vaultKey else { throw DriveError(kind: .locked, text: "Unlock Beebeeb Drive first.") }
        let answer = "\(match ? "match" : "differ") \(seen.fingerprint)"
        all[seen.id] = try key.encryptName(fileId: seen.id, filename: answer, mimeType: nil)
        all[address] = try key.encryptName(fileId: address, filename: "\(answer) \(seen.id)", mimeType: nil)
        try await c.setPreference(Self.matchKey, all)
    }

    func keyWarning(_ email: String, refused: Bool) async throws -> KeyWarning? {
        let address = normalizeEmail(raw: email)
        (warned[address], shown[address]) = (nil, nil)
        let person = try await contact(email)
        // The key core refused, also of someone who is no contact.
        if refused, let key = changed.removeValue(forKey: address) ?? senders[address] {
            warned[address] = key
            return KeyWarning(email: email, name: person?.displayName)
        }
        changed[address] = nil
        guard let person else { return nil }
        let store = try c.openStore()
        let id = person.userId
        let trust = try await c.core { try $0.contacts(store: store).observe(contactId: id, observedAt: Int64(Date().timeIntervalSince1970)) }
        guard trust == "key_changed" else { return nil }
        guard let key = person.x25519PublicKey.flatMap({ Data(base64Encoded: $0) }) else { throw Self.keyChanged }
        warned[address] = key
        return KeyWarning(email: email, name: person.displayName)
    }

    /// The key of the warning, and only when a number that was compared since is of that same key.
    func accept(_ warning: KeyWarning) async throws {
        let email = warning.email, address = normalizeEmail(raw: email)
        let seen = shown[address]?.key
        guard let key = warned[address] ?? seen, seen == nil || seen == key else { throw Self.checkAgain }
        let store = try c.openStore()
        try await c.core {
            try $0.contacts(store: store).acceptSender(email: email, publicKey: key, observedAt: Int64(Date().timeIntervalSince1970))
        }
    }

    private struct Contact: Decodable {
        let userId: String
        let x25519PublicKey: String?
        let displayName: String?
    }

    private func contact(_ email: String) async throws -> Contact? {
        struct Answer: Decodable { let contact: Contact? }
        var allowed = CharacterSet.alphanumerics
        allowed.insert(charactersIn: "-._")
        let query = normalizeEmail(raw: email).addingPercentEncoding(withAllowedCharacters: allowed) ?? ""
        let answer: Answer = try await c.json("GET", "/api/v1/contacts/resolve?query=\(query)")
        return answer.contact
    }

    // MARK: A link someone sent

    func webURL(_ token: String, _ secret: String?) -> URL {
        let base = URL(string: c.webApp)!.appending(path: "s/\(token)")
        guard let secret else { return base }
        return URL(string: "\(base.absoluteString)#key=\(secret)") ?? base
    }

    func openReceived(_ token: String, _ secret: String?, _ passphrase: String?) async throws -> ReceivedLink {
        let handle: ReceivedLinkHandle
        let data: ReceivedLinkData
        do {
            (handle, data) = try await c.core {
                let handle = try $0.receivedLink(token: token, secret: secret)
                return (handle, try handle.open(passphrase: passphrase))
            }
        } catch let error as DriveError where error.code == "wrong_password" {
            throw DriveError(kind: .needsPassword, text: "That passphrase isn't right.")
        }
        if data.state == .expired { throw DriveError(kind: .notFound, text: "This link has expired.") }
        if data.state != .active { throw DriveError(kind: .notFound, text: "This link is no longer available.") }
        if data.needsPassphrase, passphrase == nil {
            throw DriveError(kind: .needsPassword, text: "This link needs a passphrase.")
        }
        if data.isBundle {
            return ReceivedLink(token: token, name: "Shared files", size: 0, kind: .folder, expires: unixDate(data.expiresAt),
                                browserURL: webURL(token, secret))
        }
        guard let name = data.name else {
            throw DriveError(kind: .unreadable, text: "The key in this link is missing or wrong. Ask for the whole link.")
        }
        received[token] = handle
        return ReceivedLink(token: token, name: name, size: Int64(data.sizeBytes ?? 0),
                            kind: FileKind(name: name, mime: data.mimeType), expires: unixDate(data.expiresAt))
    }

    func save(_ link: ReceivedLink, to folder: FileID?, trail: [FileID]) async throws -> FileItem {
        _ = try c.openStore()
        let file: URL
        if let earlier = fetched[link.token] { file = earlier } else {
            file = try await fetch(link)
            fetched[link.token] = file
        }
        // The uploads take over a copy: after a lock or a lost connection the next try still has the file.
        let copies = file.deletingLastPathComponent().appending(path: UUID().uuidString, directoryHint: .isDirectory)
        defer { try? FileManager.default.removeItem(at: copies) }
        try FileManager.default.createDirectory(at: copies, withIntermediateDirectories: true)
        let copy = copies.appending(path: file.lastPathComponent)
        try FileManager.default.copyItem(at: file, to: copy)
        let item = try await c.upload(copy, in: folder, trail: trail)
        fetched[link.token] = nil
        try? FileManager.default.removeItem(at: file.deletingLastPathComponent())
        return item
    }

    private func fetch(_ link: ReceivedLink) async throws -> URL {
        guard let handle = received[link.token] else { throw DriveError(kind: .notFound, text: "Open the link again.") }
        let directory = Self.folder.appending(path: UUID().uuidString, directoryHint: .isDirectory)
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        _ = PlaintextStorageProtection.protect(Self.folder)
        let session = c.token
        do {
            // Saving can use up a one-time link: an account that may not upload is told first.
            try await c.transfers?.checkAllowed()
            let path = directory.path
            let file = try await c.core { _ in try handle.download(directory: path) }
            // Signed out meanwhile: nothing readable stays.
            guard let session, session == c.token else { throw DriveError.silent }
            return URL(filePath: file)
        } catch {
            try? FileManager.default.removeItem(at: directory)
            throw error
        }
    }

    // MARK: Rows

    private func stored(_ answer: InviteAnswer, _ email: String) throws -> (id: String, leftOut: Int) {
        switch answer {
        case let .stored(id, _, leftOut): return (id, Int(leftOut))
        case let .contactKeyChanged(_, key):
            changed[normalizeEmail(raw: email)] = key
            throw Self.keyChanged
        }
    }

    private static let keyChanged = DriveError(kind: .refused, code: "peer_key_changed", text: "This person's key changed. Nothing was shared.")

    private static func role(_ permission: String) -> FolderRole {
        permission == "read" ? .view : permission == "add" ? .add : .edit
    }

    private static func permission(_ role: FolderRole) -> String {
        switch role { case .view: "read"; case .add: "add"; case .edit: "write" }
    }

    private static func level(_ role: FolderRole) -> String {
        switch role { case .view: "view"; case .add: "add"; case .edit: "edit" }
    }

    private static func name(_ row: ShareInviteData) -> String { row.name ?? (row.isFolder ? "Shared folder" : "Encrypted item") }

    private static func invite(_ row: ShareInviteData, incoming: Bool, person: String?) -> Invite {
        let status: Invite.Status = switch row.state {
        case .pending: .pending
        case .claimed: .claimed
        case .approved, .active: .approved
        case .denied: .denied
        case .expired: .expired
        case .revoked: .revoked
        }
        return Invite(id: row.id, name: name(row), isFolder: row.isFolder, email: row.email,
                      incoming: incoming, status: status, created: unixDate(row.createdAt), expires: unixDate(row.expiresAt),
                      // What this account shared, it can open: By me needs it to list and remove the people.
                      itemID: incoming || row.itemId.isEmpty ? nil : row.itemId, personName: person)
    }

    private static func link(_ row: ShareLinkData, folderName: String?, viewOnly: Set<String>, limits: [String: FolderLimit]) -> ShareLink {
        let name = (row.isFolder ? folderName : row.name) ?? (row.isFolder ? "Shared folder" : row.isBundle ? "Shared files" : "Shared file")
        let item = FileItem(id: row.itemId, name: name, isFolder: row.isFolder, size: Int64(row.sizeBytes ?? 0),
                            kind: row.isFolder ? .folder : FileKind(name: name, mime: nil), shared: true)
        let state: ShareLink.State = row.state == .revoked ? .revoked : row.state == .expired ? .expired : .active
        // A bundle's row names only its first file: that name would say less is shared than is.
        return ShareLink(id: row.id, item: row.isBundle ? nil : item, url: row.url.flatMap { URL(string: $0) }, state: state,
                         created: unixDate(row.createdAt), expires: unixDate(row.expiresAt),
                         maxOpens: row.maxOpens.map { Int($0) }, opens: Int(row.openCount), hasPassphrase: row.hasPassphrase,
                         label: row.isBundle ? "Shared files" : row.label,
                         role: row.accessLevel.map { $0 == "add" ? .add : $0 == "edit" ? .edit : .view },
                         maxBytes: limits[row.id]?.capBytes, usedBytes: limits[row.id]?.capUsedBytes,
                         paused: row.paused, canDownload: !viewOnly.contains(row.id), isBundle: row.isBundle)
    }
}
