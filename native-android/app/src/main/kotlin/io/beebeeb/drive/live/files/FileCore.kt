package io.beebeeb.drive.live.files

import android.os.Handler
import android.os.Looper
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ProcessLifecycleOwner
import io.beebeeb.drive.core.DriveError
import io.beebeeb.drive.core.DriveError.Kind
import io.beebeeb.drive.core.FileID
import io.beebeeb.drive.core.FileItem
import io.beebeeb.drive.core.FileKind
import io.beebeeb.drive.core.FirstLoad
import io.beebeeb.drive.core.OfflineState
import io.beebeeb.drive.core.Page
import io.beebeeb.drive.core.SyncState
import io.beebeeb.drive.live.LiveContext
import io.beebeeb.drive.live.photos.ThumbnailCodec
import io.beebeeb.drive.live.system.SettingsCodec
import io.beebeeb.drive.live.system.SettingsStore
import io.beebeeb.drive.live.toDriveError
import java.io.File
import java.io.IOException
import java.time.Instant
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import uniffi.beebeeb_uniffi.DeviceSettingsData
import uniffi.beebeeb_uniffi.DownloadServiceHandle
import uniffi.beebeeb_uniffi.EventStreamHandle
import uniffi.beebeeb_uniffi.FileData
import uniffi.beebeeb_uniffi.FilePageHandle
import uniffi.beebeeb_uniffi.FileServiceHandle
import uniffi.beebeeb_uniffi.FileSortKind
import uniffi.beebeeb_uniffi.SearchFilterKind
import uniffi.beebeeb_uniffi.StoreHandle
import uniffi.beebeeb_uniffi.SyncServiceHandle
import uniffi.beebeeb_uniffi.ThumbnailServiceHandle
import uniffi.beebeeb_uniffi.UploadServiceHandle

/**
 * What Files and its previews share: core's handles while the vault is open, the sync loop, rows and locks. Kotlin
 * form of the iPhone's `FileCore`.
 *
 * The store is core's local copy of the tree. The sync loop takes the whole list once when the vault opens
 * (`refreshSnapshot`), then `catchUp` (and `recoverGap` when that fails) at every `files` event and when the app
 * comes to the front. Nothing reads the whole drive into memory: every listing is one page at a time.
 */
class FileCore private constructor(internal val c: LiveContext) {
    /** Core's handles while the vault is open. One set per open; closed on lock. */
    class Handles(
        val store: StoreHandle,
        val downloads: DownloadServiceHandle,
        val uploads: UploadServiceHandle,
        val thumbnails: ThumbnailServiceHandle?,
        val sync: SyncServiceHandle,
        val events: EventStreamHandle,
    )

    /** One page read from core plus the cursor after it. */
    class RawPage(val records: List<FileData>, val next: String?)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val pullLock = Mutex()

    private val syncStateFlow = MutableStateFlow<SyncState>(SyncState.Idle(null))
    val syncState: StateFlow<SyncState> = syncStateFlow.asStateFlow()

    /** Non-null while the first whole-list walk runs. Core gives no total, so [FirstLoad.total] stays 0. */
    private val firstLoadFlow = MutableStateFlow<FirstLoad?>(null)
    val firstLoad: StateFlow<FirstLoad?> = firstLoadFlow.asStateFlow()

    private val progressFlow = MutableStateFlow<Map<FileID, Double>>(emptyMap())
    val progress: StateFlow<Map<FileID, Double>> = progressFlow.asStateFlow()

    private val queueFlow = MutableStateFlow<List<FileID>>(emptyList())
    val queue: StateFlow<List<FileID>> = queueFlow.asStateFlow()

    private val failedFlow = MutableStateFlow<Set<FileID>>(emptySet())
    val failed: StateFlow<Set<FileID>> = failedFlow.asStateFlow()

    private val changesFlow = MutableSharedFlow<FileID?>(extraBufferCapacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /** Folders that changed (null = My files). */
    val changes: SharedFlow<FileID?> = changesFlow.asSharedFlow()

    /** Every item read, by id: names, sealed names and parents without another call. */
    private val seen = Collections.synchronizedMap(LinkedHashMap<FileID, FileData>())
    private val remembered = Collections.synchronizedSet(HashSet<FileID?>())
    private val unlocked = Collections.synchronizedSet(HashSet<FileID>())
    /** Folders whose rows a screen asked for since the unlock; [announce] names them all. */
    private val listed = Collections.synchronizedSet(LinkedHashSet<FileID?>().apply { add(null) })
    /** What the server last said of each file, while core's cache of opened files lasts: sealed name to version. */
    private val served = Collections.synchronizedMap(HashMap<FileID, Pair<String, Int>>())
    /** Writes core confirmed while the whole list was still being read: the store has them only after that. */
    private val ahead = Collections.synchronizedMap(HashMap<FileID, Ahead>())
    private var aheadCount = 0
    /** Folders' item counts, known only once counted from a whole page. */
    private val itemCounts = Collections.synchronizedMap(HashMap<FileID, Int>())

    @Volatile
    private var opened: Handles? = null
    private val handlesLock = Mutex()
    @Volatile
    private var snapshotJob: Job? = null
    @Volatile
    private var loopJob: Job? = null
    @Volatile
    private var snapshotFailed = false
    @Volatile
    private var snapshotError: DriveError? = null
    private var sequence: Long? = null
    private val started = AtomicBoolean(false)

    /** What opens a locked item or folder. Set by the screen side (P19) with the kit's secure prompt. */
    @Volatile
    var askUnlock: (suspend (Set<FileID>) -> Boolean)? = null

    /** Where a file stands offline, when P19's OfflineFiles is wired. */
    @Volatile
    var offlineOf: ((FileID) -> OfflineState)? = null

    /** Kept files follow the store. [back]: the connection is back after it was gone. */
    @Volatile
    var afterPull: (suspend (back: Boolean) -> Unit)? = null

    private class Ahead(val order: Int, val data: FileData?, val arrived: Boolean)

    init {
        sweep(core = true)
        c.onOpen { start() }
        c.onClose {
            val keyGone = c.userId == null
            val open = opened
            stop()
            if (keyGone && open != null) emptyCache(open)
        }
        c.onFilesChanged {
            // A `files` event: catch up, then tell the screens.
            runCatching { pull() }
            announce()
        }
        c.onSignOut("offline files", needsServer = false) {
            try {
                clear()
                true
            } catch (_: Throwable) {
                false
            }
        }
        // Coming to the front catches up once; the loop then keeps going every 15 seconds.
        onMain {
            ProcessLifecycleOwner.get().lifecycle.addObserver(
                object : LifecycleEventObserver {
                    override fun onStateChanged(source: androidx.lifecycle.LifecycleOwner, event: Lifecycle.Event) {
                        if (event == Lifecycle.Event.ON_START && opened != null) {
                            scope.launch {
                                runCatching { pull() }
                                announce()
                            }
                        }
                    }
                },
            )
        }
    }

    private fun onMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else Handler(Looper.getMainLooper()).post(block)
    }

    // MARK: Core

    /** Core's handles while the vault is open. One set per open. */
    suspend fun handles(): Handles {
        opened?.let { return it }
        return handlesLock.withLock {
            opened ?: run {
                val user = c.userId
                val made = openHandles()
                // The account can have gone while they were opened: the next one never gets its handles.
                if (c.userId != user || c.store !== made.store) throw DriveError(Kind.Locked, "Unlock Beebeeb first.", "locked")
                made.also { opened = it }
            }
        }
    }

    private suspend fun openHandles(): Handles {
        val userId = c.userId ?: throw DriveError(Kind.Locked, "Unlock Beebeeb first.", "locked")
        val store = c.openStore()
        val cache = c.cacheDir(userId).absolutePath
        val staging = c.stagingDir(userId).absolutePath
        val limit = try {
            SettingsCodec.downloadLimitOf(SettingsStore.of(c.app).data.first()).toULong()
        } catch (_: IOException) {
            DOWNLOAD_LIMIT
        }
        return try {
            c.core {
                val client = c.client
                // Core refuses every upload until this phone's settings are saved.
                val local = client.settings(store)
                try {
                    local.saveLocal(
                        QUEUE_DEVICE, PRODUCT,
                        DeviceSettingsData(
                            cacheBytes = 200UL shl 20,
                            thumbnailBytes = 200UL shl 20,
                            wifiOnly = false,
                            uploadStagingBytes = 512UL shl 20,
                            versionHistoryEnabled = true,
                            versionHistoryDays = 30u.toUShort(),
                        ),
                    )
                } finally {
                    local.close()
                }
                Handles(
                    store = store,
                    downloads = client.downloads(store, File(cache, "core").apply { mkdirs() }.path, limit, "mobile_app"),
                    uploads = client.uploads(store, staging, QUEUE_DEVICE, PRODUCT),
                    thumbnails = runCatching {
                        client.thumbnails(store, ThumbnailCodec(), File(cache, "thumbs").path, THUMB_LIMIT, "android", QUEUE_DEVICE, PRODUCT)
                    }.getOrNull(),
                    sync = client.sync(c.storePath(userId), SyncDevice.id(c)),
                    // A stream of its own: LiveContext reads c.events, and an event reaches one reader per stream.
                    events = client.events(),
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            throw e.toDriveError()
        }
    }

    /** Tells core its reads can pause for the background. Call before the process may be suspended. */
    suspend fun prepareForSuspension() {
        val h = opened ?: return
        runCatching { c.core { h.store.prepareForSuspension() } }
    }

    // MARK: Open and close

    private fun start() {
        if (!started.compareAndSet(false, true)) return
        syncStateFlow.value = SyncState.Reading
        snapshotJob = startSnapshot()
        firstLoadFlow.value = FirstLoad(done = 0, total = 0, secondsLeft = null)
        loopJob = scope.launch {
            try {
                pull()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                syncStateFlow.value = SyncState.Reconnecting
                runCatching { remember(null) }
                announce()
            }
            while (isActive) {
                delay(15_000)
                if (isActive) runCatching { pull() }
            }
        }
    }

    /** The whole tree from the server, page by page in core. Until one has worked, every pull asks for it again. */
    private fun startSnapshot(): Job {
        snapshotFailed = false
        snapshotError = null
        return scope.launch {
            try {
                val h = handles()
                c.core { h.sync.refreshSnapshot() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                // Not thrown on: nobody waits for this job's answer, and Android would end the app. The next pull asks again.
                snapshotError = e.toDriveError()
                snapshotFailed = true
            }
        }
    }

    private fun stop() {
        started.set(false)
        loopJob?.cancel()
        loopJob = null
        snapshotJob?.cancel()
        snapshotJob = null
        snapshotFailed = false
        snapshotError = null
        opened = null
        synchronized(this) {
            seen.clear()
            remembered.clear()
            unlocked.clear()
            listed.clear()
            listed.add(null)
            served.clear()
            ahead.clear()
            aheadCount = 0
            itemCounts.clear()
        }
        progressFlow.value = emptyMap()
        queueFlow.value = emptyList()
        failedFlow.value = emptySet()
        sequence = null
        syncStateFlow.value = SyncState.Idle(null)
        firstLoadFlow.value = null
        sweep(core = false)
    }

    /**
     * Readable copies do not outlive their use: shared copies and opened files at every start and stop, and at a
     * start also core's cache and thumbnails (core fetches again what is gone).
     */
    private fun sweep(core: Boolean) {
        runCatching { File(c.app.cacheDir, "export").listFiles()?.forEach { it.deleteRecursively() } }
        val old = ArrayList<File>()
        for (user in File(c.app.filesDir, "drive").listFiles().orEmpty()) {
            val cache = File(user, "cache")
            runCatching { File(cache, "open").deleteRecursively() }
            if (!core) continue
            cache.listFiles()?.filterTo(old) { it.isFile }
            // Core's own folder since the repair of nr. 71.
            File(cache, "core").listFiles()?.filterTo(old) { it.isFile }
            File(cache, "thumbs").listFiles()?.filterTo(old) { it.isFile }
        }
        // The list is made now, so what is fetched from here on stays; the deleting itself does not hold up the start.
        if (old.isNotEmpty()) scope.launch(Dispatchers.IO) { for (f in old) runCatching { f.delete() } }
    }

    private fun clear() {
        stop()
        val userId = c.userId ?: return
        c.cacheDir(userId).deleteRecursively()
    }

    /** Locked and the key is gone: core's readable copies and thumbnails go too. */
    private suspend fun emptyCache(h: Handles) {
        runCatching { withContext(c.io) { h.downloads.clearCache() } }
        runCatching { withContext(c.io) { h.thumbnails?.clear() } }
    }

    // MARK: Sync

    /** Core does not say which folder moved, so every folder that was read is named. */
    fun announce() {
        for (folder in listed.toList()) changesFlow.tryEmit(folder)
    }

    /**
     * Brings the store up to the server: waits for the first walk if one is under way, then `catchUp` (and
     * `recoverGap` when that fails). Never two at once.
     */
    suspend fun pull() = pullLock.withLock { pullOnce() }

    private suspend fun pullOnce() {
        val away = syncStateFlow.value == SyncState.Reconnecting
        val h = handles()
        if (snapshotFailed) snapshotJob = startSnapshot()
        val walk = snapshotJob?.takeIf { it.isActive }
        val initial = firstLoadFlow.value != null
        val covered = synchronized(this) { aheadCount }
        try {
            walk?.join()
            if (snapshotFailed) throw snapshotError ?: DriveError(Kind.Offline, "You're offline.", "offline")
            c.core {
                try {
                    h.sync.catchUp(CATCH_UP_LIMIT)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    h.sync.recoverGap(CATCH_UP_LIMIT)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            syncStateFlow.value = SyncState.Reconnecting
            throw e.toDriveError()
        }
        if (walk == null) synchronized(this) { ahead.entries.removeAll { it.value.order <= covered } }
        synced(walk)
        if (initial) remember(null)
        var moved = initial
        while (true) {
            val event = try {
                c.rawCore { h.events.next(0uL) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                null
            } ?: break
            if (event.kind == "sync_caught_up" && event.sequenceId != sequence) {
                sequence = event.sequenceId
                moved = true
            }
        }
        if (moved || away) {
            try {
                afterPull?.invoke(away)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                // The next pull does it again.
            }
        }
        if (moved) announce()
    }

    private fun synced(walk: Job?) {
        syncStateFlow.value = SyncState.Idle(Instant.now())
        if (walk != null && walk != snapshotJob) return
        remembered.clear()
        snapshotJob = null
        if (!snapshotFailed) firstLoadFlow.value = null
    }

    /** Called by transfers when a write is done, so the lists show it at once and a catch-up brings it. */
    suspend fun wrote(ids: List<FileID>, gone: Boolean = false, arrived: Boolean = false) {
        if (snapshotJob == null && firstLoadFlow.value == null) {
            runCatching { pull() }
            return announce()
        }
        for (id in ids) {
            val data = if (gone) null else runCatching { get(id) }.getOrNull()
            if (data == null && !gone) continue
            synchronized(this) {
                aheadCount += 1
                ahead[id] = Ahead(aheadCount, data, arrived || ahead[id]?.arrived == true)
            }
        }
        announce()
    }

    /** Reads share marks and services from a server listing; sync answers give neither. True when marked. */
    suspend fun remember(folder: FileID?): Boolean {
        val h = try {
            handles()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            remembered.remove(folder)
            return false
        }
        remembered.add(folder)
        return try {
            c.core {
                val files = c.client.files()
                var marked = false
                var cursor: String? = null
                var pictures = 0
                do {
                    val page = files.listPage(folder, false, cursor, SERVER_PAGE)
                    try {
                        files.remember(h.store, page)
                        val rows = page.records()
                        marked = marked || rows.any { it.shareCount > 0uL || it.managedBy != null }
                        // Every picture brings its thumbnail along, so a folder full of photos is not read to its end for its marks.
                        pictures += rows.count { it.hasThumbnail }
                        cursor = if (pictures < MOST_PICTURES) page.nextCursor() else null
                    } finally {
                        page.close()
                    }
                } while (cursor != null)
                marked
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            remembered.remove(folder)
            false
        }
    }

    /** The first time a screen lists a folder, its marks follow the list. */
    fun rememberOnce(folder: FileID?) {
        if (!remembered.add(folder)) return
        scope.launch { if (remember(folder)) announce() }
    }

    // MARK: Reading

    /**
     * Reads one page through [read] on core's IO. For every folder on the page that was read whole and is not
     * trashed, counts its children with one more page of at most 500. When [local], what a write left ahead of the
     * store stands in for the store's record.
     */
    internal suspend fun <T : FilePageHandle> page(
        local: Boolean = true,
        read: (FileServiceHandle, StoreHandle) -> T,
    ): RawPage {
        val h = handles()
        val whole = syncStateFlow.value is SyncState.Idle
        return c.core {
            val page = read(c.client.files(), h.store)
            try {
                val records = page.records()
                val next = page.nextCursor()
                if (whole) {
                    for (folder in records) {
                        if (!folder.isFolder || folder.isTrashed) continue
                        val inner = runCatching {
                            c.client.files().childrenPage(h.store, folder.id, FileSortKind.NAME, null, 500u)
                        }.getOrNull() ?: continue
                        try {
                            if (inner.nextCursor() == null) {
                                itemCounts[folder.id] = inner.records().count { it.isFolder || it.name != ".device.json" }
                            }
                        } finally {
                            inner.close()
                        }
                    }
                }
                val out = if (local) records.mapNotNull { newer(it) } else records
                for (d in out) seen[d.id] = d
                RawPage(out, next)
            } finally {
                page.close()
            }
        }
    }

    /** Returns once the first walk is over, for who counts what the local store has. */
    suspend fun walked() {
        snapshotJob?.takeIf { it.isActive }?.join()
        snapshotError?.let { throw it }
    }

    /** A folder's rows from the local store. An empty one waits for the first walk. */
    suspend fun children(folder: FileID?, sort: FileSortKind, after: String?, limit: UShort = 200u): Page<FileItem> {
        listed.add(folder)
        val found = page { files, store -> files.childrenPage(store, folder, sort, after, limit) }
        val written = synchronized(this) { ahead.values.any { it.arrived && it.data?.parentId == folder } }
        val walk = snapshotJob?.takeIf { it.isActive }
        val empty = found.records.none { !isManifest(it) }
        if (empty && !written && after == null && walk != null && sort == FileSortKind.NAME) {
            // Wait for the first walk so a first sign-in does not show an empty folder.
            walk.join()
            snapshotError?.let { throw it }
            val again = page { files, store -> files.childrenPage(store, folder, sort, after, limit) }
            return withWrites(toPage(again), folder, start = true)
        }
        return withWrites(toPage(found), folder, start = after == null)
    }

    private fun toPage(raw: RawPage): Page<FileItem> =
        Page(raw.records.filter { !isManifest(it) }.map { item(it) }, raw.next)

    private fun newer(d: FileData): FileData? = if (ahead.containsKey(d.id)) ahead[d.id]?.data else d

    /** A folder's page with what was moved out of it, and at its start what came into it. */
    private fun withWrites(page: Page<FileItem>, folder: FileID?, start: Boolean): Page<FileItem> {
        if (ahead.isEmpty()) return page
        var items = page.items.filter { item -> ahead[item.id]?.let { it.data != null && item.parent == folder } ?: true }
        if (start) {
            val here = items.mapTo(HashSet()) { it.id }
            val arrived = ahead.values.mapNotNull { it.data }
                .filter { it.parentId == folder && it.id !in here }
                .map { item(it) }
            val at = items.indexOfFirst { !it.isFolder }.let { if (it < 0) items.size else it }
            items = items.toMutableList().apply {
                addAll(at, arrived.filter { !it.isFolder })
                addAll(0, arrived.filter { it.isFolder })
            }
        }
        return Page(items, page.next)
    }

    /** Every row of a folder, page by page. Never asks core for the whole drive at once. */
    suspend fun allPages(folder: FileID?, sort: FileSortKind): List<FileItem> {
        val items = mutableListOf<FileItem>()
        var next: String? = null
        do {
            val page = children(folder, sort, next, 500u)
            items += page.items
            next = page.next
        } while (next != null)
        return items
    }

    fun watch(folder: FileID?) {
        listed.add(folder)
    }

    /** Rows for a raw page read through [page], manifests left out. */
    fun itemsOf(raw: RawPage): List<FileItem> = raw.records.filter { !isManifest(it) }.map { item(it) }

    /** The newest files of the whole drive outside locked folders. Reads page by page, keeping only the newest. */
    suspend fun newest(count: Int): List<FileItem> {
        val h = handles()
        val inside = inLockedFolders()
        var newest = emptyList<FileData>()
        var next: String? = null
        do {
            val after = next
            val before = newest
            val (fresh, cursor) = c.core {
                val page = c.client.files().searchPage(h.store, "", SearchFilterKind.ALL, after, 500u)
                try {
                    val records = page.records().filter { !it.isFolder && it.name != ".device.json" && it.id !in inside }
                    val merged = (before + records).sortedByDescending { it.modifiedAtMs ?: 0L }.take(count)
                    merged to page.nextCursor()
                } finally {
                    page.close()
                }
            }
            newest = fresh
            next = cursor
        } while (next != null)
        val out = newest.mapNotNull { newer(it) }
        for (d in out) seen[d.id] = d
        return out.map { item(it) }
    }

    /** The server's record, with the chunk facts a download needs. */
    suspend fun get(id: FileID): FileData {
        val data = try {
            c.core { c.client.files().get(id) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            throw e.toDriveError()
        }
        val number = number(data)
        val last = served[id]
        if (last != null && last.first == data.nameEncrypted && last.second != number) {
            runCatching { handles().downloads.clearCache() }
        }
        served[id] = data.nameEncrypted to number
        seen[id] = data
        return data
    }

    /** The record already read, else the server's. */
    suspend fun known(id: FileID): FileData = seen[id] ?: get(id)

    private fun number(d: FileData): Int = d.versionNumber ?: 1

    /** The server's record; offline, the last one read. */
    suspend fun current(id: FileID): FileData {
        return try {
            get(id)
        } catch (e: DriveError) {
            if (e.kind == Kind.Offline || e.kind == Kind.Unreachable || e.kind == Kind.SignedOut) {
                seen[id]?.let { return it }
            }
            throw e
        }
    }

    /** The backup's own `.device.json`, under a device folder under the backups root, is never listed. */
    private fun isManifest(d: FileData): Boolean {
        if (d.isFolder || d.name != ".device.json") return false
        val parent = d.parentId ?: return true
        val above = seen[parent]?.parentId ?: return true
        val root = seen[above] ?: return true
        return root.systemRole == "backups_root"
    }

    /** Turns core's record into the row a screen draws. */
    fun item(d: FileData): FileItem {
        val folder = d.isFolder
        val name = if (d.name.isEmpty()) "Encrypted ${if (folder) "folder" else "file"}" else d.name
        val defaults = LiveDefaults.of(c.app)
        val waiting = WaitingUploads.of(d.id)
        return FileItem(
            id = d.id,
            name = name,
            isFolder = folder,
            parent = d.parentId,
            size = d.sizeBytes.toLong(),
            created = d.createdAtMs?.let { Instant.ofEpochMilli(it) },
            modified = d.modifiedAtMs?.let { Instant.ofEpochMilli(it) },
            kind = if (folder) FileKind.Folder else KindOf.of(d.name, d.mimeType),
            versionID = d.versionNumber?.toString(),
            pinned = defaults.isPinned(d.id),
            locked = defaults.isLocked(d.id),
            shared = d.shareCount > 0uL,
            readOnly = d.managedBy != null || d.sharedRootId != null,
            offline = offlineOf?.invoke(d.id) ?: OfflineState.No,
            waitingUpload = waiting != null,
            itemCount = itemCounts[d.id],
            trashed = if (d.isTrashed) (d.modifiedAtMs ?: d.createdAtMs)?.let { Instant.ofEpochMilli(it) } else null,
            managedBy = d.managedBy,
            isBackupsRoot = d.systemRole == "backups_root",
            uploadID = waiting,
        )
    }

    // MARK: Locks

    /** Opens the item and every locked folder it stands in, with one question. False = cancelled. */
    suspend fun unlock(id: FileID): Boolean {
        if (isOpen(id)) return true
        val toAsk = mutableSetOf(id)
        for (folder in LiveDefaults.of(c.app).lockedFiles()) {
            if (folder !in unlocked && folder != id && id in inLockedFolders(setOf(folder))) toAsk += folder
        }
        return ask(toAsk)
    }

    private suspend fun ask(locked: Set<FileID>): Boolean {
        if (locked.isEmpty()) return true
        val prompt = askUnlock ?: return false
        val ok = prompt(locked)
        if (ok) unlocked.addAll(locked)
        return ok
    }

    suspend fun gate(id: FileID) {
        if (!ask(if (isOpen(id)) emptySet() else setOf(id))) {
            throw DriveError(Kind.Locked, "This file is locked.", "locked")
        }
    }

    fun isOpen(id: FileID): Boolean = !LiveDefaults.of(c.app).isLocked(id) || id in unlocked

    /**
     * Everything under each folder in [folders] (default: every locked folder not opened), at any depth, from the
     * store: it is not listed or searched.
     */
    suspend fun inLockedFolders(folders: Set<FileID>? = null): Set<FileID> {
        val closed = folders ?: LiveDefaults.of(c.app).lockedFiles().filter { it !in unlocked }.toSet()
        if (closed.isEmpty()) return emptySet()
        val h = try {
            handles()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            return emptySet()
        }
        return try {
            c.core {
                val queue = ArrayDeque(closed)
                val inside = HashSet<FileID>()
                while (queue.isNotEmpty()) {
                    val folder = queue.removeLast()
                    var after: String? = null
                    do {
                        val page = c.client.files().childrenPage(h.store, folder, FileSortKind.NAME, after, 500u)
                        try {
                            for (d in page.records()) if (inside.add(d.id) && d.isFolder) queue.add(d.id)
                            after = page.nextCursor()
                        } finally {
                            page.close()
                        }
                    } while (after != null)
                }
                inside
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            emptySet()
        }
    }

    fun forgetUnlock(id: FileID) {
        unlocked.remove(id)
    }

    companion object {
        internal const val CATCH_UP_LIMIT: UShort = 500u

        /** Rows in one answer of the server's own list. A photo's row holds its thumbnail, and core takes at most 16 MB in one answer. */
        internal const val SERVER_PAGE: UShort = 50u
        private const val MOST_PICTURES = 200
        private const val DOWNLOAD_LIMIT: ULong = 500UL shl 20
        private const val THUMB_LIMIT: ULong = 200UL shl 20
        internal const val PRODUCT = "mobile-android"
        internal const val QUEUE_DEVICE = "00000000-0000-4000-8000-000000000043"

        private val shared = WeakHashMap<LiveContext, FileCore>()

        /** The one FileCore of a context. */
        fun of(c: LiveContext): FileCore = synchronized(shared) { shared.getOrPut(c) { FileCore(c) } }
    }
}
