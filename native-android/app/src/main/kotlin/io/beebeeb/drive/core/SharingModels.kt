package io.beebeeb.drive.core

import android.net.Uri
import java.time.Instant

enum class FolderRole { View, Add, Edit }

data class SharedWithMe(
    val id: String,
    val item: FileItem,
    val from: String,
    val date: Instant? = null,
    val role: FolderRole? = null,
    val expires: Instant? = null,
    /** The sender's name, where the service knows it. */
    val fromName: String? = null,
)

data class ShareLink(
    val id: String,
    val item: FileItem? = null,
    /** null = the link is not on this device. */
    val url: Uri?,
    val state: State = State.Active,
    val created: Instant? = null,
    val expires: Instant? = null,
    val maxOpens: Int? = null,
    val opens: Int = 0,
    val hasPassphrase: Boolean = false,
    /** The fields below are for folder links. */
    val label: String? = null,
    val role: FolderRole? = null,
    val maxBytes: Long? = null,
    val usedBytes: Long? = null,
    val paused: Boolean = false,
    /** File links: whether the person may download, not only look. */
    val canDownload: Boolean = true,
    /** A link to several files, or a folder's snapshot: `item` is only the first of them, or null. */
    val isBundle: Boolean = false,
) {
    enum class State { Active, Expired, Revoked }
}

data class LinkPreparing(val done: Int, val total: Int)

data class LinkOptions(
    val expiresInHours: Int? = null,
    val maxOpens: Int? = null,
    val passphrase: String? = null,
    /** Folders only. */
    val role: FolderRole? = null,
    /** Folders only. */
    val label: String? = null,
    /** Folders only: the storage limit. */
    val maxBytes: Long? = null,
    /** Files only: false = "Can view". */
    val canDownload: Boolean = true,
)

data class Invite(
    val id: String,
    val name: String,
    val isFolder: Boolean,
    /** The other person. */
    val email: String,
    val incoming: Boolean,
    val status: Status,
    val created: Instant? = null,
    val expires: Instant? = null,
    /** The shared file or folder, when this account can open it. */
    val itemID: FileID? = null,
    /** The other person's name, where the service knows it. */
    val personName: String? = null,
) {
    enum class Status { Pending, Claimed, Approved, Denied, Expired, Revoked }
}

data class ShareMember(
    val id: String,
    val folder: FileID,
    val email: String,
    val role: FolderRole,
    val isOwner: Boolean = false,
    val name: String? = null,
    /** Invited, not accepted yet. */
    val pending: Boolean = false,
    /** Pending, and accepted by the person: it waits for this account's approval. */
    val claimed: Boolean = false,
)

data class FolderEvent(
    val id: String,
    val kind: Kind,
    /** For `.Added` through a link: the link's label. */
    val who: String,
    val count: Int,
    val first: Instant,
    val last: Instant,
    /** The folder's name, set when the events are of all folders. */
    val folder: String? = null,
) {
    enum class Kind { Added, Renamed, Moved, Deleted }
}

data class ReceivedLink(
    val token: String,
    val name: String,
    val size: Long,
    val kind: FileKind,
    val expires: Instant? = null,
    /** Set when the link must be opened in the browser (a folder). */
    val browserURL: Uri? = null,
    /** The sender's e-mail address, when the link gives it. */
    val from: String? = null,
)

data class KeyWarning(
    val email: String,
    val now: String,
    val name: String? = null,
) {
    val id: String get() = email
}

data class FileRequest(
    val id: String,
    val title: String,
    val note: String? = null,
    val folder: FileID? = null,
    val maxFiles: Int,
    val maxBytes: Long? = null,
    val files: Int = 0,
    val bytes: Long = 0,
    val created: Instant? = null,
    val expires: Instant? = null,
    val closed: Boolean = false,
)

data class RequestOptions(
    val title: String,
    val note: String? = null,
    val folder: FileID? = null,
    val maxFiles: Int? = null,
    val maxBytes: Long? = null,
    val expiresInSeconds: Int? = null,
)

data class SafetyNumber(
    /** Twelve groups of five digits, the same on both people's devices. */
    val groups: List<String>,
    val compared: Boolean = false,
    /** "They don't match" was chosen: nothing new goes to this person. */
    val stopped: Boolean = false,
)
