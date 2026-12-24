import Foundation

@MainActor public protocol SharingService: AnyObject {
    func withMe(after: String?) async throws -> Page<SharedWithMe>
    func byMe(after: String?) async throws -> Page<ShareLink>
    func invites() async throws -> [Invite]
    /// Incoming: accept or decline. Sent and claimed: approve or decline; a folder can only be declined here.
    func answer(_ invite: Invite, _ accept: Bool) async throws
    /// The links of one file or folder.
    func links(of id: FileID) async throws -> [ShareLink]
    /// Set while a folder link is being prepared. Cancelling the task of `createLink` stops it.
    var preparing: LinkPreparing? { get }
    func createLink(_ id: FileID, _ options: LinkOptions) async throws -> ShareLink
    func setPaused(_ link: ShareLink, _ on: Bool) async throws
    func revoke(_ link: ShareLink) async throws
    /// Someone who has an invite on this item gets the role, not a second invite. Returns how many items in a folder were
    /// left out of it.
    func invite(_ email: String, to id: FileID, _ role: FolderRole) async throws -> Int
    func members(_ id: FileID) async throws -> [ShareMember]
    func setRole(_ member: ShareMember, _ role: FolderRole) async throws
    /// Takes away every invite of this person on the item; throws when one is left.
    func remove(_ member: ShareMember) async throws
    /// nil = all shared folders.
    func activity(_ folder: FileID?, after: String?) async throws -> Page<FolderEvent>
    /// Throws `.needsPassword` when the link wants a passphrase.
    func openReceived(_ token: String, _ secret: String?, _ passphrase: String?) async throws -> ReceivedLink
    /// `trail` as in `FilesService.newFolder`.
    func save(_ link: ReceivedLink, to folder: FileID?, trail: [FileID]) async throws -> FileItem
    /// The link on the web, for "open in the browser".
    func webURL(_ token: String, _ secret: String?) -> URL
    /// `refused`: something was just refused with the code `peer_key_changed`, for this person's key.
    func keyWarning(_ email: String, refused: Bool) async throws -> KeyWarning?
    func accept(_ warning: KeyWarning) async throws
    func safetyNumber(_ email: String) async throws -> SafetyNumber
    func setSafetyMatch(_ email: String, _ match: Bool) async throws
    /// Takes it off the With me list; the owner keeps it.
    func leave(_ shared: SharedWithMe) async throws
    /// Folder links only. nil = never.
    func setExpiry(_ link: ShareLink, hours: Int?) async throws
    /// false = this server has no shared folders: a folder's link is a snapshot (`createLink` makes it), with no
    /// invites, members or activity.
    func folderSharing() async throws -> Bool
}

@MainActor public protocol RequestsService: AnyObject {
    func list(after: String?) async throws -> Page<FileRequest>
    func create(_ options: RequestOptions) async throws -> FileRequest
    func link(_ request: FileRequest) async throws -> URL?
    func close(_ request: FileRequest) async throws
    /// Takes a closed or expired request off the list.
    func remove(_ request: FileRequest) async throws
}
