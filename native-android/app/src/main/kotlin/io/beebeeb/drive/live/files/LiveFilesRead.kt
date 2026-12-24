package io.beebeeb.drive.live.files

import android.content.Context
import io.beebeeb.drive.core.FileDetails
import io.beebeeb.drive.core.FileID
import io.beebeeb.drive.core.FileItem
import io.beebeeb.drive.core.FileKind
import io.beebeeb.drive.core.FileSort
import io.beebeeb.drive.core.FileVersion
import io.beebeeb.drive.core.FirstLoad
import io.beebeeb.drive.core.Page
import io.beebeeb.drive.core.ProofInfo
import io.beebeeb.drive.core.SearchFilter
import io.beebeeb.drive.core.SyncState
import io.beebeeb.drive.core.ThumbSize
import io.beebeeb.drive.live.LiveContext
import io.beebeeb.drive.live.toDriveError
import java.io.File
import java.time.Instant
import java.util.Collections
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import uniffi.beebeeb_uniffi.FileSortKind
import uniffi.beebeeb_uniffi.ImageCodecCallback
import uniffi.beebeeb_uniffi.SearchFilterKind

/**
 * The read half of Files: list, search, paths, pins, details, thumbnails and sync. Kotlin form of the iPhone's
 * `LiveFiles` read side, on top of [FileCore]. `LiveFiles` (the writer half, P19) owns a [LiveFilesRead] and
 * forwards these calls to it, so the screens still only see one [io.beebeeb.drive.core.FilesService].
 *
 * Every listing reads one page at a time from core's store (`childrenPage`), or one page at a time from the server
 * (`searchPage`, `listPage`). Nothing reads the whole drive into memory.
 */
class LiveFilesRead(private val c: LiveContext) {
    val core: FileCore = FileCore.of(c)

    /** Folders that changed (null = My files). */
    val changes: Flow<FileID?> get() = core.changes
    val syncState: StateFlow<SyncState> get() = core.syncState
    val firstLoad: StateFlow<FirstLoad?> get() = core.firstLoad

    /** The screen side (P19) sets the kit's secure prompt here for locked files and folders. */
    var askUnlock: (suspend (Set<FileID>) -> Boolean)?
        get() = core.askUnlock
        set(value) { core.askUnlock = value }

    /** P19's OfflineFiles sets where each file stands offline here. */
    var offlineOf: ((FileID) -> io.beebeeb.drive.core.OfflineState)?
        get() = core.offlineOf
        set(value) { core.offlineOf = value }

    // MARK: Lists

    /**
     * A folder's rows straight from core's store at once; a locked folder asks first. [after] is the cursor of
     * the previous page. When the store's first walk has not landed yet, an empty folder waits for it.
     */
    suspend fun children(of: FileID?, sort: FileSort, reversed: Boolean, after: String?): Page<FileItem> =
        children(of, sort, reversed, foldersFirst = true, after = after)

    suspend fun children(
        of: FileID?,
        sort: FileSort,
        reversed: Boolean,
        foldersFirst: Boolean,
        after: String?,
    ): Page<FileItem> {
        openFolder(of)
        val kind = sortKind(sort)
        if (!reversed && foldersFirst) {
            return hideLocked(core.children(of, kind, after, PAGE))
        }
        // Reversed or mixed folders: read this one folder page by page, arrange it, then hand out pages of it.
        val all = core.allPages(of, kind)
        val arranged = arrange(hideLocked(Page(all, null)).items, sort, reversed, foldersFirst)
        return slice(arranged, after)
    }

    /** As [children], with reversed false. */
    suspend fun children(of: FileID?, sort: FileSort, after: String?): Page<FileItem> =
        children(of, sort, false, after)

    /** The newest files of the whole drive, newest first. */
    suspend fun recent(): List<FileItem> = hideLockedItems(core.newest(RECENT))

    /**
     * Search in core's store, page by page; [after] is the cursor of the previous page. An empty query lists what
     * the filter allows. Locked folders' contents never appear.
     */
    suspend fun search(query: String, filter: SearchFilter, after: String?): Page<FileItem> {
        val kind = filterKind(filter)
        val inside = core.inLockedFolders()
        var cursor = after
        while (true) {
            val raw = core.page { files, store -> files.searchPage(store, query, kind, cursor, PAGE) }
            val items = core.itemsOf(raw).filter { it.id !in inside }
            if (items.isNotEmpty() || raw.next == null) return Page(items, raw.next)
            cursor = raw.next
        }
    }

    /** One row, from the store's record when already read, else the server's. */
    suspend fun item(id: FileID): FileItem = core.item(core.current(id))

    /** The folders above the item, top first, without the item itself. */
    suspend fun path(id: FileID): List<FileItem> {
        val chain = mutableListOf<FileItem>()
        val seen = HashSet<FileID>()
        var parent = core.known(id).parentId
        while (parent != null && seen.add(parent) && chain.size < 128) {
            val folder = core.known(parent)
            chain += core.item(folder)
            parent = folder.parentId
        }
        chain.reverse()
        return chain
    }

    /** The live rows of this screen's pins, in the order they were pinned. */
    suspend fun pins(): List<FileItem> {
        val out = mutableListOf<FileItem>()
        for (id in LiveDefaults.of(c.app).pinnedIds()) {
            val data = runCatching { core.known(id) }.getOrNull() ?: continue
            if (data.isTrashed) continue
            out += core.item(data)
        }
        return out
    }

    suspend fun refresh(folder: FileID?) {
        core.watch(folder)
        core.pull()
        if (core.remember(folder)) core.announce()
        core.rememberOnce(folder)
    }

    // MARK: Details and pictures

    suspend fun details(id: FileID): FileDetails {
        val data = core.current(id)
        val versions = try {
            c.core { c.client.files().versions(id) }.map {
                FileVersion(
                    id = it.id,
                    number = it.number,
                    date = Instant.ofEpochMilli(it.createdAtMs ?: 0L),
                    size = it.sizeBytes.toLong(),
                    device = null,
                    current = it.current,
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            throw e.toDriveError()
        }
        val place = data.storageCountry?.takeIf { it.isNotBlank() }?.let { code ->
            Locale.forLanguageTag(code).displayCountry.ifEmpty { code }
        } ?: "Europe"
        val proof = ProofInfo(
            cipher = "AES-256-GCM",
            chunks = data.chunkCount?.toInt() ?: 1,
            place = place,
        )
        return FileDetails(item = core.item(data), path = path(id), versions = versions, proof = proof)
    }

    /**
     * A row's picture from core's thumbnail cache, made on first ask from the device when the file is open here.
     * Null while locked, while the file has no thumbnail, or before the picture is ready.
     */
    suspend fun thumbnail(id: FileID, size: ThumbSize): ByteArray? {
        if (!core.isOpen(id)) return null
        val data = runCatching { core.known(id) }.getOrNull() ?: return null
        if (!data.hasThumbnail) return null
        val variant = when (size) {
            ThumbSize.Row -> "small"
            ThumbSize.Tile -> "medium"
            ThumbSize.Screen -> "large"
        }
        val number = data.versionNumber ?: 1
        return try {
            val path = c.core {
                val h = core.handles()
                val thumbs = h.thumbnails ?: return@core null
                val last = pictured.put(id, number)
                if (last != null && last != number) thumbs.clear()
                thumbs.get(id, data.nameEncrypted, variant)
            } ?: return null
            val file = File(path)
            if (!file.isFile) null else file.readBytes()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }
    }

    // MARK: Locks

    /** Asks the kit's prompt for a locked item or folder (with the locked folders above it). False = cancelled. */
    suspend fun unlock(id: FileID): Boolean = core.unlock(id)

    suspend fun setPinned(id: FileID, on: Boolean) {
        LiveDefaults.of(c.app).setPinned(id, on)
        core.announce()
    }

    suspend fun setLocked(id: FileID, on: Boolean) {
        val defaults = LiveDefaults.of(c.app)
        defaults.setLocked(id, on)
        if (!on) core.forgetUnlock(id)
        core.announce()
    }

    fun isOpen(id: FileID): Boolean = core.isOpen(id)

    fun forgetUnlock(id: FileID) = core.forgetUnlock(id)

    // MARK: Inside

    private val pictured = Collections.synchronizedMap(HashMap<FileID, Int>())

    /** A locked folder is opened once with one question; refused or cancelled, reading it throws Locked. */
    private suspend fun openFolder(folder: FileID?) {
        if (folder == null) return
        if (!core.isOpen(folder)) core.gate(folder)
        core.rememberOnce(folder)
    }

    private suspend fun hideLocked(page: Page<FileItem>): Page<FileItem> =
        Page(hideLockedItems(page.items), page.next)

    private suspend fun hideLockedItems(items: List<FileItem>): List<FileItem> {
        val inside = core.inLockedFolders()
        if (inside.isEmpty()) return items
        return items.filter { it.id !in inside }
    }

    private fun slice(all: List<FileItem>, after: String?): Page<FileItem> {
        val start = after?.toIntOrNull()?.coerceIn(0, all.size) ?: 0
        val end = minOf(start + PAGE.toInt(), all.size)
        val next = if (end < all.size) end.toString() else null
        return Page(all.subList(start, end), next)
    }

    private fun arrange(items: List<FileItem>, sort: FileSort, reversed: Boolean, foldersFirst: Boolean): List<FileItem> {
        val by: Comparator<FileItem> = when (sort) {
            FileSort.Name -> compareBy { it.name.lowercase(Locale.getDefault()) }
            FileSort.Modified -> compareByDescending<FileItem> { it.modified ?: Instant.EPOCH }
                .thenBy { it.name.lowercase(Locale.getDefault()) }
            FileSort.Size -> compareByDescending<FileItem> { it.size }
                .thenBy { it.name.lowercase(Locale.getDefault()) }
            FileSort.Kind -> compareBy<FileItem> { it.kind.ordinal }
                .thenBy { it.name.lowercase(Locale.getDefault()) }
        }
        val sorted = if (reversed) items.sortedWith(by.reversed()) else items.sortedWith(by)
        if (!foldersFirst) return sorted
        val folders = if (reversed) sorted.filter { it.isFolder }.reversed() else sorted.filter { it.isFolder }
        val files = if (reversed) sorted.filterNot { it.isFolder }.reversed() else sorted.filterNot { it.isFolder }
        return folders + files
    }

    private fun sortKind(sort: FileSort): FileSortKind = when (sort) {
        FileSort.Name -> FileSortKind.NAME
        FileSort.Modified -> FileSortKind.MODIFIED
        FileSort.Size -> FileSortKind.SIZE
        FileSort.Kind -> FileSortKind.KIND
    }

    private fun filterKind(filter: SearchFilter): SearchFilterKind = when (filter) {
        SearchFilter.All -> SearchFilterKind.ALL
        SearchFilter.Folders -> SearchFilterKind.FOLDERS
        SearchFilter.Photos -> SearchFilterKind.PHOTOS
        SearchFilter.Videos -> SearchFilterKind.VIDEOS
        SearchFilter.Documents -> SearchFilterKind.DOCUMENTS
    }

    private companion object {
        const val PAGE: UShort = 200u
        const val RECENT = 200
    }
}

/** The kind of a file by its name and type; folders are [FileKind.Folder] and set by the caller. */
internal object KindOf {
    fun of(name: String, mime: String?): FileKind {
        val ext = name.substringAfterLast('.', "").lowercase()
        val byMime = mime?.lowercase().orEmpty()
        if (byMime.startsWith("image/")) {
            return when (ext) {
                "dng", "cr2", "cr3", "nef", "arw", "raf", "orf", "rw2" -> FileKind.Raw
                "svg" -> FileKind.Svg
                else -> FileKind.Image
            }
        }
        if (byMime.startsWith("video/")) return FileKind.Video
        if (byMime.startsWith("audio/")) return FileKind.Audio
        if (byMime == "application/pdf") return FileKind.Pdf
        return when (ext) {
            "jpg", "jpeg", "png", "gif", "webp", "bmp", "heic", "heif", "tif", "tiff" -> FileKind.Image
            "dng", "cr2", "cr3", "nef", "arw", "raf", "orf", "rw2" -> FileKind.Raw
            "svg" -> FileKind.Svg
            "mp4", "mov", "m4v", "webm", "mkv", "avi", "3gp" -> FileKind.Video
            "mp3", "m4a", "wav", "flac", "aac", "ogg", "opus" -> FileKind.Audio
            "pdf" -> FileKind.Pdf
            "doc", "docx", "odt", "rtf" -> FileKind.Word
            "xls", "xlsx", "ods", "csv" -> FileKind.Excel
            "ppt", "pptx", "odp" -> FileKind.Powerpoint
            "md", "markdown" -> FileKind.Markdown
            "txt", "text" -> FileKind.Text
            "html", "htm" -> FileKind.Html
            "zip" -> FileKind.Zip
            "rar", "7z", "tar", "gz", "bz2", "xz" -> FileKind.Archive
            "kt", "kts", "java", "swift", "py", "js", "ts", "rs", "go", "c", "h", "cpp", "json", "xml", "yaml", "yml", "sh" -> FileKind.Code
            else -> FileKind.Other
        }
    }
}

/** Folders and files pinned or locked on this phone, in the app's private preferences. */
internal class LiveDefaults private constructor(prefs: android.content.SharedPreferences) {
    private val p = prefs

    fun isPinned(id: FileID): Boolean = p.getStringSet(KEY_PINS, emptySet()).orEmpty().contains(id)
    fun isLocked(id: FileID): Boolean = p.getStringSet(KEY_LOCKED, emptySet()).orEmpty().contains(id)
    fun lockedFiles(): List<FileID> = p.getStringSet(KEY_LOCKED, emptySet()).orEmpty().toList()
    fun pinnedIds(): List<FileID> = p.getStringSet(KEY_PINS, emptySet()).orEmpty().toList()

    fun setPinned(id: FileID, on: Boolean) = update(KEY_PINS, id, on)
    fun setLocked(id: FileID, on: Boolean) = update(KEY_LOCKED, id, on)

    private fun update(key: String, id: FileID, on: Boolean) {
        val set = p.getStringSet(key, emptySet()).orEmpty().toMutableSet()
        if (on) set.add(id) else set.remove(id)
        p.edit().putStringSet(key, set).apply()
    }

    companion object {
        private const val PREFS = "drive_live"
        private const val KEY_PINS = "pins"
        private const val KEY_LOCKED = "locked"

        @Volatile
        private var made: LiveDefaults? = null

        fun of(app: Context): LiveDefaults =
            made ?: synchronized(this) {
                made ?: LiveDefaults(app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)).also { made = it }
            }
    }
}

/** The stable sync device id of this phone, kept in the app's private preferences. */
internal object SyncDevice {
    private const val PREFS = "drive_sync"
    private const val KEY = "device_id"

    fun id(c: LiveContext): String {
        val p = c.app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        p.getString(KEY, null)?.let { return it }
        val fresh = UUID.randomUUID().toString().lowercase()
        p.edit().putString(KEY, fresh).apply()
        return fresh
    }
}

/** Core's thumbnail codec on this phone; pictures (P22) passes its own that encodes with ImageDecoder. */
internal object NoCodec : ImageCodecCallback {
    override fun encode(sourcePath: String, maxDimension: UInt, quality: Float, format: String): ByteArray? = null
}

/** What uploads (P20) keeps of a file still on its way, read by [FileCore.item] so a row can show it. */
internal object WaitingUploads {
    @Volatile
    private var waiting: Map<FileID, String> = emptyMap()

    fun of(id: FileID): String? = waiting[id]

    fun all(): Map<FileID, String> = waiting

    fun set(all: Map<FileID, String>) {
        waiting = all
    }
}
