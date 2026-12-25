package io.beebeeb.drive.provider

import android.app.AuthenticationRequiredException
import android.content.Context
import android.content.res.AssetFileDescriptor
import android.graphics.Point
import android.os.Bundle
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import android.provider.DocumentsProvider
import android.database.Cursor
import android.database.MatrixCursor
import io.beebeeb.account.AccountState
import io.beebeeb.drive.R
import io.beebeeb.drive.core.ThumbSize
import io.beebeeb.drive.live.DriveLive
import io.beebeeb.drive.live.LiveContext
import io.beebeeb.drive.live.files.FileCore
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import uniffi.beebeeb_uniffi.DownloadData
import uniffi.beebeeb_uniffi.FileProviderItemData
import uniffi.beebeeb_uniffi.FileProviderServiceHandle

/**
 * Beebeeb in Android's file picker and in the Files app.
 *
 * The provider is off until the switch in the settings turns it on. Reading streams through P21's range reader via
 * `openProxyFileDescriptor`; writing goes into a private file and is handed to the sealed upload queue when the
 * descriptor is closed.
 */
class BeebeebDocumentsProvider : DocumentsProvider() {
    override fun onCreate(): Boolean = true

    private fun ctx(): Context = context ?: throw FileNotFoundException("Unavailable")

    private inline fun <T> guarded(block: () -> T): T {
        return try {
            block()
        } catch (e: AuthenticationRequiredException) {
            throw e
        } catch (e: FileNotFoundException) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw FileNotFoundException(e.message ?: "Unavailable")
        }
    }

    private fun <T> live(block: suspend (LiveContext, FileProviderServiceHandle) -> T): T {
        val context = ctx()
        return runBlocking {
            ProviderGate.ready(context)
            val c = DriveLive.context
            withContext(c.io) {
                val service = ProviderHub.service(context, c)
                block(c, service)
            }
        }
    }

    override fun queryRoots(projection: Array<String>?): Cursor {
        val cursor = MatrixCursor(ROOT_PROJECTION)
        // Never a reason to leave Beebeeb out of the picker: only a signed-out account has no root to show.
        val signedOut = runCatching {
            DriveLive.context.account.state.value is AccountState.SignedOut
        }.getOrDefault(true)
        if (signedOut) return cursor
        cursor.addRow(
            arrayOf<Any?>(
                ProviderContract.ROOT_ID,
                "Beebeeb Drive",
                null,
                R.mipmap.ic_launcher,
                DocumentsContract.Root.FLAG_SUPPORTS_CREATE or
                    DocumentsContract.Root.FLAG_SUPPORTS_IS_CHILD or
                    DocumentsContract.Root.FLAG_SUPPORTS_SEARCH,
                null,
                ProviderContract.ROOT_DOC_ID,
                "*/*",
            )
        )
        return cursor
    }

    override fun queryDocument(documentId: String, projection: Array<String>?): Cursor = guarded {
        live { c, service ->
            if (ProviderContract.isRoot(documentId)) {
                return@live cursorOf(rootDocumentRow())
            }
            if (ProviderContract.staleRoot(documentId)) throw FileNotFoundException("No such document")
            ProviderWrites.pending(documentId)?.let { p ->
                return@live cursorOf(
                    pendingRow(p.id, p.name, p.mime)
                )
            }
            val item = c.core { service.item(documentId) } ?: throw FileNotFoundException("No such document")
            val locked = ProviderBackups.isProtected(c, service, item.id)
            cursorOf(itemRow(item, locked))
        }
    }

    override fun queryChildDocuments(
        parentDocumentId: String,
        projection: Array<String>?,
        sortOrder: String?,
    ): Cursor = guarded {
        queryChildren(parentDocumentId)
    }

    override fun queryChildDocuments(
        parentDocumentId: String,
        projection: Array<String>?,
        queryArgs: Bundle?,
    ): Cursor = guarded {
        queryChildren(parentDocumentId)
    }

    private fun queryChildren(parentDocumentId: String): Cursor {
        val context = ctx()
        return live { c, service ->
            if (ProviderContract.staleRoot(parentDocumentId)) throw FileNotFoundException("No such document")
            val parent = ProviderContract.parentIdOf(parentDocumentId)
            val items = c.core { service.children(parent) }
            val cursor = MatrixCursor(DOC_PROJECTION)
            for (item in items) {
                val locked = ProviderBackups.isProtected(c, service, item.id)
                cursor.addRow(itemRow(item, locked))
            }
            for (p in ProviderWrites.pendingChildren(parent)) {
                cursor.addRow(pendingRow(p.id, p.name, p.mime))
            }
            cursor.setNotificationUri(
                context.contentResolver,
                DocumentsContract.buildChildDocumentsUri(ProviderContract.authority(context), parentDocumentId),
            )
            cursor
        }
    }

    override fun querySearchDocuments(rootId: String, query: String, projection: Array<String>?): Cursor = guarded {
        live { c, service ->
            val needle = query.trim().lowercase()
            val cursor = MatrixCursor(DOC_PROJECTION)
            if (needle.isEmpty() || rootId != ProviderContract.ROOT_ID) return@live cursor
            val queue = ArrayDeque<String?>()
            val folders = HashSet<String>()
            queue.add(null)
            var visited = 0
            while (queue.isNotEmpty() && visited < 500) {
                val parent = queue.removeFirst()
                val items = c.core { service.children(parent) }
                for (item in items) {
                    if (visited >= 500) break
                    visited++
                    if (item.name.lowercase().contains(needle)) {
                        val locked = ProviderBackups.isProtected(c, service, item.id)
                        cursor.addRow(itemRow(item, locked))
                    }
                    if (item.isFolder && folders.add(item.id)) queue.add(item.id)
                }
            }
            cursor
        }
    }

    override fun openDocument(
        documentId: String,
        mode: String,
        cancellationSignal: CancellationSignal?,
    ): ParcelFileDescriptor = guarded {
        if (ProviderContract.staleRoot(documentId)) throw FileNotFoundException("No such document")
        val context = ctx()
        val write = mode.contains('w')
        val truncate = mode.contains('t') || mode == "w"
        runBlocking {
            ProviderGate.ready(context)
            val c = DriveLive.context
            withContext(c.io) {
                if (write) {
                    val service = ProviderHub.service(context, c)
                    openWrite(context, c, service, documentId, truncate)
                } else {
                    openRead(context, c, documentId, cancellationSignal)
                }
            }
        }
    }

    private suspend fun openRead(
        context: Context,
        c: LiveContext,
        documentId: String,
        cancellationSignal: CancellationSignal?,
    ): ParcelFileDescriptor {
        ProviderWrites.pending(documentId)?.let { p ->
            if (!p.file.isFile) throw FileNotFoundException("No such document")
            return ParcelFileDescriptor.open(p.file, ParcelFileDescriptor.MODE_READ_ONLY)
        }
        val service = ProviderHub.service(context, c)
        val data = downloadOf(c, service, documentId)
        val handles = FileCore.of(c).handles()
        val reader = c.core { handles.downloads.rangeReader(data) }
        if (cancellationSignal?.isCanceled == true) {
            runCatching { reader.close() }
            throw FileNotFoundException("Cancelled")
        }
        cancellationSignal?.setOnCancelListener { runCatching { reader.close() } }
        val size = data.sizeBytes.toLongSafe()
        val callback = ProviderRangeCallback(reader, size)
        try {
            val storage = context.getSystemService(Context.STORAGE_SERVICE) as? StorageManager
                ?: throw IOException("Unavailable")
            return storage.openProxyFileDescriptor(
                ParcelFileDescriptor.MODE_READ_ONLY,
                callback,
                ProviderWrites.readHandler,
            ) ?: throw IOException("Unavailable")
        } catch (e: Exception) {
            runCatching { reader.close() }
            throw FileNotFoundException(e.message ?: "Unavailable")
        }
    }

    private suspend fun openWrite(
        context: Context,
        c: LiveContext,
        service: FileProviderServiceHandle,
        documentId: String,
        truncate: Boolean,
    ): ParcelFileDescriptor {
        ProviderWrites.pending(documentId)?.let { p ->
            if (!p.file.parentFile!!.exists()) p.file.parentFile!!.mkdirs()
            if (truncate && p.file.exists()) p.file.delete()
            if (!p.file.exists()) p.file.createNewFile()
            val stamp = p.file.lastModified() to p.file.length()
            return try {
                ProviderWrites.openPfd(p.file, truncate) { error ->
                    val unchanged = !truncate && p.replacing != null && p.file.isFile &&
                        (p.file.lastModified() to p.file.length()) == stamp
                    ProviderWrites.onClosed(context, c, p, error, unchanged)
                }
            } catch (e: Exception) {
                ProviderWrites.deletePending(documentId)
                throw e
            }
        }
        val item = c.core { service.item(documentId) } ?: throw FileNotFoundException("No such document")
        if (item.isFolder) throw FileNotFoundException("Is a directory")
        if (ProviderBackups.isProtected(c, service, item.id)) throw FileNotFoundException("Read only")
        val file = ProviderWrites.tempFile(context, c, "edit")
        try {
            // The version that is being edited, fixed at opening: unknown counts as the first, so core refuses it over a newer one and both are kept.
            val base = if (truncate) {
                runCatching { FileCore.of(c).current(documentId).versionNumber }.getOrNull() ?: 1
            } else {
                ProviderWrites.copyExisting(c, documentId, file)
            }
            if (!file.exists()) file.createNewFile()
            val doc = ProviderWrites.createEdit(
                context,
                c,
                file,
                item.parentId,
                item.name,
                item.mimeType ?: "application/octet-stream",
                documentId,
                base,
            )
            val stamp = file.lastModified() to file.length()
            return ProviderWrites.openPfd(file, truncate) { error ->
                val unchanged = !truncate && file.isFile && (file.lastModified() to file.length()) == stamp
                ProviderWrites.onClosed(context, c, doc, error, unchanged)
            }
        } catch (e: Exception) {
            ProviderWrites.discard(file)
            throw e
        }
    }

    override fun openDocumentThumbnail(
        documentId: String,
        sizeHint: Point,
        cancellationSignal: CancellationSignal?,
    ): AssetFileDescriptor? = guarded {
        live { c, service ->
            if (ProviderContract.isRoot(documentId) || ProviderWrites.pending(documentId) != null) {
                return@live null
            }
            val item = c.core { service.item(documentId) }
            if (item == null || item.isFolder) return@live null
            val bytes = ProviderThumbnails.load(ctx(), documentId) ?: return@live null
            val file = File(ctx().cacheDir, "provider-thumb-" + UUID.randomUUID())
            try {
                file.writeBytes(bytes)
                val pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
                val length = bytes.size.toLong()
                file.delete()
                AssetFileDescriptor(pfd, 0L, length)
            } catch (e: Exception) {
                WorkerCleanup.delete(file)
                null
            }
        }
    }

    override fun createDocument(parentDocumentId: String, mimeType: String, displayName: String): String = guarded {
        val context = ctx()
        runBlocking {
            ProviderGate.ready(context)
            val c = DriveLive.context
            withContext(c.io) {
                val service = ProviderHub.service(context, c)
                val parent = ProviderContract.parentIdOf(parentDocumentId)
                if (parent != null && ProviderBackups.isProtected(c, service, parent)) throw FileNotFoundException("Read only")
                ProviderConflicts.check(c, service, parent, displayName, null)
                val created = if (mimeType == DocumentsContract.Document.MIME_TYPE_DIR) {
                    c.core { service.createFolder(displayName, parent) }.id
                } else {
                    ProviderWrites.createPending(context, c, parent, displayName, mimeType).id
                }
                ProviderContract.notifyChildren(context, parent)
                created
            }
        }
    }

    override fun deleteDocument(documentId: String) = guarded {
        val context = ctx()
        runBlocking {
            ProviderGate.ready(context)
            val c = DriveLive.context
            withContext(c.io) {
                val pending = ProviderWrites.deletePending(documentId)
                if (pending != null) {
                    ProviderContract.notifyChildren(context, pending.parentId)
                    return@withContext
                }
                val service = ProviderHub.service(context, c)
                val item = c.core { service.item(documentId) }
                c.core { service.delete(documentId) }
                ProviderContract.notifyChildren(context, item?.parentId)
            }
        }
    }

    override fun removeDocument(documentId: String, parentDocumentId: String) = guarded {
        val context = ctx()
        runBlocking {
            ProviderGate.ready(context)
            val c = DriveLive.context
            withContext(c.io) {
                val pending = ProviderWrites.deletePending(documentId)
                if (pending != null) {
                    ProviderContract.notifyChildren(context, pending.parentId)
                    return@withContext
                }
                val service = ProviderHub.service(context, c)
                val item = c.core { service.item(documentId) }
                c.core { service.delete(documentId) }
                ProviderContract.notifyChildren(context, item?.parentId)
            }
        }
    }

    override fun renameDocument(documentId: String, displayName: String): String = guarded {
        val context = ctx()
        runBlocking {
            ProviderGate.ready(context)
            val c = DriveLive.context
            withContext(c.io) {
                val pending = ProviderWrites.pending(documentId)
                if (pending != null) {
                    ProviderConflicts.check(c, ProviderHub.service(context, c), pending.parentId, displayName, documentId)
                    ProviderWrites.renamePending(documentId, displayName)
                    ProviderContract.notifyChildren(context, pending.parentId)
                    return@withContext documentId
                }
                val service = ProviderHub.service(context, c)
                val item = c.core { service.item(documentId) } ?: throw FileNotFoundException("No such document")
                ProviderConflicts.check(c, service, item.parentId, displayName, documentId)
                val renamed = c.core { service.modify(documentId, displayName, false, null) }.id
                ProviderContract.notifyChildren(context, item.parentId)
                renamed
            }
        }
    }

    override fun moveDocument(
        documentId: String,
        sourceParentDocumentId: String,
        targetParentDocumentId: String,
    ): String = guarded {
        val context = ctx()
        runBlocking {
            ProviderGate.ready(context)
            val c = DriveLive.context
            withContext(c.io) {
                val target = ProviderContract.parentIdOf(targetParentDocumentId)
                val pending = ProviderWrites.pending(documentId)
                if (pending != null) {
                    if (target != null && ProviderBackups.isProtected(c, ProviderHub.service(context, c), target)) {
                        throw FileNotFoundException("Read only")
                    }
                    ProviderConflicts.check(c, ProviderHub.service(context, c), target, pending.name, documentId)
                    ProviderWrites.movePending(documentId, target)
                    ProviderContract.notifyChildren(context, pending.parentId)
                    ProviderContract.notifyChildren(context, target)
                    return@withContext documentId
                }
                val service = ProviderHub.service(context, c)
                val item = c.core { service.item(documentId) } ?: throw FileNotFoundException("No such document")
                ProviderConflicts.check(c, service, target, item.name, documentId)
                val moved = c.core { service.modify(documentId, null, true, target) }.id
                ProviderContract.notifyChildren(context, item.parentId)
                ProviderContract.notifyChildren(context, target)
                moved
            }
        }
    }

    override fun isChildDocument(parentDocumentId: String, documentId: String): Boolean = guarded {
        val context = ctx()
        runBlocking {
            ProviderGate.ready(context)
            val c = DriveLive.context
            withContext(c.io) {
                if (ProviderContract.staleRoot(parentDocumentId) || ProviderContract.staleRoot(documentId)) {
                    return@withContext false
                }
                if (ProviderContract.isRoot(parentDocumentId)) return@withContext true
                ProviderWrites.pending(documentId)?.let { p ->
                    return@withContext p.parentId == parentDocumentId
                }
                val service = ProviderHub.service(context, c)
                var at: String? = documentId
                var depth = 0
                while (at != null && depth < 128) {
                    val cur: String = at ?: break
                    if (cur == parentDocumentId) return@withContext true
                    if (cur == ProviderContract.ROOT_DOC_ID) return@withContext false
                    val item = c.core { service.item(cur) } ?: return@withContext false
                    at = item.parentId
                    depth++
                }
                false
            }
        }
    }

    private suspend fun downloadOf(
        c: LiveContext,
        service: FileProviderServiceHandle,
        id: String,
    ): DownloadData {
        val item = c.core { service.item(id) } ?: throw FileNotFoundException("No such document")
        if (item.isFolder) throw FileNotFoundException("Is a directory")
        val d = FileCore.of(c).current(id)
        if (d.isFolder) throw FileNotFoundException("Is a directory")
        val chunk = d.chunkSizeBytes ?: throw FileNotFoundException("Unavailable")
        val count = d.chunkCount ?: throw FileNotFoundException("Unavailable")
        val version = d.objectVersionId ?: throw FileNotFoundException("Unavailable")
        return DownloadData(
            fileId = d.id,
            nameEncrypted = d.nameEncrypted,
            sizeBytes = d.sizeBytes,
            chunkSizeBytes = chunk,
            chunkCount = count,
            objectVersionId = version,
            sharedWithMe = d.sharedRootId != null,
        )
    }

    private fun cursorOf(row: Array<Any?>): Cursor {
        val cursor = MatrixCursor(DOC_PROJECTION)
        cursor.addRow(row)
        return cursor
    }

    private fun rootDocumentRow(): Array<Any?> = arrayOf(
        ProviderContract.ROOT_DOC_ID,
        "Beebeeb Drive",
        DocumentsContract.Document.MIME_TYPE_DIR,
        0L,
        0L,
        DocumentsContract.Document.FLAG_DIR_SUPPORTS_CREATE,
    )

    private fun pendingRow(id: String, name: String, mime: String): Array<Any?> = arrayOf(
        id,
        name,
        if (mime.isEmpty()) "application/octet-stream" else mime,
        0L,
        null,
        DocumentsContract.Document.FLAG_SUPPORTS_WRITE or
            DocumentsContract.Document.FLAG_SUPPORTS_RENAME or
            DocumentsContract.Document.FLAG_SUPPORTS_DELETE or
            DocumentsContract.Document.FLAG_SUPPORTS_REMOVE,
    )

    private fun itemRow(item: FileProviderItemData, locked: Boolean): Array<Any?> {
        val folder = item.isFolder
        val name = if (item.nameUndecryptable || item.name.isEmpty()) {
            if (folder) "Encrypted folder" else "Encrypted file"
        } else {
            item.name
        }
        val mime = if (folder) {
            DocumentsContract.Document.MIME_TYPE_DIR
        } else {
            item.mimeType ?: "application/octet-stream"
        }
        return arrayOf(
            item.id,
            name,
            mime,
            if (folder) 0L else item.sizeBytes.toLongSafe(),
            null,
            flagsOf(item, locked),
        )
    }

    private fun flagsOf(item: FileProviderItemData, locked: Boolean): Int {
        var flags = if (item.isFolder) {
            DocumentsContract.Document.FLAG_DIR_SUPPORTS_CREATE or
                DocumentsContract.Document.FLAG_SUPPORTS_RENAME or
                DocumentsContract.Document.FLAG_SUPPORTS_MOVE or
                DocumentsContract.Document.FLAG_SUPPORTS_DELETE or
                DocumentsContract.Document.FLAG_SUPPORTS_REMOVE
        } else {
            DocumentsContract.Document.FLAG_SUPPORTS_WRITE or
                DocumentsContract.Document.FLAG_SUPPORTS_RENAME or
                DocumentsContract.Document.FLAG_SUPPORTS_MOVE or
                DocumentsContract.Document.FLAG_SUPPORTS_DELETE or
                DocumentsContract.Document.FLAG_SUPPORTS_REMOVE
        }
        if (!item.isFolder && hasPreviewMime(item.mimeType)) {
            flags = flags or DocumentsContract.Document.FLAG_SUPPORTS_THUMBNAIL
        }
        if (locked) {
            // A device's backup is written by that device's own backup alone, so another app is never offered to save here.
            val blocked = DocumentsContract.Document.FLAG_DIR_SUPPORTS_CREATE or
                DocumentsContract.Document.FLAG_SUPPORTS_WRITE or
                DocumentsContract.Document.FLAG_SUPPORTS_RENAME or
                DocumentsContract.Document.FLAG_SUPPORTS_MOVE or
                DocumentsContract.Document.FLAG_SUPPORTS_DELETE or
                DocumentsContract.Document.FLAG_SUPPORTS_REMOVE
            flags = flags and blocked.inv()
        }
        return flags
    }

    private fun hasPreviewMime(mime: String?): Boolean {
        if (mime == null) return false
        return mime.startsWith("image/") || mime.startsWith("video/") || mime == "application/pdf"
    }

    private object WorkerCleanup {
        fun delete(file: File) {
            runCatching { file.delete() }
        }
    }

    companion object {
        private val ROOT_PROJECTION = arrayOf(
            DocumentsContract.Root.COLUMN_ROOT_ID,
            DocumentsContract.Root.COLUMN_TITLE,
            DocumentsContract.Root.COLUMN_SUMMARY,
            DocumentsContract.Root.COLUMN_ICON,
            DocumentsContract.Root.COLUMN_FLAGS,
            DocumentsContract.Root.COLUMN_AVAILABLE_BYTES,
            DocumentsContract.Root.COLUMN_DOCUMENT_ID,
            DocumentsContract.Root.COLUMN_MIME_TYPES,
        )

        private val DOC_PROJECTION = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED,
            DocumentsContract.Document.COLUMN_FLAGS,
        )
    }
}
