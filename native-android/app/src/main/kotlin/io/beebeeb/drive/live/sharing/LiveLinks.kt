package io.beebeeb.drive.live.sharing

import android.net.Uri
import io.beebeeb.drive.core.*
import io.beebeeb.drive.core.DriveError.Kind
import io.beebeeb.drive.live.LiveContext
import io.beebeeb.drive.live.files.FileCore
import io.beebeeb.drive.live.files.KindOf
import io.beebeeb.drive.live.toDriveError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import uniffi.beebeeb_uniffi.*
import java.time.Instant

/**
 * Links this account made, and what changes them. Keys are made and kept by core's flows: the master key handle is
 * read for the call that needs it, closed in the same block, and never kept. The secret part of a link (after `#`)
 * stays in memory only, in [ShareLink.url] or the result of [createLink].
 */
class LiveLinks(private val c: LiveContext) {
    private val core: FileCore = FileCore.of(c)
    private val preparingFlow = MutableStateFlow<LinkPreparing?>(null)
    val preparing: StateFlow<LinkPreparing?> = preparingFlow.asStateFlow()

    suspend fun byMe(@Suppress("UNUSED_PARAMETER") after: String?): Page<ShareLink> {
        val app = c.webApp
        val shared = c.sharedFolders()
        val rows = c.shares { shares ->
            shares.myLinks(app) + (if (shared) shares.folderLinks(app, null) else emptyList<ShareLinkData>())
        }
        val folders = HashMap<String, String>()
        for (id in rows.filter { it.isFolder }.map { it.itemId }.toSet()) {
            val name = try { core.current(id).name } catch (e: CancellationException) { throw e } catch (_: Throwable) { null }
            if (!name.isNullOrEmpty()) folders[id] = name
        }
        val views = c.viewOnlyLinks()
        val limits = if (shared) c.folderLimits() else emptyMap()
        val items = rows.map { linkRow(it, folders[it.itemId], views, limits) }
            .sortedByDescending { it.created ?: Instant.MIN }
        return Page(items = items, next = null)
    }

    suspend fun links(of: FileID): List<ShareLink> {
        val app = c.webApp
        val file = core.current(of)
        val shared = if (file.isFolder) c.sharedFolders() else false
        val rows = c.shares { shares ->
            if (!file.isFolder) shares.myLinks(app).filter { it.itemId == of && !it.isBundle }
            else if (shared) shares.folderLinks(app, of) else emptyList<ShareLinkData>()
        }
        val views = c.viewOnlyLinks()
        val limits = if (shared) c.folderLimits() else emptyMap()
        return rows.map { linkRow(it, file.name, views, limits) }
    }

    suspend fun createLink(id: FileID, options: LinkOptions): ShareLink {
        val app = c.webApp
        val file = core.current(id)
        // The web page does not honour "Can view" yet: better no link than one that offers a download.
        if (!file.isFolder && !options.canDownload) {
            throw DriveError(Kind.Refused, "A view-only link isn't available yet. Choose Can download to make a link.")
        }
        // Core trims a file link's password: one of only spaces would make a link without any.
        val passphrase = options.passphrase
        if (passphrase != null && passphrase.trim().length < 4) {
            throw DriveError(Kind.Refused, "The password needs at least 4 characters.")
        }
        val shared = if (file.isFolder) c.sharedFolders() else false
        if (file.isFolder && !shared && (options.role ?: FolderRole.View) != FolderRole.View) {
            throw DriveError(Kind.Refused, "A folder link can only be view only for now. Choose Can view.")
        }
        // Without shared folders the snapshot below looks at each file itself.
        if (!file.isFolder || shared) shareable(file)
        val hours = options.expiresInHours?.let {
            if (it <= 0) throw DriveError(Kind.Refused, "The end date isn't right.", "invalid_expiry")
            it.toUInt()
        }
        val opens = options.maxOpens?.let {
            if (it <= 0) throw DriveError(Kind.Refused, "The number of opens isn't right.", "invalid_opens")
            it.toUInt()
        }
        val cap = options.maxBytes?.let {
            if (it < 0) throw DriveError(Kind.Refused, "The storage limit isn't right.", "invalid_cap")
            it.toULong()
        }
        val job = currentCoroutineContext()[Job]
        // Core's call cannot be stopped halfway: a cancelled link is taken back below.
        val created: CreatedLinkData = withContext(NonCancellable) {
            if (shared) {
                preparingFlow.value = LinkPreparing(0, 0)
                try {
                    val store = c.storeOrLocked()
                    val custody = FolderCustody.of(c.app)
                    val memory = custody.memory()
                    try {
                        c.shares {
                            it.createFolderLink(
                                store, app, id, levelOf(options.role ?: FolderRole.View), options.label, hours, cap,
                                opens, passphrase, memory.seen, memory.unreadable, custody,
                            )
                        }
                    } catch (e: CancellationException) { throw e } catch (e: Throwable) {
                        val mapped = shareError(e)
                        throw misplaced(file, mapped) ?: mapped
                    }
                } finally { preparingFlow.value = null }
            } else if (file.isFolder) {
                preparingFlow.value = LinkPreparing(0, 0)
                try { snapshot(id, hours, opens, passphrase) } finally { preparingFlow.value = null }
            } else {
                c.shares { it.createLink(app, id, hours, opens, passphrase) }
            }
        }
        if (job != null && !job.isActive) {
            withContext(NonCancellable) {
                runCatching {
                    c.shares { shares ->
                        if (shared) shares.revokeFolderLink(created.shareId) else shares.revokeLink(created.shareId)
                    }
                }
            }
            throw CancellationException("cancelled")
        }
        val item = FileItem(
            id = id, name = file.name, isFolder = file.isFolder, size = file.sizeBytes.toLong(),
            kind = if (file.isFolder) FileKind.Folder else KindOf.of(file.name, file.mimeType), shared = true,
        )
        marksChanged(id)
        // A folder link without shared folders is a bundle of files: it is not revoked or changed as a folder link.
        val bundle = file.isFolder && !shared
        val now = Instant.now()
        return ShareLink(
            id = created.shareId,
            item = if (bundle) null else item,
            url = runCatching { Uri.parse(created.link) }.getOrNull(),
            state = ShareLink.State.Active,
            created = now,
            expires = options.expiresInHours?.let { now.plusSeconds(it * 3600L) },
            maxOpens = options.maxOpens,
            opens = 0,
            hasPassphrase = passphrase != null,
            label = if (bundle) "Shared files" else options.label,
            role = if (shared) options.role ?: FolderRole.View else null,
            maxBytes = if (shared) options.maxBytes else null,
            paused = false,
            canDownload = true,
            isBundle = bundle,
        )
    }

    suspend fun setPaused(link: ShareLink, on: Boolean) {
        c.http.json("PATCH", "/api/v1/shares/folder-links/${link.id}", JSONObject().put("paused", on))
    }

    suspend fun revoke(link: ShareLink) {
        val id = link.id
        val folder = link.item?.isFolder == true
        c.shares { shares -> if (folder) shares.revokeFolderLink(id) else shares.revokeLink(id) }
        link.item?.id?.let { marksChanged(it) }
    }

    /**
     * Changes a link's end date. The route is asked of the server; a server that does not have it answers 404 or 405
     * and the change is refused, so nothing is shown as done when the server did not do it.
     */
    suspend fun setExpiry(link: ShareLink, hours: Int?) {
        val folder = link.item?.isFolder == true && !link.isBundle
        val path = if (folder) "/api/v1/shares/folder-links/${link.id}" else "/api/v1/shares/${link.id}"
        val body = JSONObject().apply { put("expires_in_hours", hours ?: JSONObject.NULL) }
        val request = AuthHttpRequest(
            method = "PATCH", path = path, bodyJson = body.toString(), needsSession = true, confirmToken = null,
        )
        val answer = try { c.send(request) } catch (e: CancellationException) { throw e } catch (e: Throwable) { throw shareError(e) }
        val status = answer.status.toInt()
        if (status == 404 || status == 405) {
            throw DriveError(Kind.Refused, "Changing a link's end date isn't available yet.", "link_edit_unavailable")
        }
        if (status !in 200..299) throw shareError(answer.toDriveError())
    }

    suspend fun folderSharing(): Boolean = c.sharedFolders()

    // Keys

    /**
     * A file sent in by someone else is sealed under a key of its own, and an older one under another form of its id.
     * Core would hand on the key derived from the id as it is now, and the other person could not open it.
     */
    private suspend fun shareable(file: FileData) {
        val master = c.masterKeyOrLocked()
        try {
            if (!file.isFolder) {
                if (opens(master, file.id, file.nameEncrypted)) return
                throw DriveError(
                    Kind.Refused,
                    "Files someone else sent in and some older files can't be shared from this phone yet.",
                    "unshareable",
                )
            }
            var shared: Set<FileID>? = null
            eachFile(file.id) { row ->
                if (opens(master, row.id, row.nameEncrypted)) return@eachFile
                // Added by someone the folder is shared with: its key is in the folder already, and the server keeps it.
                if (shared == null) shared = keys(file.id)
                if (shared?.contains(row.id) != true) throw unshareable()
            }
        } finally { runCatching { master.close() } }
    }

    private fun opens(master: MasterKeyHandle, id: FileID, nameEncrypted: String): Boolean {
        if (!nameEncrypted.startsWith("{")) return true
        return try {
            val owner: OwnerFileKey = master.ownerFileKeyForName(id, nameEncrypted)
            try { owner.convention == OwnerKeyConvention.STRING } finally { runCatching { owner.destroy() } }
        } catch (e: CancellationException) { throw e } catch (_: Throwable) { false }
    }

    private fun unshareable(): DriveError = DriveError(
        Kind.Refused, "This folder has files that can't be shared yet, such as files received through a file request.", "unshareable",
    )

    /** The files a shared folder already holds a key for; none when it is not shared. */
    private suspend fun keys(folder: FileID): Set<FileID> {
        val found = HashSet<FileID>()
        var cursor: String? = null
        try {
            do {
                currentCoroutineContext().ensureActive()
                val after = if (cursor.isNullOrEmpty()) "" else "&cursor=" + Uri.encode(cursor, "-._")
                val answer = c.http.json("GET", "/api/v1/shared-folders/$folder/keys?limit=1000$after")
                val rows = answer.optJSONArray("keys") ?: JSONArray()
                for (i in 0 until rows.length()) {
                    rows.optJSONObject(i)?.textOf("file_id", "fileId")?.let { found += it }
                }
                cursor = answer.textOf("next_cursor", "nextCursor")
            } while (!cursor.isNullOrEmpty())
        } catch (e: CancellationException) { throw e } catch (e: Throwable) {
            val mapped = shareError(e)
            if (mapped.kind != Kind.NotFound) throw mapped
        }
        return found
    }

    private data class ListedFile(val id: String, val nameEncrypted: String)

    /** Every file in a folder and in the folders below it, as the server has them now. */
    private suspend fun eachFile(folder: FileID, run: suspend (ListedFile) -> Unit) {
        val folders = ArrayDeque<FileID>()
        folders.addLast(folder)
        while (folders.isNotEmpty()) {
            val parent = folders.removeLast()
            var cursor: String? = null
            do {
                currentCoroutineContext().ensureActive()
                val after = if (cursor.isNullOrEmpty()) "" else "&cursor=" + Uri.encode(cursor, "-._")
                val path = "/api/v1/files?parent_id=${Uri.encode(parent, "-._")}&limit=500$after"
                val answer = c.http.json("GET", path)
                val files = answer.optJSONArray("files") ?: JSONArray()
                for (i in 0 until files.length()) {
                    val row = files.optJSONObject(i) ?: continue
                    if (row.flagOf("is_trashed", "isTrashed") == true) continue
                    val id = row.textOf("id") ?: continue
                    if (row.flagOf("is_folder", "isFolder") == true) folders.addLast(id)
                    else run(ListedFile(id, row.textOf("name_encrypted", "nameEncrypted").orEmpty()))
                }
                cursor = answer.textOf("next_cursor", "nextCursor")
            } while (!cursor.isNullOrEmpty())
        }
    }

    /** Why the server takes no share of this folder, when that is for where it is: core passes on only that it refused. */
    private suspend fun misplaced(folder: FileData, error: DriveError): DriveError? {
        if (error.kind != Kind.Other || error.code.isNotEmpty()) return null
        val ancestors = above(folder.id)
        if ((ancestors + folder).any { it.systemRole == "backups_root" }) {
            return DriveError(
                Kind.Refused, "Folders in Backups can't be shared. You can share a single file.", "backups_root",
            )
        }
        val app = c.webApp
        val shared: Set<FileID>? = try {
            c.shares { shares ->
                val invites = shares.sentInvites().filter { it.isFolder && live(it) }.map { it.itemId }
                val links = shares.folderLinks(app, null).filter { it.state != LinkState.REVOKED }.map { it.itemId }
                (invites + links).toSet()
            }
        } catch (e: CancellationException) { throw e } catch (_: Throwable) { null }
        val others = shared?.minus(folder.id) ?: return null
        var nested = ancestors.any { it.id in others }
        if (!nested) {
            for (id in others) {
                if (above(id).any { it.id == folder.id }) {
                    nested = true
                    break
                }
            }
        }
        return if (nested) {
            DriveError(
                Kind.Refused, "A folder inside or above this one is already shared. Stop sharing that one first.", "folder_nested",
            )
        } else {
            null
        }
    }

    private fun live(row: ShareInviteData): Boolean = row.state == LinkState.APPROVED ||
        row.state == LinkState.ACTIVE || row.state == LinkState.PENDING || row.state == LinkState.CLAIMED

    /** The folders an item is in. */
    private suspend fun above(id: FileID): List<FileData> {
        val chain = mutableListOf<FileData>()
        var next = try { core.current(id).parentId } catch (e: CancellationException) { throw e } catch (_: Throwable) { null }
        while (next != null && chain.size < 64) {
            val folder = try { core.current(next) } catch (e: CancellationException) { throw e } catch (_: Throwable) { null } ?: break
            chain += folder
            next = folder.parentId
        }
        return chain
    }

    /**
     * Where shared folders are off, a folder link is what the old app made: one bundle of the files in it now.
     * The key handles stay inside core's create-link flow; the master key handle is closed after the flow is done.
     */
    private suspend fun snapshot(folder: FileID, hours: UInt?, opens: UInt?, passphrase: String?): CreatedLinkData {
        val master = c.masterKeyOrLocked()
        val items = mutableListOf<BundleItemFfi>()
        val owners = mutableListOf<OwnerFileKey>()
        try {
            eachFile(folder) { row ->
                if (items.size >= 256) {
                    throw DriveError(Kind.Refused, "A link covers up to 256 files. This folder has more.", "too_many_files")
                }
                // A name from before names were sealed has no key convention to find.
                val key: FileKeyHandle = if (row.nameEncrypted.startsWith("{")) {
                    val owner: OwnerFileKey = try {
                        master.ownerFileKeyForName(row.id, row.nameEncrypted)
                    } catch (e: CancellationException) { throw e } catch (_: Throwable) { throw unshareable() }
                    owners += owner
                    owner.key
                } else {
                    try {
                        master.deriveFileKey(row.id.toByteArray(Charsets.UTF_8))
                    } catch (e: CancellationException) { throw e } catch (_: Throwable) { throw unshareable() }
                }
                items += BundleItemFfi(row.id, items.size.toUInt(), key)
            }
            if (items.isEmpty()) throw DriveError(Kind.Refused, "Nothing to share yet.", "empty")
            return runBundle(master, items, hours, opens, passphrase)
        } finally {
            for (item in items) runCatching { item.destroy() }
            for (owner in owners) runCatching { owner.destroy() }
            runCatching { master.close() }
        }
    }

    private suspend fun runBundle(
        master: MasterKeyHandle, items: List<BundleItemFfi>, hours: UInt?, opens: UInt?, passphrase: String?,
    ): CreatedLinkData {
        val flow = try {
            CreateLinkFlow.bundle(c.webApp, items, master, hours, opens, passphrase)
        } catch (e: CancellationException) { throw e } catch (e: Throwable) { throw shareError(e) }
        try {
            var request = try {
                flow.start()
            } catch (e: CancellationException) { throw e } catch (e: Throwable) { throw shareError(e) }
            while (true) {
                currentCoroutineContext().ensureActive()
                val answer = c.send(request)
                val step = try {
                    flow.onResponse(answer)
                } catch (e: CancellationException) { throw e } catch (e: Throwable) {
                    if (answer.status.toInt() in 200..299) throw shareError(e)
                    throw shareError(answer.toDriveError())
                }
                when (step) {
                    is LinkStepFfi.Send -> request = step.request
                    is LinkStepFfi.Created -> return CreatedLinkData(step.shareId, step.link, step.display, 0u)
                }
            }
        } finally { runCatching { flow.close() } }
    }

    /** The share mark in the file lists, fetched without holding up the screen that made the change. */
    private fun marksChanged(@Suppress("UNUSED_PARAMETER") id: FileID) {
        core.announce()
        c.filesChanged()
    }
}
