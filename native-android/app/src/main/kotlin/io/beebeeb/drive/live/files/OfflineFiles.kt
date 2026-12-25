package io.beebeeb.drive.live.files

import android.content.Context
import io.beebeeb.drive.BuildConfig
import io.beebeeb.drive.core.DriveError
import io.beebeeb.drive.core.DriveError.Kind
import io.beebeeb.drive.core.FileID
import io.beebeeb.drive.core.FileItem
import io.beebeeb.drive.core.OfflineState
import io.beebeeb.drive.live.DriveErrors
import io.beebeeb.drive.live.DriveLive
import io.beebeeb.drive.live.LiveContext
import io.beebeeb.drive.live.toDriveError
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import uniffi.beebeeb_uniffi.FileData
import uniffi.beebeeb_uniffi.FileSortKind
import uniffi.beebeeb_uniffi.SearchFilterKind

/**
 * Files the person keeps offline. Each lies in `offline/<id>` sealed exactly as it came from the server; nothing here
 * opens it — [openCurrentCopy] asks `DownloadServiceHandle.openSealedFile` to write a readable copy, and that is the
 * only door. Folders kept offline hold the set of files under them at the time they were kept.
 *
 * State per file is [OfflineState]; [FileCore.offlineOf] is wired to it so rows show it.
 */
internal class OfflineFiles(
    private val c: LiveContext,
    private val core: FileCore,
) {
    private data class Kept(
        val id: FileID,
        val name: String,
        val savedAt: Long,
        val size: Long,
        val chunkCount: UInt,
        val chunkSize: ULong?,
        val nameEncrypted: String?,
        val version: Int?,
    )

    private val lock = Any()
    private val entries = LinkedHashMap<FileID, Kept>()
    private val folders = LinkedHashSet<FileID>()
    private val members = HashMap<FileID, LinkedHashSet<FileID>>()

    private val _queue = MutableStateFlow<List<FileID>>(emptyList())
    private val _progress = MutableStateFlow<Map<FileID, Double>>(emptyMap())
    private val _failed = MutableStateFlow<Set<FileID>>(emptySet())
    val queue: StateFlow<List<FileID>> = _queue.asStateFlow()
    val progress: StateFlow<Map<FileID, Double>> = _progress.asStateFlow()
    val failed: StateFlow<Set<FileID>> = _failed.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile
    private var drainJob: Job? = null

    private val prefs by lazy { c.app.getSharedPreferences(PREFS, Context.MODE_PRIVATE) }

    init {
        load()
        core.offlineOf = { id -> stateOf(id) }
        c.onSignOut(SIGN_OUT, needsServer = false) {
            try {
                clear()
                true
            } catch (_: Throwable) {
                false
            }
        }
        c.onRevoked { clear() }
        c.onClose { stopDrain() }
        c.onOpen { scope.launch { runCatching { reconcile() } } }
        core.afterPull = { back ->
            if (back) {
                val again = synchronized(lock) { _failed.value.toList() }
                if (again.isNotEmpty()) enqueue(again)
            }
            reconcile()
        }
    }

    // MARK: State shown in rows

    fun stateOf(id: FileID): OfflineState = synchronized(lock) {
        val kept = entries[id]
        val queued = _queue.value
        val failedNow = _failed.value
        when {
            id in failedNow -> OfflineState.Failed
            queued.contains(id) -> {
                val first = queued.firstOrNull() == id
                if (first) OfflineState.Loading(_progress.value[id] ?: 0.0) else OfflineState.Queued
            }
            id in folders -> folderState(id, queued, failedNow)
            kept != null -> if (hasBlob(id)) OfflineState.Ready else OfflineState.Queued
            else -> OfflineState.No
        }
    }

    private fun folderState(id: FileID, queued: List<FileID>, failedNow: Set<FileID>): OfflineState {
        val ids = members[id] ?: return OfflineState.Queued
        if (ids.any { it in failedNow }) return OfflineState.Failed
        if (ids.any { it in queued }) return OfflineState.Queued
        val pending = ids.any { member ->
            val kept = entries[member]
            kept == null || kept.version == null || !hasBlob(member)
        }
        return if (pending) OfflineState.Queued else OfflineState.Ready
    }

    fun knows(id: FileID): Boolean = synchronized(lock) { id in entries || id in folders }

    // MARK: Keep and drop

    suspend fun setOffline(id: FileID, on: Boolean) {
        if (!on) {
            val drop: List<FileID>
            synchronized(lock) {
                val held = members[id].orEmpty().toList()
                drop = (listOf(id) + held + unpinFoldersLocked(id))
            }
            dropOffline(drop)
            return
        }
        val data = core.current(id)
        if (!data.isFolder) {
            keepOffline(listOf(core.item(data)))
            return
        }
        val files = filesUnder(id)
        synchronized(lock) {
            folders += id
            members[id] = LinkedHashSet(files.map { it.id })
            persistLocked()
        }
        keepOffline(files)
        core.announce()
    }

    suspend fun keepOffline(items: List<FileItem>) {
        if (items.isEmpty()) return
        val fetch = mutableListOf<FileID>()
        val now = System.currentTimeMillis()
        synchronized(lock) {
            var added = false
            for (item in items) {
                if (item.isFolder) continue
                val old = entries[item.id]
                if (old == null) {
                    entries[item.id] = Kept(item.id, item.name, now, item.size, 0u, null, null, null)
                    added = true
                }
                if (!hasBlob(item.id) || old?.version == null || item.id in _failed.value) fetch += item.id
            }
            if (added) persistLocked()
        }
        if (fetch.isNotEmpty()) enqueue(fetch)
        core.announce()
    }

    fun dropOffline(ids: List<FileID>) {
        if (ids.isEmpty()) return
        synchronized(lock) {
            var changed = false
            for (id in ids) {
                entries.remove(id)?.let { changed = true }
                folders.remove(id)
                members.remove(id)
                for (set in members.values) set.remove(id)
                blobDir(id).deleteRecursively()
                changed = true
            }
            if (changed) {
                _failed.value = _failed.value - ids.toSet()
                _queue.value = _queue.value.filterNot { it in ids }
                _progress.value = _progress.value - ids.toSet()
                persistLocked()
            }
        }
        core.announce()
    }

    private fun unpinFoldersLocked(id: FileID): List<FileID> {
        val dropped = mutableListOf<FileID>()
        val holders = folders.filter { id in members[it].orEmpty() }
        if (id in holders) return emptyList()
        for (folder in holders) {
            folders.remove(folder)
            members.remove(folder)
            entries.remove(folder)
            dropped += folder
        }
        return dropped
    }

    fun clear() {
        stopDrain()
        synchronized(lock) {
            entries.clear()
            folders.clear()
            members.clear()
            _queue.value = emptyList()
            _progress.value = emptyMap()
            _failed.value = emptySet()
            prefs.edit().clear().apply()
        }
        runCatching { offlineRoot().deleteRecursively() }
        core.announce()
    }

    // MARK: Reading a kept copy

    /** The row kept for [id] when nothing newer is known, or null when no copy is kept with content. */
    fun keptItem(id: FileID): FileItem? {
        val entry = synchronized(lock) { entries[id] } ?: return null
        if (!hasBlob(id)) return null
        return FileItem(
            id = id,
            name = entry.name,
            isFolder = false,
            size = entry.size,
            modified = Instant.ofEpochMilli(entry.savedAt),
            kind = KindOf.of(entry.name, null),
            pinned = LiveDefaults.of(c.app).isPinned(id),
            locked = LiveDefaults.of(c.app).isLocked(id),
            offline = stateOf(id),
        )
    }

    /** Writes a readable copy of the kept sealed copy of [id] to [destination]; false when none is kept or it fails. */
    suspend fun openKeptCopy(id: FileID, destination: File): Boolean {
        val kept = synchronized(lock) {
            val entry = entries[id] ?: return false
            if (!hasBlob(id)) return false
            entry
        }
        val blob = blobOf(id)
        val chunkSize = kept.chunkSize ?: DEFAULT_CHUNK
        return try {
            val h = core.handles()
            c.core {
                h.downloads.openSealedFile(
                    fileId = id,
                    nameEncrypted = kept.nameEncrypted,
                    chunkSizeBytes = chunkSize,
                    sealedPath = blob.path,
                    outputPath = destination.path,
                    expectedSize = kept.size.toULong(),
                    sharedWithMe = false,
                )
            }
            destination.isFile
        } catch (e: CancellationException) {
            destination.delete()
            throw e
        } catch (_: Throwable) {
            destination.delete()
            false
        }
    }


    /** Writes a readable copy of [id] when the kept sealed copy is the current version; false otherwise. */
    suspend fun openCurrentCopy(id: FileID, data: uniffi.beebeeb_uniffi.FileData, destination: File): Boolean {
        val kept = synchronized(lock) {
            val entry = entries[id] ?: return false
            if (entry.version == null || entry.version != (data.versionNumber ?: 1)) return false
            if (!blobOf(id).isFile) return false
            entry
        }
        val blob = blobOf(id)
        val chunkSize = kept.chunkSize ?: DEFAULT_CHUNK
        return try {
            val h = core.handles()
            c.core {
                h.downloads.openSealedFile(
                    fileId = id,
                    nameEncrypted = kept.nameEncrypted ?: data.nameEncrypted,
                    chunkSizeBytes = chunkSize,
                    sealedPath = blob.path,
                    outputPath = destination.path,
                    expectedSize = data.sizeBytes,
                    sharedWithMe = false,
                )
            }
            destination.isFile
        } catch (e: CancellationException) {
            destination.delete()
            throw e
        } catch (_: Throwable) {
            destination.delete()
            false
        }
    }

    suspend fun offlineItems(): List<FileItem> {
        val inside = core.inLockedFolders()
        val kept: List<Pair<FileID, Kept?>>
        synchronized(lock) {
            val inFolders = members.values.flatten().toHashSet()
            val ids = LinkedHashSet<FileID>()
            ids += folders
            ids += entries.keys
            kept = ids.filter { it !in inside && (it in folders || it !in inFolders) }.map { id -> id to entries[id] }
        }
        return kept.mapNotNull { (id, entry) ->
            val data = try {
                core.current(id)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                null
            }
            if (data != null) {
                if (id in folders && !data.isFolder) return@mapNotNull null
                if (data.isTrashed) return@mapNotNull null
                val item = core.item(data)
                item.copy(offline = stateOf(id))
            } else if (entry != null) {
                FileItem(
                    id = id,
                    name = entry.name,
                    isFolder = false,
                    size = entry.size,
                    modified = Instant.ofEpochMilli(entry.savedAt),
                    kind = KindOf.of(entry.name, null),
                    pinned = LiveDefaults.of(c.app).isPinned(id),
                    locked = LiveDefaults.of(c.app).isLocked(id),
                    offline = stateOf(id),
                )
            } else {
                null
            }
        }.sortedBy { it.name.lowercase() }
    }

    // MARK: Fetching

    private suspend fun enqueue(ids: List<FileID>) {
        synchronized(lock) {
            val added = ids.filterNot { it in _queue.value }
            if (added.isEmpty()) return
            _failed.value = _failed.value - added.toSet()
            _queue.value = _queue.value + added
        }
        startDrain()
    }

    private fun startDrain() {
        if (drainJob?.isActive == true) return
        drainJob = scope.launch { drain() }
    }

    private fun stopDrain() {
        drainJob?.cancel()
        drainJob = null
        synchronized(lock) {
            _queue.value = emptyList()
            _progress.value = emptyMap()
        }
    }

    private suspend fun drain() {
        while (currentCoroutineContext().isActive) {
            val id = synchronized(lock) { _queue.value.firstOrNull() } ?: break
            try {
                download(id)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                synchronized(lock) { _failed.value = _failed.value + id }
            } finally {
                val stillKept = synchronized(lock) {
                    _queue.value = _queue.value.filterNot { it == id }
                    _progress.value = _progress.value - id
                    id in entries || id in folders
                }
                if (stillKept) core.announce()
            }
        }
        synchronized(lock) { if (_queue.value.isEmpty()) drainJob = null }
        if (synchronized(lock) { _queue.value.isNotEmpty() }) startDrain()
    }

    private suspend fun download(id: FileID) {
        val data = core.get(id)
        val number = data.versionNumber ?: 1
        synchronized(lock) {
            if (id !in entries) return
            val old = entries[id]!!
            if (old.version == number && hasBlob(id)) {
                entries[id] = old.copy(
                    name = data.name,
                    size = data.sizeBytes.toLong(),
                    chunkCount = data.chunkCount ?: old.chunkCount,
                    chunkSize = data.chunkSizeBytes ?: old.chunkSize,
                    nameEncrypted = data.nameEncrypted,
                )
                persistLocked()
                return
            }
        }
        val chunkSize = data.chunkSizeBytes
            ?: throw DriveError(Kind.Unreadable, "This file cannot be read.", "unreadable")
        val chunkCount = data.chunkCount
            ?: throw DriveError(Kind.Unreadable, "This file cannot be read.", "unreadable")
        val dir = blobDir(id).also { it.mkdirs() }
        val part = File(dir, "$id.partial")
        try {
            sealedGet(c, "/api/v1/files/$id/download", part) { read, total ->
                val whole = (total ?: data.sizeBytes.toLong()).coerceAtLeast(1L).toDouble()
                _progress.value = _progress.value + (id to (read.toDouble() / whole).coerceIn(0.0, 1.0))
            }
            currentCoroutineContext().ensureActive()
            if (synchronized(lock) { id !in entries }) return
            if (part.length() <= 0L) throw DriveError(Kind.Unreadable, "This file couldn't be fetched. Try again.", "unreadable")
            val h = core.handles()
            c.core {
                h.downloads.openSealedFile(
                    fileId = id,
                    nameEncrypted = data.nameEncrypted,
                    chunkSizeBytes = chunkSize,
                    sealedPath = part.path,
                    outputPath = null,
                    expectedSize = data.sizeBytes,
                    sharedWithMe = false,
                )
            }
            val blob = blobOf(id)
            blob.delete()
            if (!part.renameTo(blob)) {
                part.copyTo(blob, overwrite = true)
                part.delete()
            }
            synchronized(lock) {
                if (id in entries) {
                    entries[id] = Kept(
                        id = id,
                        name = data.name,
                        savedAt = System.currentTimeMillis(),
                        size = data.sizeBytes.toLong(),
                        chunkCount = chunkCount,
                        chunkSize = chunkSize,
                        nameEncrypted = data.nameEncrypted,
                        version = number,
                    )
                    persistLocked()
                }
            }
        } catch (e: Throwable) {
            part.delete()
            throw e
        }
    }

    // MARK: Reconcile with the account at start

    /** Every live item of the store on this phone, by id. */
    private suspend fun everything(): Map<FileID, FileData> {
        val h = core.handles()
        val live = HashMap<FileID, FileData>()
        var after: String? = null
        do {
            val from = after
            after = c.core {
                val page = c.client.files().searchPage(h.store, "", SearchFilterKind.ALL, from, 500u)
                try {
                    for (d in page.records()) live[d.id] = d
                    page.nextCursor()
                } finally {
                    page.close()
                }
            }
        } while (after != null)
        return live
    }

    private suspend fun reconcile() {
        if (!synchronized(lock) { entries.isNotEmpty() || folders.isNotEmpty() }) return
        val live = try { everything() } catch (e: CancellationException) { throw e } catch (_: Throwable) { return }
        val drop = mutableListOf<FileID>()
        for (id in synchronized(lock) { (entries.keys + folders).toList() }) if (id !in live && goneFromServer(id)) drop += id
        if (drop.isNotEmpty()) dropOffline(drop)
        val roots = synchronized(lock) { folders.toSet() }
        val inside = HashMap<FileID, MutableList<FileData>>()
        if (roots.isNotEmpty()) for (d in live.values) {
            if (d.isFolder || d.name == ".device.json") continue
            var p = d.parentId
            var steps = 0
            while (p != null && steps++ < 64) {
                if (p in roots) inside.getOrPut(p) { mutableListOf() }.add(d)
                p = live[p]?.parentId
            }
        }
        for (root in roots) {
            if (root !in live) continue
            val found = inside[root].orEmpty()
            val fresh = synchronized(lock) {
                if (root in folders) members[root] = LinkedHashSet(found.map { it.id })
                found.filter { it.id !in entries }
            }
            if (fresh.isNotEmpty()) keepOffline(fresh.map { core.item(it) })
        }
        val fetch = mutableListOf<FileID>()
        synchronized(lock) {
            for ((id, kept) in entries.toList()) {
                val item = live[id] ?: continue
                val current = item.versionNumber ?: 1
                if (kept.name != item.name || kept.version != current || !hasBlob(id)) {
                    fetch += id
                    if (kept.name != item.name) entries[id] = kept.copy(name = item.name)
                }
            }
            persistLocked()
        }
        if (fetch.isNotEmpty()) enqueue(fetch)
    }

    /** In Trash itself, in a folder that is in Trash, or not there any more. Anything unclear is not gone. */
    private suspend fun goneFromServer(id: FileID): Boolean {
        var current = id
        repeat(64) {
            val json = try {
                c.http.json("GET", "/api/v1/files/$current")
            } catch (e: CancellationException) {
                throw e
            } catch (e: DriveError) {
                return current == id && e.kind == Kind.NotFound
            } catch (_: Throwable) {
                return false
            }
            if (json.optBoolean("is_trashed", json.optBoolean("isTrashed", false))) return true
            current = (json.opt("parent_id") as? String)?.takeIf { it.isNotEmpty() } ?: return false
        }
        return false
    }

    private suspend fun filesUnder(folder: FileID): List<FileItem> {
        val out = mutableListOf<FileItem>()
        val seen = HashSet<FileID>()
        val queue = ArrayDeque<FileID>()
        queue += folder
        var steps = 0
        while (queue.isNotEmpty() && steps < MAX_STEPS) {
            val id = queue.removeFirst()
            if (!seen.add(id)) continue
            steps += 1
            var after: String? = null
            do {
                val raw = core.page(local = false) { files, _ -> files.listPage(id, false, after, FileCore.SERVER_PAGE) }
                for (item in core.itemsOf(raw)) {
                    if (item.name == ".device.json") continue
                    if (item.isFolder) {
                        if (item.id !in seen) queue += item.id
                    } else {
                        out += item
                    }
                }
                after = raw.next
            } while (after != null)
        }
        return out
    }

    // MARK: Disk and prefs

    private fun offlineRoot(): File = c.dir("offline")

    private fun blobDir(id: FileID): File = File(offlineRoot(), id)

    private fun blobOf(id: FileID): File = File(blobDir(id), id)

    private fun hasBlob(id: FileID): Boolean = blobOf(id).isFile && blobOf(id).length() > 0L

    private fun load() {
        val stored = prefs.getString(KEY_FILES, null) ?: return
        try {
            val root = JSONObject(stored)
            val files = root.optJSONObject("files") ?: JSONObject()
            for (id in files.keys()) {
                // Builds before this one wrote each entry as a text.
                val row = files.optJSONObject(id)
                    ?: files.optString(id).takeIf { it.isNotEmpty() }?.let { runCatching { JSONObject(it) }.getOrNull() }
                    ?: continue
                entries[id] = Kept(
                    id = id,
                    name = row.optString("name", "File"),
                    savedAt = row.optLong("savedAt", 0L),
                    size = row.optLong("size", 0L),
                    chunkCount = row.optLong("chunkCount", 0L).coerceAtLeast(0L).toUInt(),
                    chunkSize = row.optLong("chunkSize", 0L).takeIf { it > 0L }?.toULong(),
                    nameEncrypted = row.optString("nameEncrypted", "").ifEmpty { null },
                    version = if (row.has("version") && !row.isNull("version")) row.optInt("version") else null,
                )
            }
            val folderArray = root.optJSONArray("folders") ?: JSONArray()
            for (i in 0 until folderArray.length()) {
                val id = folderArray.optString(i, "")
                if (id.isNotEmpty()) folders += id
            }
            val memberObj = root.optJSONObject("members") ?: JSONObject()
            for (id in memberObj.keys()) {
                val arr = memberObj.optJSONArray(id) ?: continue
                val set = LinkedHashSet<FileID>()
                for (i in 0 until arr.length()) {
                    val member = arr.optString(i, "")
                    if (member.isNotEmpty()) set += member
                }
                members[id] = set
            }
        } catch (_: Exception) {
            // A damaged prefs blob starts clean; the files on disk are re-fetched when kept again.
            entries.clear()
            folders.clear()
            members.clear()
        }
    }

    private fun persistLocked() {
        val root = JSONObject()
        val files = JSONObject()
        for (kept in entries.values) {
            files.put(kept.id, JSONObject().apply {
                put("name", kept.name)
                put("savedAt", kept.savedAt)
                put("size", kept.size)
                put("chunkCount", kept.chunkCount.toLong())
                put("chunkSize", kept.chunkSize?.toLong() ?: 0L)
                put("nameEncrypted", kept.nameEncrypted ?: "")
                if (kept.version != null) put("version", kept.version) else put("version", JSONObject.NULL)
            })
        }
        root.put("files", files)
        root.put("folders", JSONArray(folders.toList()))
        val memberObj = JSONObject()
        for ((id, set) in members) memberObj.put(id, JSONArray(set.toList()))
        root.put("members", memberObj)
        prefs.edit().putString(KEY_FILES, root.toString()).apply()
    }

    companion object {
        private const val PREFS = "drive_offline"
        private const val KEY_FILES = "state"
        private const val SIGN_OUT = "offline files"
        private const val MAX_STEPS = 5000
        private val DEFAULT_CHUNK: ULong = 4UL * 1024UL * 1024UL

        /**
         * Gets a binary body from the API with the signed-in token, which lives only in this call. On a session
         * refusal it asks the context to refresh once and retries. [onProgress] gets bytes read and the total when
         * `Content-Length` tells it.
         */
        suspend fun sealedGet(
            c: LiveContext,
            path: String,
            destination: File,
            onProgress: ((Long, Long?) -> Unit)? = null,
        ) = withContext(kotlinx.coroutines.Dispatchers.IO) {
            destination.parentFile?.mkdirs()
            destination.delete()
            var attempt = 0
            while (true) {
                currentCoroutineContext().ensureActive()
                val token = tokenOf(c)
                val connection = (URL(c.apiBase + path).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 30_000
                    readTimeout = 120_000
                    instanceFollowRedirects = false
                    setRequestProperty("Authorization", "Bearer $token")
                    setRequestProperty("Accept", "*/*")
                    setRequestProperty("User-Agent", "${BuildConfig.APPLICATION_ID}/${BuildConfig.VERSION_NAME}")
                    setRequestProperty("X-Client-Name", FileCore.PRODUCT)
                    setRequestProperty("X-Client-Version", BuildConfig.VERSION_NAME)
                    setRequestProperty("X-App-Id", BuildConfig.APPLICATION_ID)
                }
                try {
                    val status = connection.responseCode
                    if (status in 200..299) {
                        val total = connection.contentLengthLong.takeIf { it >= 0L }
                        var read = 0L
                        connection.inputStream.use { input ->
                            FileOutputStream(destination).use { output ->
                                val buffer = ByteArray(64 * 1024)
                                while (true) {
                                    currentCoroutineContext().ensureActive()
                                    val n = input.read(buffer)
                                    if (n < 0) break
                                    output.write(buffer, 0, n)
                                    read += n
                                    onProgress?.invoke(read, total)
                                }
                            }
                        }
                        if (total != null && read != total) {
                            destination.delete()
                            throw DriveError(Kind.Unreachable, "The file stopped coming. Try again.", "unreachable")
                        }
                        return@withContext
                    }
                    val body = connection.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
                    val retryAfter = connection.getHeaderField("Retry-After")?.toIntOrNull()
                    if ((status == 401 || status == 403 || status == 409) && attempt == 0) {
                        c.refused(null)
                        attempt += 1
                        continue
                    }
                    val parsed = try {
                        JSONObject(body)
                    } catch (_: Exception) {
                        null
                    }
                    val code = parsed?.optString("code", parsed.optString("error", "")).orEmpty()
                    val message = parsed?.optString("message", "").orEmpty().ifEmpty { null }
                    throw DriveErrors.fromStatus(status, code, message, retryAfter)
                } catch (e: CancellationException) {
                    destination.delete()
                    throw e
                } catch (e: IOException) {
                    destination.delete()
                    throw DriveErrors.offline
                } finally {
                    connection.disconnect()
                }
            }
        }

        private suspend fun tokenOf(c: LiveContext): String {
            val session = try {
                withContext(c.io) { c.account.session() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                throw e.toDriveError()
            } ?: throw DriveError(Kind.SignedOut, "You've been signed out. Sign in again.", "session_expired")
            val token = session.token
            runCatching { session.masterKey.close() }
            return token
        }
    }
}
