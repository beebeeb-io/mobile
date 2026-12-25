package io.beebeeb.drive.areas.add

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import io.beebeeb.drive.R
import io.beebeeb.drive.core.FileID
import io.beebeeb.drive.core.Services
import io.beebeeb.drive.core.UploadSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

/** Copies that wait for the encrypted upload, kept in the app's own storage under cache: add-picked and camera (DA-0415, DA-0418). */
internal object Staging {
    private fun dir(context: Context, prefix: String): File =
        File(File(context.cacheDir, "add-picked").apply { mkdirs() }, "$prefix-${UUID.randomUUID()}").apply { mkdirs() }

    fun cameraDir(context: Context): File = File(context.cacheDir, "camera").apply { mkdirs() }

    /** Keeps Android's permission for one picked file or folder, so the upload can still read it; false when it cannot be kept. */
    fun keep(context: Context, uri: Uri): Boolean = runCatching {
        context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        true
    }.getOrDefault(false)

    /** Copies one picked document to the app's own storage; null when it cannot be read. */
    suspend fun copy(context: Context, uri: Uri, name: String): File? = withContext(Dispatchers.IO) {
        runCatching {
            val target = File(dir(context, "file"), name.substringAfterLast('/').ifBlank { "File" })
            val input = context.contentResolver.openInputStream(uri) ?: return@runCatching null
            input.use { from -> target.outputStream().use { to -> from.copyTo(to) } }
            target
        }.getOrNull()
    }
}

/** DA-0480: one folder from Android's folder picker, with its folders, read first and then added into [folder]. */
internal object FolderImport {
    private data class Entry(val path: List<String>, val name: String, val file: File, val isFolder: Boolean)

    suspend fun run(context: Context, tree: Uri, folder: FileID?, services: Services) {
        val staging = File(context.cacheDir, "add-picked").apply { mkdirs() }
        val root = File(staging, "tree-${UUID.randomUUID()}").apply { mkdirs() }
        try {
            val copy = read(context, tree, root)
            // Nothing is made in the folder until every file has been read.
            val rootId = services.files.newFolder(services.transfers.freeName(copy.name, folder), folder).id
            val ids = mutableMapOf<List<String>, FileID>(emptyList<String>() to rootId)
            for (entry in copy.entries.filter { it.isFolder }.sortedBy { it.path.size }) {
                val parent = ids[entry.path] ?: rootId
                val made = services.files.newFolder(services.transfers.freeName(entry.name, parent), parent)
                ids[entry.path + entry.name] = made.id
            }
            for (entry in copy.entries.filterNot { it.isFolder }) {
                val target = ids[entry.path] ?: rootId
                services.transfers.add(listOf(UploadSource.Picked(entry.name) { entry.file }), target)
            }
        } catch (e: Throwable) {
            root.deleteRecursively()
            throw e
        }
    }

    private data class Copy(val name: String, val entries: List<Entry>)

    private suspend fun read(context: Context, tree: Uri, root: File): Copy = withContext(Dispatchers.IO) {
        val docId = DocumentsContract.getTreeDocumentId(tree)
        val name = docId.substringAfterLast(':').substringAfterLast('/')
            .ifBlank { context.getString(R.string.add_folder_generic) }
        val entries = mutableListOf<Entry>()
        walk(context, tree, docId, emptyList(), root, entries)
        Copy(name, entries)
    }

    private fun walk(
        context: Context,
        tree: Uri,
        docId: String,
        path: List<String>,
        dir: File,
        out: MutableList<Entry>,
    ) {
        val resolver: ContentResolver = context.contentResolver
        val columns = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
        )
        val rows = mutableListOf<Triple<String, String, String>>()
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId)
        val cursor = resolver.query(children, columns, null, null, null)
            ?: throw IllegalStateException(context.getString(R.string.add_could_not_read_folder))
        cursor.use { c ->
            while (c.moveToNext()) {
                val id = c.getString(0) ?: continue
                val name = c.getString(1) ?: continue
                val mime = c.getString(2) ?: ""
                rows += Triple(id, name, mime)
            }
        }
        for ((id, name, mime) in rows) {
            // Hidden files and shortcuts that could lead out of the folder are left out.
            if (name.startsWith(".")) continue
            if (mime == "application/vnd.android.provider.document.file.symlink") continue
            if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                val sub = File(dir, "d-${UUID.randomUUID()}").apply { mkdirs() }
                out += Entry(path, name, sub, true)
                walk(context, tree, id, path + name, sub, out)
            } else {
                val target = File(dir, "f-${UUID.randomUUID()}")
                val doc = DocumentsContract.buildDocumentUriUsingTree(tree, id)
                val stream = resolver.openInputStream(doc)
                    ?: throw IllegalStateException(context.getString(R.string.add_could_not_read_one, name))
                stream.use { from -> target.outputStream().use { to -> from.copyTo(to) } }
                out += Entry(path, name, target, false)
            }
        }
    }
}
