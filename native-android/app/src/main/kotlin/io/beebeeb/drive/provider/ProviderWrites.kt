package io.beebeeb.drive.provider

import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import io.beebeeb.drive.core.UploadSource
import io.beebeeb.drive.live.DriveLive
import io.beebeeb.drive.live.LiveContext
import io.beebeeb.drive.live.files.FileCore
import io.beebeeb.drive.live.transfers.LiveTransfers
import io.beebeeb.drive.live.transfers.enqueueStaged
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.Collections
import java.util.LinkedHashMap
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONObject
import uniffi.beebeeb_uniffi.DownloadData

internal data class PendingDoc(
    val id: String,
    val parentId: String?,
    val name: String,
    val mime: String,
    val file: File,
    val account: String,
    val replacing: String? = null,
    val base: Int? = null,
)

/**
 * Writing into a private file, then sealing and queueing on close. Per account the readable files and their sidecar
 * description live in `files/provider-writes/<account>/`. The private file is copied into the app's upload staging and
 * handed to core's upload queue; core encrypts it there. New files become uploads; edits of an existing file become the
 * next version of that file. Whatever could not be handed over yet is queued again at the next opening.
 */
internal object ProviderWrites {
    private val pendingDocs: MutableMap<String, PendingDoc> =
        Collections.synchronizedMap(LinkedHashMap<String, PendingDoc>())

    private const val DETACH_POLL_MS = 5_000L

    /** Pending ids whose close is already handing the file over; a second close listener or poll does nothing. */
    private val handingOver: MutableSet<String> = Collections.synchronizedSet(HashSet())

    /** Written and closed, but not handed over: signed out meanwhile, or queueing failed. [restore] takes these too. */
    private val leftOver: MutableSet<String> = Collections.synchronizedSet(HashSet())

    private val handler: Handler by lazy {
        val thread = HandlerThread("beebeeb-provider-writes")
        thread.start()
        Handler(thread.looper)
    }

    /** Reads by another app run here: downloading and decrypting must not hold up the app's main thread. */
    val readHandler: Handler by lazy {
        val thread = HandlerThread("beebeeb-provider-reads")
        thread.start()
        Handler(thread.looper)
    }

    private fun baseDir(context: Context): File = File(context.filesDir, "provider-writes")

    private fun accountDir(context: Context, account: String): File =
        File(baseDir(context), account).also { it.mkdirs() }

    private fun currentAccount(): String? = runCatching { DriveLive.context.userId }.getOrNull()

    private fun sidecar(file: File): File = File(file.parentFile, file.name.removeSuffix(".part") + ".json")

    private fun writeSidecar(doc: PendingDoc) {
        runCatching {
            val json = JSONObject()
                .put("id", doc.id)
                .put("name", doc.name)
                .put("parentId", doc.parentId ?: JSONObject.NULL)
                .put("mime", doc.mime)
                .put("replacing", doc.replacing ?: JSONObject.NULL)
                .put("base", doc.base ?: JSONObject.NULL)
            val target = sidecar(doc.file)
            target.parentFile?.mkdirs()
            target.writeText(json.toString())
        }
    }

    private fun readSidecar(json: File, account: String): PendingDoc? = runCatching {
        val obj = JSONObject(json.readText())
        val id = obj.optString("id").takeIf { it.isNotEmpty() } ?: return@runCatching null
        PendingDoc(
            id = id,
            parentId = if (obj.isNull("parentId")) null else obj.optString("parentId").takeIf { it.isNotEmpty() },
            name = obj.optString("name"),
            mime = obj.optString("mime"),
            file = File(json.parentFile, json.name.removeSuffix(".json") + ".part"),
            account = account,
            replacing = if (obj.isNull("replacing")) null else obj.optString("replacing").takeIf { it.isNotEmpty() },
            base = if (obj.isNull("base")) null else obj.optInt("base"),
        )
    }.getOrNull()

    fun createPending(context: Context, c: LiveContext, parentId: String?, name: String, mime: String): PendingDoc {
        val account = c.userId ?: throw IOException("Locked")
        val id = "pending:" + UUID.randomUUID()
        val file = File(accountDir(context, account), UUID.randomUUID().toString() + ".part")
        if (!file.exists()) file.createNewFile()
        val doc = PendingDoc(id, parentId, name, mime, file, account)
        pendingDocs[id] = doc
        writeSidecar(doc)
        return doc
    }

    /** An edit of an existing file: kept with its file id and the version it was opened from, so a retry stays the next version. */
    fun createEdit(
        context: Context,
        c: LiveContext,
        file: File,
        parentId: String?,
        name: String,
        mime: String,
        replacing: String,
        base: Int,
    ): PendingDoc {
        val account = c.userId ?: throw IOException("Locked")
        val id = "pending:" + UUID.randomUUID()
        val doc = PendingDoc(id, parentId, name, mime, file, account, replacing, base)
        pendingDocs[id] = doc
        writeSidecar(doc)
        return doc
    }

    fun tempFile(context: Context, c: LiveContext, prefix: String): File {
        val account = c.userId ?: throw IOException("Locked")
        return File(accountDir(context, account), "$prefix-" + UUID.randomUUID().toString() + ".part")
    }

    fun pending(id: String): PendingDoc? {
        val account = currentAccount() ?: return null
        return pendingDocs[id]?.takeIf { it.account == account }
    }

    fun pendingChildren(parentId: String?): List<PendingDoc> {
        val account = currentAccount() ?: return emptyList()
        return synchronized(pendingDocs) {
            pendingDocs.values.filter { it.account == account && it.replacing == null && it.parentId == parentId }.toList()
        }
    }

    /** The account left: its new files and their names are not the next one's. The files themselves go with the account's readable copies. */
    fun forget() {
        pendingDocs.clear()
        handingOver.clear()
        leftOver.clear()
    }

    /** Deletes the account's readable copies and drops its pending files from memory. */
    suspend fun clearAccount(accountId: String) {
        val gone = synchronized(pendingDocs) {
            pendingDocs.values.filter { it.account == accountId }.map { it.id }
        }
        for (id in gone) pendingDocs.remove(id)?.let { discard(it.file) }
        val files = runCatching { DriveLive.context.app.filesDir }.getOrNull() ?: return
        withContext(Dispatchers.IO) {
            runCatching { File(File(files, "provider-writes"), accountId).deleteRecursively() }
        }
    }

    fun removePending(id: String): PendingDoc? = pendingDocs.remove(id)

    /** Takes a pending file out of the list and deletes its readable copy and sidecar. */
    fun deletePending(id: String): PendingDoc? = pendingDocs.remove(id)?.also {
        handingOver.remove(id)
        discard(it.file)
    }

    /** How many files made in Files wait here, and their size: what the Sync row and the turn-off warning count. */
    fun pendingSummary(): Pair<Int, Long> {
        val account = currentAccount() ?: return 0 to 0L
        return synchronized(pendingDocs) {
            var count = 0
            var bytes = 0L
            for (doc in pendingDocs.values) {
                if (doc.account != account) continue
                count++
                bytes += runCatching { doc.file.length() }.getOrDefault(0L)
            }
            count to bytes
        }
    }

    fun renamePending(id: String, newName: String) {
        synchronized(pendingDocs) {
            val current = pendingDocs[id] ?: return
            val updated = current.copy(name = newName)
            pendingDocs[id] = updated
            writeSidecar(updated)
        }
    }

    fun movePending(id: String, newParentId: String?) {
        synchronized(pendingDocs) {
            val current = pendingDocs[id] ?: return
            val updated = current.copy(parentId = newParentId)
            pendingDocs[id] = updated
            writeSidecar(updated)
        }
    }

    fun discard(file: File) {
        runCatching { file.delete() }
        runCatching { sidecar(file).delete() }
    }

    /** Queues what a killed app left in the account's folder: every described file whose copy is still there. */
    suspend fun restore(c: LiveContext) {
        val account = c.userId ?: return
        val dir = accountDir(c.app, account)
        val files = dir.listFiles()?.filter { it.isFile } ?: return
        for (leftover in files) {
            if (leftover.name.endsWith(".copy")) discard(leftover)
        }
        val open = synchronized(pendingDocs) {
            pendingDocs.values.filter { it.account == account && it.id !in leftOver }.map { it.file.name }.toSet()
        }
        val sidecars = files.filter { it.name.endsWith(".json") }.sortedBy { it.lastModified() }
        for (json in sidecars) {
            val doc = readSidecar(json, account) ?: continue
            if (doc.file.name in open) continue
            if (!doc.file.isFile) {
                discard(json)
                continue
            }
            try {
                val replacing = doc.replacing
                if (replacing == null) {
                    queueNew(c.app, c, doc.name, doc.parentId, doc.file)
                } else {
                    queueReplacement(c, replacing, doc.name, doc.parentId, doc.file, doc.base ?: 1)
                }
                pendingDocs.remove(doc.id)
                leftOver.remove(doc.id)
                discard(doc.file)
                discard(json)
                ProviderContract.notifyChildren(c.app, doc.parentId)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                // Stays with its sidecar for the next attempt.
            }
        }
    }

    fun openPfd(file: File, truncate: Boolean, onClose: (IOException?) -> Unit): ParcelFileDescriptor {
        var mode = ParcelFileDescriptor.MODE_READ_WRITE or ParcelFileDescriptor.MODE_CREATE
        if (truncate) mode = mode or ParcelFileDescriptor.MODE_TRUNCATE
        return ParcelFileDescriptor.open(
            file,
            mode,
            handler,
            ParcelFileDescriptor.OnCloseListener { error -> onClose(error) },
        )
    }

    /** Called when another app closes the file it wrote. A file that could not be handed over stays for [restore]. */
    fun onClosed(context: Context, c: LiveContext, doc: PendingDoc, error: IOException?, unchanged: Boolean = false) {
        if (pendingDocs[doc.id] == null || !handingOver.add(doc.id)) return
        when {
            error == null -> if (unchanged) deletePending(doc.id) else finish(context, c, doc)
            error is ParcelFileDescriptor.FileDescriptorDetachedException -> awaitStable(context, c, doc)
            else -> deletePending(doc.id)
        }
    }

    private fun finish(context: Context, c: LiveContext, doc: PendingDoc) {
        if (c.userId != doc.account) {
            leftOver.add(doc.id)
            handingOver.remove(doc.id)
            return
        }
        try {
            runBlocking {
                val replacing = doc.replacing
                if (replacing == null) {
                    queueNew(context, c, doc.name, doc.parentId, doc.file)
                } else {
                    queueReplacement(c, replacing, doc.name, doc.parentId, doc.file, doc.base ?: 1)
                }
                deletePending(doc.id)
                ProviderContract.notifyChildren(context, doc.parentId)
            }
        } catch (_: Throwable) {
            // Kept with its sidecar: queued again at the next opening.
            leftOver.add(doc.id)
        } finally {
            handingOver.remove(doc.id)
        }
    }

    /** After a detached descriptor the app may still be writing: queue once length and date stayed the same over a poll. */
    private fun awaitStable(context: Context, c: LiveContext, doc: PendingDoc) {
        val check = object : Runnable {
            private var last: Pair<Long, Long>? = stampOf(doc.file)

            override fun run() {
                val now = stampOf(doc.file)
                if (now == null) {
                    deletePending(doc.id)
                    handingOver.remove(doc.id)
                    return
                }
                if (now == last) {
                    finish(context, c, doc)
                } else {
                    last = now
                    handler.postDelayed(this, DETACH_POLL_MS)
                }
            }
        }
        handler.postDelayed(check, DETACH_POLL_MS)
    }

    private fun stampOf(file: File): Pair<Long, Long>? =
        if (file.isFile) runCatching { file.length() to file.lastModified() }.getOrNull() else null

    suspend fun copyExisting(c: LiveContext, id: String, target: File): Int {
        val d = FileCore.of(c).current(id)
        if (d.isFolder) throw IOException("Is a directory")
        val chunk = d.chunkSizeBytes ?: throw IOException("Unavailable")
        val count = d.chunkCount ?: throw IOException("Unavailable")
        val version = d.objectVersionId ?: throw IOException("Unavailable")
        val data = DownloadData(
            fileId = d.id,
            nameEncrypted = d.nameEncrypted,
            sizeBytes = d.sizeBytes,
            chunkSizeBytes = chunk,
            chunkCount = count,
            objectVersionId = version,
            sharedWithMe = d.sharedRootId != null,
        )
        val handles = FileCore.of(c).handles()
        val reader = c.core { handles.downloads.rangeReader(data) }
        try {
            target.parentFile?.mkdirs()
            FileOutputStream(target).use { out ->
                val total = d.sizeBytes.toLongSafe()
                var offset = 0L
                val step = 512L * 1024L
                while (offset < total) {
                    val end = minOf(total, offset + step)
                    val bytes = reader.read(offset.toULong(), end.toULong())
                    if (bytes.isEmpty()) throw IOException("The file ended early")
                    out.write(bytes)
                    offset += bytes.size.toLong()
                }
            }
        } finally {
            runCatching { reader.close() }
        }
        return d.versionNumber ?: 1
    }

    /** Hands a copy to the uploads; the readable copy stays until [deletePending] or [restore] has taken it. */
    suspend fun queueNew(context: Context, c: LiveContext, name: String, parentId: String?, file: File) {
        DriveLive.services.transfers.add(listOf(UploadSource.Picked(name) { copyOf(file) }), parentId)
    }

    suspend fun queueReplacement(c: LiveContext, id: String, name: String, parentId: String?, file: File, base: Int) {
        val live = DriveLive.services.transfers as? LiveTransfers ?: throw IOException("Uploads unavailable")
        val userId = c.userId ?: throw IOException("Locked")
        live.ready()
        val staged = live.staging.stage(userId, UploadSource.Picked(name) { copyOf(file) })
        var path = staged.first
        try {
            path = live.staging.markVersion(userId, path, base)
            live.enqueueStaged(path, staged.second, parentId, id)
        } catch (e: Throwable) {
            live.staging.discard(userId, path)
            throw e
        }
    }

    private fun copyOf(file: File): File {
        val copy = File(file.absoluteFile.parentFile, UUID.randomUUID().toString() + ".copy")
        file.copyTo(copy, overwrite = true)
        return copy
    }
}
