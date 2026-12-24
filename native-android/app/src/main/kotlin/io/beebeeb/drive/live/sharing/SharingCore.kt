package io.beebeeb.drive.live.sharing

import android.app.Application
import android.content.Context
import android.net.Uri
import io.beebeeb.drive.core.*
import io.beebeeb.drive.core.DriveError.Kind
import io.beebeeb.drive.live.LiveContext
import io.beebeeb.drive.live.files.KindOf
import io.beebeeb.drive.live.toDriveError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import uniffi.beebeeb_uniffi.FolderCustodyCallback
import uniffi.beebeeb_uniffi.LinkState
import uniffi.beebeeb_uniffi.MasterKeyHandle
import uniffi.beebeeb_uniffi.ShareLinkData
import uniffi.beebeeb_uniffi.ShareServiceHandle
import uniffi.beebeeb_uniffi.StoreHandle
import java.io.File
import java.time.Instant
import java.util.UUID

/** The web origin a link opens: the local one in development, the matching app host, else the public app. */
internal val LiveContext.webApp: String
    get() {
        val host = try { java.net.URI(apiBase).host } catch (_: Throwable) { null } ?: ""
        if (host == "localhost" || host == "127.0.0.1") return "http://$host:5173"
        return if (host.startsWith("api.")) "https://app." + host.removePrefix("api.") else "https://app.beebeeb.io"
    }

/** The words this app gives to the sharing codes; the server's own message is not enough. */
private val SHARE_TEXTS: Map<String, String> = mapOf(
    "too_many_links" to "This folder has the most links it can have. Revoke one first.",
    "peer_key_changed" to "This person's key changed. Nothing was shared.",
    "sharing_paused" to "Sharing is paused on this account while we review it. Your files are unaffected.",
    "email_unverified" to "Verify your email address to share or receive files.",
    "plan_required" to "You need a plan for this.",
    "trial_sharing_unavailable" to "Sharing starts with a plan. Your trial keeps your files private.",
    "trial_share_limit_reached" to "A trial can hold 5 active share links. Revoke one, or choose a plan for more.",
    "account_lapsed" to "Your trial or plan has ended. Choose a plan to share.",
    "trial_ended" to "Your trial or plan has ended. Choose a plan to share.",
    "trial_cancelled_read_only" to "Your trial or plan has ended. Choose a plan to share.",
    "billing_read_only" to "An invoice is unpaid, so you can't share now. Update your payment method first.",
    "billing_suspended" to "An invoice is unpaid, so you can't share now. Update your payment method first.",
    "account_frozen" to "Your account is frozen. Unfreeze it to share.",
    "folder_too_large" to "This folder holds too much to share at once. Share a folder inside it instead.",
    "folder_needs_upgrade" to "The owner must convert this folder first.",
    "upgrade_required" to "The owner must convert this folder first.",
    "folder_approval" to "Approve this on the web.",
    "folder_keys_unavailable" to "This folder's keys are unavailable.",
    "folder_key_unverified" to "This folder's keys are unavailable.",
    "invalid_expiry" to "The end date isn't right.",
    "link_edit_unavailable" to "Changing a link's end date isn't available yet.",
)

/** Maps a refusal into the app's words, keeping what kind of refusal it was. */
internal fun shareError(error: Throwable): DriveError {
    if (error is CancellationException) throw error
    val mapped = if (error is DriveError) error else error.toDriveError()
    val text = SHARE_TEXTS[mapped.code] ?: return mapped
    return DriveError(mapped.kind, text, mapped.code)
}

/** A core call of the share service; a refusal says why. */
internal suspend fun <T> LiveContext.shares(work: suspend (ShareServiceHandle) -> T): T = try {
    core { work(client.shares()) }
} catch (e: CancellationException) { throw e } catch (e: Throwable) { throw shareError(e) }

/** The store of the open account, or the refusal a screen shows when the vault is not open. */
internal suspend fun LiveContext.storeOrLocked(): StoreHandle {
    store?.let { return it }
    return try { openStore() } catch (e: CancellationException) { throw e } catch (_: Throwable) {
        throw DriveError(Kind.Locked, "Unlock Beebeeb first.", "locked")
    }
}

/** The account's master key handle; the caller closes it in the same block. */
internal suspend fun LiveContext.masterKeyOrLocked(): MasterKeyHandle {
    val session = try { withContext(io) { account.session() } } catch (e: CancellationException) { throw e } catch (_: Throwable) { null }
    val key = try { session?.masterKey } catch (e: CancellationException) { throw e } catch (_: Throwable) { null }
    return key ?: throw DriveError(Kind.Locked, "Unlock Beebeeb first.", "locked")
}

/** Whether this server has shared folders on; the answer decides a live folder link or a snapshot. */
internal suspend fun LiveContext.sharedFolders(): Boolean {
    val answer = try { http.json("GET", "/api/v1/feature-flags/evaluate") } catch (e: CancellationException) { throw e } catch (e: Throwable) { throw shareError(e) }
    return answer.optJSONObject("flags")?.flagOf("shared_folders_v1") == true
}

/** The file links the server marks "Can view". Core's rows do not carry it. */
internal suspend fun LiveContext.viewOnlyLinks(): Set<String> = try {
    val rows = http.json("GET", "/api/v1/shares/mine").optJSONArray("shares") ?: JSONArray()
    val found = HashSet<String>()
    for (i in 0 until rows.length()) {
        val row = rows.optJSONObject(i) ?: continue
        if (row.textOf("access") == "view") row.textOf("id")?.let { found += it }
    }
    found
} catch (e: CancellationException) { throw e } catch (_: Throwable) { emptySet() }

internal data class FolderLimit(val id: String, val capBytes: Long?, val capUsedBytes: Long?)

/** The storage limits of the folder links and what is used of them. Core's rows do not carry these. */
internal suspend fun LiveContext.folderLimits(): Map<String, FolderLimit> = try {
    val rows = http.json("GET", "/api/v1/shares/folder-links").optJSONArray("links") ?: JSONArray()
    val found = HashMap<String, FolderLimit>()
    for (i in 0 until rows.length()) {
        val row = rows.optJSONObject(i) ?: continue
        val id = row.textOf("id") ?: continue
        found.putIfAbsent(id, FolderLimit(id, row.longOf("capBytes", "cap_bytes"), row.longOf("capUsedBytes", "cap_used_bytes")))
    }
    found
} catch (e: CancellationException) { throw e } catch (_: Throwable) { emptyMap() }

/** Core's row, as the screen draws it. The link's secret part stays in memory, in [ShareLink.url]. */
internal fun linkRow(
    row: ShareLinkData,
    folderName: String?,
    viewOnly: Set<String>,
    limits: Map<String, FolderLimit>,
): ShareLink {
    val name = (if (row.isFolder) folderName else row.name) ?: when {
        row.isFolder -> "Shared folder"
        row.isBundle -> "Shared files"
        else -> "Shared file"
    }
    val item = FileItem(
        id = row.itemId,
        name = name,
        isFolder = row.isFolder,
        size = (row.sizeBytes ?: 0uL).toLong(),
        kind = if (row.isFolder) FileKind.Folder else KindOf.of(name, null),
        shared = true,
    )
    val state = when (row.state) {
        LinkState.REVOKED -> ShareLink.State.Revoked
        LinkState.EXPIRED -> ShareLink.State.Expired
        else -> ShareLink.State.Active
    }
    val limit = limits[row.id]
    val url = row.url?.let { runCatching { Uri.parse(it) }.getOrNull() }
    return ShareLink(
        id = row.id,
        item = if (row.isBundle) null else item,
        url = url,
        state = state,
        created = unixDate(row.createdAt),
        expires = unixDate(row.expiresAt),
        maxOpens = row.maxOpens?.toInt(),
        opens = row.openCount.toInt(),
        hasPassphrase = row.hasPassphrase,
        label = if (row.isBundle) "Shared files" else row.label,
        role = row.accessLevel?.let { roleOfLevel(it) },
        maxBytes = limit?.capBytes,
        usedBytes = limit?.capUsedBytes,
        paused = row.paused,
        canDownload = !viewOnly.contains(row.id),
        isBundle = row.isBundle,
    )
}

internal fun unixDate(seconds: Long?): Instant? = seconds?.let { Instant.ofEpochSecond(it) }

internal fun roleOfPermission(permission: String): FolderRole = when (permission) {
    "read" -> FolderRole.View
    "add" -> FolderRole.Add
    else -> FolderRole.Edit
}

internal fun permissionOf(role: FolderRole): String = when (role) {
    FolderRole.View -> "read"
    FolderRole.Add -> "add"
    FolderRole.Edit -> "write"
}

internal fun levelOf(role: FolderRole): String = when (role) {
    FolderRole.View -> "view"
    FolderRole.Add -> "add"
    FolderRole.Edit -> "edit"
}

internal fun roleOfLevel(level: String): FolderRole = when (level) {
    "add" -> FolderRole.Add
    "edit" -> FolderRole.Edit
    else -> FolderRole.View
}

internal fun JSONObject.textOf(vararg keys: String): String? {
    for (key in keys) {
        if (!has(key) || isNull(key)) continue
        val value = optString(key, "")
        if (value.isNotEmpty()) return value
    }
    return null
}

internal fun JSONObject.flagOf(vararg keys: String): Boolean? {
    for (key in keys) if (has(key) && !isNull(key)) return optBoolean(key)
    return null
}

internal fun JSONObject.longOf(vararg keys: String): Long? {
    for (key in keys) {
        if (!has(key) || isNull(key)) continue
        val value = opt(key)
        if (value is Number) return value.toLong()
        value?.toString()?.toLongOrNull()?.let { return it }
    }
    return null
}

internal fun normalizeUuid(raw: String): String? = try {
    UUID.fromString(raw).toString().lowercase()
} catch (_: IllegalArgumentException) { null }

/**
 * The shared folders whose keys this phone has seen (core's custody memory): one set for the device, kept in the app's
 * private preferences, never removed by sign-out. `unreadable` means a set exists or existed that cannot be read;
 * that is not "never seen".
 */
internal class FolderCustody private constructor(app: Application) : FolderCustodyCallback {
    data class Memory(val seen: List<String>, val unreadable: Boolean)
    private val app = app.applicationContext
    private val lock = Any()
    private val prefs get() = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val marker get() = File(app.filesDir, MARKER)

    fun memory(): Memory = synchronized(lock) {
        val rows = readLocked() ?: return Memory(emptyList(), true)
        val seen = ArrayList<String>(rows.length())
        for (i in 0 until rows.length()) rows.optString(i, "").takeIf { it.isNotEmpty() }?.let { seen += it }
        Memory(seen, false)
    }

    override fun recordCustodySeen(folderId: String): Boolean = synchronized(lock) {
        val id = normalizeUuid(folderId) ?: return false
        val rows = readLocked() ?: return false
        val seen = LinkedHashSet<String>()
        for (i in 0 until rows.length()) rows.optString(i, "").takeIf { it.isNotEmpty() }?.let { seen += it }
        if (!seen.contains(id)) {
            seen += id
            val saved = prefs.edit().putInt(KEY_VERSION, 1).putString(KEY_FOLDERS, JSONArray(seen.sorted()).toString()).commit()
            if (!saved) return false
        }
        try { marker.writeBytes(ByteArray(0)) } catch (_: Throwable) { return false }
        true
    }

    private fun readLocked(): JSONArray? {
        val raw = prefs.getString(KEY_FOLDERS, null)
        if (raw == null) return if (marker.exists()) null else JSONArray()
        if (prefs.getInt(KEY_VERSION, 1) != 1) return null
        return try { JSONArray(raw) } catch (_: JSONException) { null }
    }

    companion object {
        private const val PREFS = "beebeeb_custody_seen"
        private const val KEY_VERSION = "v"
        private const val KEY_FOLDERS = "folders"
        private const val MARKER = "beebeeb_custody_seen.marker"
        @Volatile private var made: FolderCustody? = null
        fun of(app: Application): FolderCustody = made ?: synchronized(this) { made ?: FolderCustody(app).also { made = it } }
    }
}

/**
 * The sharing service the screens call. Links and received links are in [LiveLinks] and [ReceivedLinks]; the people,
 * invites and safety numbers are in [LivePeople].
 */
class LiveSharing(c: LiveContext) : SharingService {
    private val links = LiveLinks(c)
    private val received = ReceivedLinks(c)
    private val people = LivePeople(c)
    override val preparing: StateFlow<LinkPreparing?> = links.preparing
    override suspend fun byMe(after: String?): Page<ShareLink> = links.byMe(after)
    override suspend fun links(of: FileID): List<ShareLink> = links.links(of)
    override suspend fun createLink(id: FileID, options: LinkOptions): ShareLink = links.createLink(id, options)
    override suspend fun createLink(ids: List<FileID>, options: LinkOptions): ShareLink = links.createLink(ids, options)
    override suspend fun setPaused(link: ShareLink, on: Boolean) = links.setPaused(link, on)
    override suspend fun revoke(link: ShareLink) = links.revoke(link)
    override suspend fun setExpiry(link: ShareLink, hours: Int?) = links.setExpiry(link, hours)
    override suspend fun folderSharing(): Boolean = links.folderSharing()
    override fun webURL(token: String, secret: String?): Uri = received.webURL(token, secret)
    override suspend fun openReceived(token: String, secret: String?, passphrase: String?): ReceivedLink = received.openReceived(token, secret, passphrase)
    override suspend fun save(link: ReceivedLink, to: FileID?): FileItem = received.save(link, to)
    override suspend fun withMe(after: String?): Page<SharedWithMe> = people.withMe(after)
    override suspend fun invites(): List<Invite> = people.invites()
    override suspend fun answer(invite: Invite, accept: Boolean) = people.answer(invite, accept)
    override suspend fun invite(email: String, to: FileID, role: FolderRole) = people.invite(email, to, role)
    override suspend fun members(id: FileID): List<ShareMember> = people.members(id)
    override suspend fun setRole(member: ShareMember, role: FolderRole) = people.setRole(member, role)
    override suspend fun remove(member: ShareMember) = people.remove(member)
    override suspend fun activity(folder: FileID?, after: String?): Page<FolderEvent> = people.activity(folder, after)
    override suspend fun keyWarning(email: String): KeyWarning? = people.keyWarning(email)
    override suspend fun accept(warning: KeyWarning) = people.accept(warning)
    override suspend fun safetyNumber(email: String): SafetyNumber = people.safetyNumber(email)
    override suspend fun setSafetyMatch(email: String, match: Boolean) = people.setSafetyMatch(email, match)
    override suspend fun leave(shared: SharedWithMe) = people.leave(shared)
}
