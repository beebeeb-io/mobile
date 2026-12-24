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
import uniffi.beebeeb_uniffi.DownloadData

internal data class PendingDoc(
    val id: String,
    val parentId: String?,
    val name: String,
    val mime: String,
    val file: File,
)

/**
 * Writing into a private file, then sealing and queueing on close. The private file is copied into the app's upload
 * staging and handed to core's upload queue; core encrypts it there. New files become uploads; edits of an existing
 * file become the next version of that file.
 */
internal object ProviderWrites {
    private val pendingDocs: MutableMap<String, PendingDoc> =
        Collections.synchronizedMap(LinkedHashMap<String, PendingDoc>())

    private val handler: Handler by lazy {
        val thread = HandlerThread("beebeeb-provider-writes")
        thread.start()
        Handler(thread.looper)
    }

    private fun dir(context: Context): File = File(context.filesDir, "provider-writes").also { it.mkdirs() }

    fun createPending(context: Context, parentId: String?, name: String, mime: String): PendingDoc {
        val id = "pending:" + UUID.randomUUID()
        val file = File(dir(context), UUID.randomUUID().toString() + ".part")
        if (!file.exists()) file.createNewFile()
        val doc = PendingDoc(id, parentId, name, mime, file)
        pendingDocs[id] = doc
        return doc
    }

    fun pending(id: String): PendingDoc? = pendingDocs[id]

    fun pendingChildren(parentId: String?): List<PendingDoc> = synchronized(pendingDocs) {
        pendingDocs.values.filter { it.parentId == parentId }.toList()
    }

    fun removePending(id: String): PendingDoc? = pendingDocs.remove(id)

    /** How many files made in Files wait here, and their size: what the Sync row and the turn-off warning count. */
    fun pendingSummary(): Pair<Int, Long> = synchronized(pendingDocs) {
        var count = 0
        var bytes = 0L
        for (doc in pendingDocs.values) {
            count++
            bytes += runCatching { doc.file.length() }.getOrDefault(0L)
        }
        count to bytes
    }

    fun renamePending(id: String, newName: String) {
        synchronized(pendingDocs) {
            val current = pendingDocs[id] ?: return
            pendingDocs[id] = current.copy(name = newName)
        }
    }

    fun movePending(id: String, newParentId: String?) {
        synchronized(pendingDocs) {
            val current = pendingDocs[id] ?: return
            pendingDocs[id] = current.copy(parentId = newParentId)
        }
    }

    fun tempFile(context: Context, prefix: String): File =
        File(dir(context), "$prefix-" + UUID.randomUUID().toString() + ".part")

    fun discard(file: File) {
        runCatching { file.delete() }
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

    suspend fun copyExisting(c: LiveContext, id: String, target: File) {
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
                    if (bytes.isEmpty()) break
                    out.write(bytes)
                    offset += bytes.size.toLong()
                }
            }
        } finally {
            runCatching { reader.close() }
        }
    }

    suspend fun queueNew(context: Context, c: LiveContext, name: String, parentId: String?, file: File) {
        DriveLive.services.transfers.add(listOf(UploadSource.Picked(name) { file }), parentId)
        discard(file)
    }

    suspend fun queueReplacement(c: LiveContext, id: String, name: String, parentId: String?, file: File) {
        val live = DriveLive.services.transfers as? LiveTransfers ?: throw IOException("Uploads unavailable")
        val userId = c.userId ?: throw IOException("Locked")
        val staged = live.staging.stage(userId, UploadSource.Picked(name) { file })
        discard(file)
        try {
            live.enqueueStaged(staged.first, staged.second, parentId, id)
        } catch (e: Throwable) {
            live.staging.discard(userId, staged.first)
            throw e
        }
    }
}
