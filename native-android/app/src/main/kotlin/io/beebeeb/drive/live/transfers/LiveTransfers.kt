package io.beebeeb.drive.live.transfers

import io.beebeeb.drive.core.ConflictChoice
import io.beebeeb.drive.core.DriveError
import io.beebeeb.drive.core.FileID
import io.beebeeb.drive.core.FileKind
import io.beebeeb.drive.core.TransfersService
import android.content.ContentUris
import android.provider.MediaStore
import io.beebeeb.drive.core.UploadConflict
import io.beebeeb.drive.core.UploadItem
import io.beebeeb.drive.core.UploadSource
import io.beebeeb.drive.core.UploadState
import io.beebeeb.drive.live.DriveErrors
import io.beebeeb.drive.live.LiveContext
import io.beebeeb.drive.live.backup.PhotoBackupWork
import io.beebeeb.drive.live.files.FileCore
import io.beebeeb.drive.live.files.KindOf
import io.beebeeb.drive.live.files.WaitingUploads
import io.beebeeb.drive.live.photos.PreviewJob
import io.beebeeb.drive.live.system.Networks
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import uniffi.beebeeb_uniffi.NetworkSignal
import uniffi.beebeeb_uniffi.ServiceException
import uniffi.beebeeb_uniffi.ThumbnailEnqueueData
import uniffi.beebeeb_uniffi.UploadData
import uniffi.beebeeb_uniffi.UploadEventStreamHandle
import uniffi.beebeeb_uniffi.UploadServiceHandle

/**
 * Uploads and new files. Core's upload service does the encryption and the chunking; this class stages files of other
 * apps first, follows core's queue into rows, asks about names that already exist, and keeps the work going outside
 * the app through [UploadBackground].
 */
class LiveTransfers(internal val c: LiveContext) : TransfersService {
    internal val staging = UploadStaging(c)
    /** Sending has its own thread: it lasts as long as the connection needs, and the rest of core must not wait for it. */
    private val sendIo = Dispatchers.IO.limitedParallelism(1)
    internal val transport = UploadTransport(c.apiBase)
    internal val network = Networks.of(c.app)
    internal val lookup = UploadLookup(c, staging)
    internal val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    internal val ops = Mutex()
    internal val opening = Mutex()
    internal val lock = Any()

    internal val itemsFlow = MutableStateFlow<List<UploadItem>>(emptyList())
    override val items: StateFlow<List<UploadItem>> = itemsFlow.asStateFlow()
    internal val conflictsFlow = MutableStateFlow<List<UploadConflict>>(emptyList())
    override val conflicts: StateFlow<List<UploadConflict>> = conflictsFlow.asStateFlow()

    @Volatile internal var up: UploadServiceHandle? = null
    @Volatile internal var ev: UploadEventStreamHandle? = null
    @Volatile internal var rec: UploadRecords? = null
    @Volatile internal var uid: String? = null

    internal val preparing = mutableListOf<UploadItem>()
    internal val done = mutableListOf<UploadItem>()
    internal val finished = ArrayDeque<Pair<String, String>>()
    internal val coreIDs = mutableMapOf<String, Long>()
    internal val full = mutableSetOf<Long>()
    internal val clashed = mutableSetOf<String>()
    internal val errors = mutableMapOf<String, DriveError>()
    internal val queueing = mutableSetOf<String>()
    internal val clears = AtomicLong()
    internal val saves = ConcurrentHashMap<FileID, String>()
    internal val sentSaves = ConcurrentHashMap<FileID, Int>()
    internal val shown = ConcurrentHashMap<FileID, Int>()
    internal val revision = AtomicLong()

    internal val moving = HashSet<Long>()
    internal val backed = LinkedHashSet<FileID>()
    private var backedAsked = 0L
    @Volatile internal var lookedUp: FileID? = null
    @Volatile internal var originals: Map<FileID, Long> = emptyMap()

    internal var loopJob: Job? = null
    internal var tickJob: Job? = null
    @Volatile internal var backgroundWanted = false

    init {
        c.onOpen { open() }
        c.onClose { close() }
        c.onSignOut("uploads", needsServer = false) { clearAll() }
        c.onRevoked { account -> onRevoked(account) }
    }

    // MARK: Core's queue to rows

    internal suspend fun processFinished() {
        val account = uid ?: return
        val paths = synchronized(lock) { finished.toList().also { finished.clear() } }
        for ((path, fileID) in paths) {
            try {
                thumbnail(fileID, staging.file(account, path))
            } catch (e: CancellationException) {
                // The upload is done; only its small pictures are not.
                staging.discard(account, path)
                throw e
            } catch (_: Throwable) {
            }
            staging.discard(account, path)
            synchronized(lock) { errors.remove(path) }
        }
        backupThumbnails()
    }

    /** Makes and sends the small pictures of a sent file, from the readable source on this phone. */
    private suspend fun thumbnail(fileID: FileID, source: java.io.File) {
        val kind = KindOf.of(source.name, mimeOf(source.name))
        if (!source.isFile || (kind != FileKind.Image && kind != FileKind.Raw && kind != FileKind.Video)) return
        val thumbs = FileCore.of(c).handles().thumbnails ?: return
        val name = c.core { c.client.files().get(fileID) }.nameEncrypted
        for (variant in listOf("small", "medium", "large")) {
            sending { thumbs.enqueue(ThumbnailEnqueueData(fileID, name, source.path, variant, System.currentTimeMillis())) }
        }
        val signal = if (network.onMobileData.value) NetworkSignal.CELLULAR else NetworkSignal.WIFI
        var failures = 0
        for (step in 0 until 40) {
            try {
                if (sending { thumbs.runNextOwn(signal) } == null) return
            } catch (e: CancellationException) {
                throw e
            } catch (_: ServiceException.RetryAfter) {
                return
            } catch (_: ServiceException) {
                if (++failures >= 4) return
            }
        }
    }

    /** Photos and videos of the camera backup: core names their original once it has marked them on its next pass. */
    private suspend fun backupThumbnails() {
        // Kept for later without a network, and on mobile data when the backup may use Wi-Fi only.
        if (!network.online.value || (network.onMobileData.value && PhotoBackupWork.wifiOnly(c.app))) return
        // Known once the backup is open: then the photos of an earlier run are looked up, once.
        val roll = PreviewJob.ownDeviceFolder?.takeIf { it != lookedUp }
        val now = android.os.SystemClock.elapsedRealtime()
        if (roll == null && synchronized(lock) { backed.isEmpty() }) return
        if (roll != null || now - backedAsked > 30_000) {
            backedAsked = now
            originals = withContext(Dispatchers.IO) { PreviewJob.uploaded(c.app) }
        }
        val known = originals
        if (roll != null) {
            lookedUp = roll
            val left = try {
                unpictured(roll, known.keys)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                emptyList()
            }
            synchronized(lock) { backed.addAll(left) }
        }
        // A few at a time: the uploads that wait go in between.
        var turn = 4
        for (id in synchronized(lock) { backed.toList() }) {
            val media = known[id] ?: continue
            if (!synchronized(lock) { backed.remove(id) }) continue
            if (turn-- == 0) {
                synchronized(lock) { backed.add(id) }
                return
            }
            val uri = ContentUris.withAppendedId(MediaStore.Files.getContentUri("external"), media)
            val path = withContext(Dispatchers.IO) {
                runCatching {
                    c.app.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns.DATA), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
                }.getOrNull()
            } ?: continue
            val file = java.io.File(path)
            if (!file.canRead()) continue
            try {
                thumbnail(id, file)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                // The connection went away in between: made when it is back.
                if (!network.online.value) synchronized(lock) { backed.add(id) }
            }
        }
    }

    /** Backed-up photos without small pictures: sent while no screen was open, or right before the app was stopped. */
    private suspend fun unpictured(roll: FileID, known: Set<FileID>): List<FileID> {
        if (known.isEmpty()) return emptyList()
        val store = FileCore.of(c).handles().store
        return c.core {
            val out = ArrayList<FileID>()
            var after: String? = null
            do {
                val page = c.client.files().photosPage(store, listOf(roll), null, null, after, 500u)
                try {
                    page.records().filter { !it.hasThumbnail && it.id in known }.mapTo(out) { it.id }
                    after = page.nextCursor()
                } finally {
                    page.close()
                }
            } while (after != null)
            out
        }
    }

    internal suspend fun <T> sending(work: () -> T): T = try {
        withContext(sendIo) { work() }
    } catch (e: ServiceException.SessionExpired) {
        c.refused(null)
        throw e
    } catch (e: ServiceException.SessionRequired) {
        c.refused(null)
        throw e
    }

    internal suspend fun sendNext(service: UploadServiceHandle, signal: NetworkSignal): UInt = sending { service.runNext(4u, signal, transport) }
    internal suspend fun publish(service: UploadServiceHandle) { sending { service.publishPending() } }

    internal suspend fun refresh() = ops.withLock {
        val service = up ?: return@withLock
        val records = rec ?: return@withLock
        val account = uid ?: return@withLock
        val before = revision.get()
        val list = try {
            c.core { service.list() }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            return@withLock
        }
        if (revision.get() != before) return@withLock
        val byID = list.associateBy { it.id }
        val owned = HashSet<Long>()
        val rows = mutableListOf<UploadItem>()
        val waitingRows = LinkedHashMap<FileID, String>()
        val nextCore = mutableMapOf<String, Long>()
        for (e in records.waiting()) {
            var entry = e
            val u = entry.uploadID?.let { byID[it] }
            val same = u != null && u.state != "cancelled" && (entry.fileID == null || u.fileId == entry.fileID)
            if (!same || u == null) {
                val err = synchronized(lock) { errors[entry.path] }
                    ?: if (staging.file(account, entry.path).isFile) null else UploadErrors.gone()
                val seen = if (err != null) UploadState.Failed(err) else UploadState.Waiting
                rows += UploadItem(entry.path, entry.name, entry.parent, 0.0, seen, entry.size)
                continue
            }
            if (entry.fileID == null) {
                entry = entry.copy(fileID = u.fileId)
                records.put(entry)
            }
            owned += u.id
            if (u.state == "succeeded") {
                if (saves[u.fileId] == entry.path) baseOf(entry.path)?.let { sentSaves[u.fileId] = it }
                records.remove(entry.path)
                synchronized(lock) { errors.remove(entry.path); finished.add(entry.path to u.fileId) }
                val row = UploadItem(entry.path, entry.name, entry.parent, 1.0, UploadState.Done, entry.size)
                synchronized(lock) { if (done.none { it.id == entry.path }) done.add(row) }
                c.filesChanged()
            } else {
                if (u.state == "failed" && u.lastError == "stale_base_version") synchronized(lock) { clashed.add(entry.path) }
                nextCore[entry.path] = u.id
                rows += rowOf(entry.path, entry.name, entry.parent, u, entry.size)
                if (u.state == "queued" || u.state == "running" || u.state == "paused") waitingRows[u.fileId] = entry.path
            }
        }
        val latestFailed = list.filter { it.state == "failed" }.groupBy { it.fileId }.mapValues { (_, v) -> v.maxByOrNull { it.id }?.id }
        for (u in list) {
            if (u.id in owned) continue
            val show = u.state == "queued" || u.state == "running" || u.state == "paused" ||
                (u.state == "failed" && latestFailed[u.fileId] == u.id)
            // Before the row is left out: one that is done has no row, and it is the one that still needs its small pictures.
            synchronized(lock) {
                if (u.state == "queued" || u.state == "running") moving.add(u.id)
                else if (u.state == "succeeded" && moving.remove(u.id)) backed.add(u.fileId)
            }
            if (!show) continue
            val rowID = "core-${u.id}"
            if (u.state != "failed") waitingRows[u.fileId] = rowID
            rows += rowOf(rowID, u.name, null, u, null)
        }
        val prep = synchronized(lock) { preparing.toList() }
        val doneRows = synchronized(lock) { done.toList() }
        val next = prep + rows + doneRows.filter { d -> rows.none { it.id == d.id } }
        if (next != itemsFlow.value) itemsFlow.value = next
        synchronized(lock) {
            coreIDs.clear()
            coreIDs.putAll(nextCore)
            for (row in rows) {
                if (row.id.startsWith("core-")) row.id.removePrefix("core-").toLongOrNull()?.let { coreIDs[row.id] = it }
            }
        }
        WaitingUploads.set(waitingRows)
        UploadNotifications.sync(c.app, next)
        val want = active(next)
        if (want && !backgroundWanted) {
            // Refused when the app is not in front: asked again at the next refresh.
            backgroundWanted = UploadBackground.start(c.app)
        } else if (!want && backgroundWanted) {
            backgroundWanted = false
            UploadBackground.stop(c.app)
        }
    }

    private fun rowOf(id: String, name: String, folder: FileID?, u: UploadData, size: Long?): UploadItem {
        val state = when {
            u.state == "paused" -> UploadState.Paused
            u.state == "failed" -> UploadState.Failed(errorOf(id, u))
            network.online.value && (u.state == "running" || u.progress > 0.0) -> UploadState.Sending
            else -> UploadState.Waiting
        }
        return UploadItem(id, name, folder, u.progress.coerceIn(0.0, 1.0), state, size)
    }

    private fun errorOf(id: String, u: UploadData): DriveError {
        val code = u.lastError.orEmpty()
        synchronized(lock) {
            if (u.id in full || code.contains("quota")) return UploadErrors.storageFull()
            if (id in clashed || code == "stale_base_version") return UploadErrors.clash()
        }
        return when {
            code.contains("426") -> UploadErrors.updateNeeded()
            code.contains("ended_elsewhere") -> UploadErrors.gone()
            code.contains("read_only") || code.contains("billing") -> UploadErrors.readOnly()
            code.contains("plan") -> UploadErrors.needsPlan()
            code.contains("no_answer") || code.contains("network") -> DriveErrors.offline
            else -> UploadErrors.failed()
        }
    }

    internal fun active(list: List<UploadItem>): Boolean = list.any {
        it.state is UploadState.Waiting || it.state is UploadState.Sending ||
            it.state is UploadState.Preparing || it.state is UploadState.WaitingForWifi
    }

    internal suspend fun ready(): UploadServiceHandle {
        up?.let { return it }
        if (c.userId == null) throw UploadErrors.locked()
        runCatching { open() }
        return up ?: throw UploadErrors.locked()
    }

    internal fun coreOf(id: String): Long? = synchronized(lock) {
        coreIDs[id] ?: if (id.startsWith("core-")) id.removePrefix("core-").toLongOrNull() else null
    }

    internal fun forgetDone() {
        // While something is still going the finished ones belong to the same count.
        if (active(itemsFlow.value)) return
        synchronized(lock) { done.clear() }
        revision.incrementAndGet()
        val next = itemsFlow.value.filterNot { it.state is UploadState.Done }
        if (next != itemsFlow.value) itemsFlow.value = next
    }

    // MARK: TransfersService

    override suspend fun add(sources: List<UploadSource>, to: FileID?) = addAll(sources, to)
    override suspend fun freeName(base: String, folder: FileID?) = freeNameFor(base, folder)
    override suspend fun usable(folder: FileID?) = usableFolder(folder)
    override suspend fun newText(name: String, kind: FileKind, folder: FileID?) = createText(name, kind, folder)
    override suspend fun pause(id: String) = pauseUpload(id)
    override suspend fun resume(id: String) = resumeUpload(id)
    override suspend fun cancel(id: String) = dropUpload(id)
    override suspend fun retry(id: String) = retryUpload(id)
    override suspend fun drop(id: String) = dropUpload(id)
    override suspend fun resolve(id: String, choice: ConflictChoice, all: Boolean) = resolveConflict(id, choice, all)
}
