package io.beebeeb.drive.live.transfers

import io.beebeeb.drive.core.ConflictChoice
import io.beebeeb.drive.core.DriveError
import io.beebeeb.drive.core.FileID
import io.beebeeb.drive.core.FileKind
import io.beebeeb.drive.core.TransfersService
import io.beebeeb.drive.core.UploadConflict
import io.beebeeb.drive.core.UploadItem
import io.beebeeb.drive.core.UploadSource
import io.beebeeb.drive.core.UploadState
import io.beebeeb.drive.live.DriveErrors
import io.beebeeb.drive.live.LiveContext
import io.beebeeb.drive.live.files.WaitingUploads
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
    internal val transport = UploadTransport(c.apiBase)
    internal val network = Networks.of(c.app)
    internal val lookup = UploadLookup(c, staging)
    internal val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    internal val ops = Mutex()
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

    internal fun processFinished() {
        val account = uid ?: return
        val paths = synchronized(lock) {
            val out = finished.toList()
            finished.clear()
            out
        }
        for ((path, _) in paths) {
            staging.discard(account, path)
            synchronized(lock) { errors.remove(path) }
        }
    }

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
        if (want != backgroundWanted) {
            backgroundWanted = want
            if (want) UploadBackground.start(c.app) else UploadBackground.stop(c.app)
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
