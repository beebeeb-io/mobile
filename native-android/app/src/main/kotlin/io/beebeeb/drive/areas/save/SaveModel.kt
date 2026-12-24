package io.beebeeb.drive.areas.save

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import io.beebeeb.drive.core.DriveError
import io.beebeeb.drive.core.FileID
import io.beebeeb.drive.core.FileItem
import io.beebeeb.drive.core.FilesService
import io.beebeeb.drive.core.PlanInfo
import io.beebeeb.kit.AkIcon
import java.io.File
import java.io.InputStream
import java.util.UUID

/** One item shared into Beebeeb, read from the other app's content address. */
data class SharedItem(
    val url: Uri,
    val name: String,
    /** Null when the other app would not say. */
    val size: Long?,
    val symbol: AkIcon,
)

/** A shared item copied into this app's own folder while saving runs. */
data class StagedFile(val name: String, val file: File, val size: Long)

/** Reads what another app sent: name, size and whether it can be opened, without keeping a copy. */
object ShareIn {
    /** The items of a SEND or SEND_MULTIPLE intent, or null when one of them cannot be read (DA-0907). */
    fun read(context: Context, intent: Intent): List<SharedItem>? {
        val urls = urlsOf(context, intent)
        if (urls.isEmpty()) return null
        val resolver = context.contentResolver
        val items = urls.mapIndexed { i, url ->
            var name: String? = null
            var size: Long? = null
            try {
                resolver.query(url, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
                    if (c.moveToFirst()) {
                        val nameAt = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (nameAt >= 0 && !c.isNull(nameAt)) name = c.getString(nameAt)
                        val sizeAt = c.getColumnIndex(OpenableColumns.SIZE)
                        if (sizeAt >= 0 && !c.isNull(sizeAt)) size = c.getLong(sizeAt)
                    }
                }
            } catch (_: Throwable) {
                // Fall back to the address below; opening it is the real test.
            }
            val opened = try {
                resolver.openInputStream(url)?.use { true } ?: false
            } catch (_: Throwable) {
                false
            }
            if (!opened) return null
            val clean = name?.trim()?.takeIf { it.isNotEmpty() } ?: url.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotEmpty() } ?: "file"
            SharedItem(url, clean, size?.takeIf { it >= 0 }, symbolFor(clean, resolver.getType(url)))
        }
        return items
    }

    private fun urlsOf(context: Context, intent: Intent): List<Uri> {
        val found = mutableListOf<Uri>()
        if (intent.action == Intent.ACTION_SEND_MULTIPLE) {
            @Suppress("DEPRECATION")
            intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)?.let { found.addAll(it) }
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)?.let { found.add(it) }
        }
        if (found.isEmpty()) {
            val clip = intent.clipData
            if (clip != null) for (i in 0 until clip.itemCount) clip.getItemAt(i).uri?.let { found.add(it) }
        }
        val own = setOf(context.packageName + ".fileprovider", context.packageName + ".documents")
        return found.filterNotNull().filter { it.scheme == "content" && it.authority?.substringAfter('@') !in own }.distinct()
    }
}

/** The tile of a shared item, from its name first and the other app's type second. */
fun symbolFor(name: String, mime: String?): AkIcon {
    return when (name.substringAfterLast('.', "").lowercase()) {
        "jpg", "jpeg", "png", "gif", "webp", "heic", "heif", "bmp", "tif", "tiff", "avif", "dng", "raw" -> AkIcon.Photo
        "mp4", "mov", "mkv", "webm", "avi", "m4v", "3gp" -> AkIcon.FileVideo
        "mp3", "m4a", "wav", "flac", "ogg", "aac", "opus" -> AkIcon.FileAudio
        "pdf" -> AkIcon.Doc
        "doc", "docx", "odt", "rtf" -> AkIcon.Doc
        "xls", "xlsx", "ods", "csv" -> AkIcon.Sheet
        "ppt", "pptx", "odp" -> AkIcon.FilePresentation
        "zip", "rar", "7z", "tar", "gz", "bz2", "xz" -> AkIcon.FileArchive
        "json", "xml", "html", "htm", "js", "ts", "kt", "kts", "java", "py", "go", "rs", "c", "h", "css", "sh" -> AkIcon.FileCode
        "txt", "md", "markdown", "log" -> AkIcon.Doc
        else -> when {
            mime == null -> AkIcon.File
            mime.startsWith("image/") -> AkIcon.Photo
            mime.startsWith("video/") -> AkIcon.FileVideo
            mime.startsWith("audio/") -> AkIcon.FileAudio
            mime == "application/pdf" -> AkIcon.Doc
            else -> AkIcon.File
        }
    }
}

/** The private folder holding the copies of the shared items while they are being saved. */
object SaveCache {
    private const val DIR = "save-staging"
    private const val OLD_MILLIS = 60 * 60 * 1000L

    fun root(context: Context): File = File(context.filesDir, DIR).apply { mkdirs() }

    /** A fresh folder for one save. */
    fun fresh(context: Context): File = File(root(context), UUID.randomUUID().toString()).apply { mkdirs() }

    /** Copies every shared item into [into]. Throws when one can no longer be opened. */
    fun copyAll(context: Context, items: List<SharedItem>, into: File, onOpened: () -> Unit = {}): List<StagedFile> {
        val resolver = context.contentResolver
        val inputs = ArrayList<Pair<SharedItem, InputStream>>(items.size)
        try {
            for (item in items) {
                val input = resolver.openInputStream(item.url) ?: throw DriveError(DriveError.Kind.Unreadable, "")
                inputs.add(item to input)
            }
            onOpened()
            val out = ArrayList<StagedFile>(items.size)
            for ((i, pair) in inputs.withIndex()) {
                val (item, input) = pair
                val target = File(into, "${i}_${safeName(item.name)}")
                input.use { src -> target.outputStream().use { dst -> src.copyTo(dst) } }
                out.add(StagedFile(item.name, target, target.length()))
            }
            return out
        } finally {
            for ((_, input) in inputs) runCatching { input.close() }
        }
    }

    /** A new copy of [file] in a folder of its own, for [io.beebeeb.drive.core.UploadSource.Picked]. */
    fun handOver(context: Context, file: File, name: String): File {
        val dir = File(root(context), "send/${UUID.randomUUID()}").apply { mkdirs() }
        val copy = File(dir, safeName(name))
        file.copyTo(copy, overwrite = true)
        return copy
    }

    /** Removes a save folder and all that is in it. */
    fun delete(dir: File?) {
        if (dir == null) return
        runCatching { dir.deleteRecursively() }
    }

    /** Leftovers of a save that was killed with the app. */
    fun sweep(context: Context) {
        val now = System.currentTimeMillis()
        runCatching {
            root(context).listFiles()?.forEach { f ->
                if (now - f.lastModified() > OLD_MILLIS) f.deleteRecursively()
            }
        }
    }

    private fun safeName(raw: String): String {
        val clean = raw.replace('/', '_').replace('\u0000', '_').trim().take(200)
        return clean.ifEmpty { "file" }
    }
}

/** The folders used before, by id only, to start in the last one and show Recent. */
object SaveRecents {
    private const val PREFS = "save_recents"
    private const val KEY_LAST = "last"
    private const val KEY_LIST = "folders"
    private const val MOST = 5
    private const val ROOT = "root"

    /** The folder used last, or null for Files itself. */
    fun last(context: Context): FileID? {
        val v = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_LAST, null)
        return v?.takeUnless { it == ROOT || it.isEmpty() }
    }

    /** Folder ids used before, newest first. */
    fun recentIds(context: Context): List<FileID> {
        val v = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_LIST, null) ?: return emptyList()
        return v.split(',').filter { it.isNotBlank() }
    }

    fun remember(context: Context, folder: FileID?) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val next = if (folder == null) emptyList() else (listOf(folder) + recentIds(context).filterNot { it == folder }).take(MOST)
        prefs.edit().putString(KEY_LAST, folder ?: ROOT).putString(KEY_LIST, next.joinToString(",")).apply()
    }
}

/** The space left as the server last reported it. */
fun PlanInfo.spaceLeft(): Long? = if (limit > 0) (limit - used).coerceAtLeast(0L) else null

/** True when the shared items certainly do not fit: only when every size is known (DA-0908b). */
fun PlanInfo.tooSmallFor(items: List<SharedItem>): Boolean {
    val left = spaceLeft() ?: return false
    if (items.isEmpty() || items.any { it.size == null }) return false
    return items.sumOf { it.size ?: 0L } > left
}

/** What a failed save shows: the storage-full page, the unreadable page or the general one. */
enum class SaveTrouble { Failed, StorageFull, Unreadable }

fun Throwable.asSaveTrouble(): SaveTrouble = when {
    this is DriveError && kind is DriveError.Kind.StorageFull -> SaveTrouble.StorageFull
    this is DriveError && kind is DriveError.Kind.Unreadable -> SaveTrouble.Unreadable
    else -> SaveTrouble.Failed
}

/** A folder row in the picker: its id and name, and how many items it holds. */
data class SaveFolder(val id: FileID, val name: String, val count: Int?)

/** Reads every folder of [parent] that can be chosen, paging until the end (a few pages at most). */
suspend fun loadSaveFolders(files: FilesService, parent: FileID?): List<SaveFolder> {
    val out = mutableListOf<SaveFolder>()
    var cursor: String? = null
    var pages = 0
    while (pages < 30) {
        val page = files.children(parent, io.beebeeb.drive.core.FileSort.Name, after = cursor)
        out.addAll(page.items.filter(::choosable).map { SaveFolder(it.id, it.name, it.itemCount) })
        cursor = page.next
        pages++
        if (cursor == null) break
    }
    return out
}

/** Backups, Trash and folders a service manages are not offered. */
fun choosable(item: FileItem): Boolean =
    item.isFolder && !item.readOnly && item.managedBy == null && !item.isBackupsRoot && item.trashed == null

/** Fetches the folder used last and builds the chain from Files down to it. Empty when it cannot be used. */
suspend fun lastFolderChain(files: FilesService, id: FileID?): List<FileItem> {
    if (id == null) return emptyList()
    val chain = ArrayList<FileItem>()
    var at: FileID? = id
    var guard = 0
    while (at != null && guard < 12) {
        val item = try {
            files.item(at)
        } catch (_: Throwable) {
            return emptyList()
        }
        if (!choosable(item)) return emptyList()
        chain.add(0, item)
        at = item.parent
        guard++
    }
    return chain
}
