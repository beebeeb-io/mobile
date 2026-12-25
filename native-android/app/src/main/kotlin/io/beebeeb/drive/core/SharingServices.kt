package io.beebeeb.drive.core

import android.net.Uri
import kotlinx.coroutines.flow.StateFlow

/** Sharing: links, invites, members, activity and what others shared with this account. */
interface SharingService {
    suspend fun withMe(after: String?): Page<SharedWithMe>

    suspend fun byMe(after: String?): Page<ShareLink>

    suspend fun invites(): List<Invite>

    /** Incoming: accept or decline. Sent and claimed: approve or decline; a folder can only be declined here. */
    suspend fun answer(invite: Invite, accept: Boolean)

    /** The links of one file or folder. */
    suspend fun links(of: FileID): List<ShareLink>

    /** Set while a folder link is being prepared. Cancelling the task of [createLink] stops it. */
    val preparing: StateFlow<LinkPreparing?>

    suspend fun createLink(id: FileID, options: LinkOptions): ShareLink

    /**
     * One link for several files (DA-0403, DA-0602). A folder among them is refused; the caller disables Share when
     * one is chosen.
     */
    suspend fun createLink(ids: List<FileID>, options: LinkOptions): ShareLink {
        if (ids.size == 1) return createLink(ids.single(), options)
        throw DriveError(DriveError.Kind.Refused, "A link for several files isn't available yet.", "multi_not_supported")
    }

    suspend fun setPaused(link: ShareLink, on: Boolean)

    suspend fun revoke(link: ShareLink)

    /** Someone who has an invite on this item gets the role, not a second invite. */
    suspend fun invite(email: String, to: FileID, role: FolderRole)

    suspend fun members(id: FileID): List<ShareMember>

    suspend fun setRole(member: ShareMember, role: FolderRole)

    /** Takes away every invite of this person on the item; throws when one is left. */
    suspend fun remove(member: ShareMember)

    /** null = all shared folders. */
    suspend fun activity(folder: FileID?, after: String?): Page<FolderEvent>

    /** Throws `.NeedsPassword` when the link wants a passphrase. */
    suspend fun openReceived(token: String, secret: String?, passphrase: String?): ReceivedLink

    suspend fun save(link: ReceivedLink, to: FileID?): FileItem

    /** The link on the web, for "open in the browser". */
    fun webURL(token: String, secret: String?): Uri

    suspend fun keyWarning(email: String): KeyWarning?

    suspend fun accept(warning: KeyWarning)

    suspend fun safetyNumber(email: String): SafetyNumber

    suspend fun setSafetyMatch(email: String, match: Boolean)

    /** Takes it off the With me list; the owner keeps it. */
    suspend fun leave(shared: SharedWithMe)

    /** Folder links only. null = never. */
    suspend fun setExpiry(link: ShareLink, hours: Int?)

    /**
     * false = this server has no shared folders: a folder's link is a snapshot ([createLink] makes it), with no
     * invites, members or activity.
     */
    suspend fun folderSharing(): Boolean
}

/** File requests: ask for files from someone without giving them a folder. */
interface RequestsService {
    suspend fun list(after: String?): Page<FileRequest>

    suspend fun create(options: RequestOptions): FileRequest

    suspend fun link(request: FileRequest): Uri?

    suspend fun close(request: FileRequest)

    /** Takes a closed or expired request off the list. */
    suspend fun remove(request: FileRequest)
}
