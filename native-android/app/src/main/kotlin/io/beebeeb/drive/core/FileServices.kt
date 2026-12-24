package io.beebeeb.drive.core

import java.io.File
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/**
 * The files and folders of the drive. A screen calls only these methods, never the core underneath.
 *
 * Kotlin form of the Swift `FilesService`: `async throws` becomes `suspend fun` throwing [DriveError];
 * `AsyncStream` becomes [Flow]; a property a screen watches becomes [StateFlow].
 */
interface FilesService {
    /** Folders that changed (null = My files). Each read is a new stream. */
    val changes: Flow<FileID?>

    val syncState: StateFlow<SyncState>

    /**
     * The natural order of [sort] is A to Z, newest first, largest first, kind A to Z; [reversed] turns it round.
     * [after] is the cursor of the previous page; null for the first.
     */
    suspend fun children(of: FileID?, sort: FileSort, reversed: Boolean, after: String?): Page<FileItem>

    /** The newest files of the whole drive, newest first. */
    suspend fun recent(): List<FileItem>

    /** Asks the screen lock or the password for a locked item; false = cancelled. Until it succeeds, reading the item throws `.Locked`. */
    suspend fun unlock(id: FileID): Boolean

    suspend fun refresh(folder: FileID?)

    /** An empty query lists what the filter allows. */
    suspend fun search(query: String, filter: SearchFilter, after: String?): Page<FileItem>

    suspend fun item(id: FileID): FileItem

    /** The folders above the item, top first, without the item itself. */
    suspend fun path(id: FileID): List<FileItem>

    suspend fun pins(): List<FileItem>

    suspend fun newFolder(name: String, folder: FileID?): FileItem

    suspend fun rename(id: FileID, to: String)

    suspend fun move(ids: List<FileID>, to: FileID?)

    suspend fun duplicate(id: FileID)

    suspend fun setPinned(id: FileID, on: Boolean)

    suspend fun setLocked(id: FileID, on: Boolean)

    suspend fun setOffline(id: FileID, on: Boolean)

    /** [confirmToken]: the proof that moving a folder in Backups to Trash needs; nothing else takes one. */
    suspend fun trash(ids: List<FileID>, confirmToken: String? = null)

    suspend fun trashed(after: String?): Page<FileItem>

    suspend fun restore(ids: List<FileID>)

    suspend fun deleteForever(ids: List<FileID>)

    suspend fun emptyTrash()

    suspend fun details(id: FileID): FileDetails

    suspend fun restoreVersion(id: FileID, versionID: String)

    suspend fun thumbnail(id: FileID, size: ThumbSize): ByteArray?

    suspend fun exportCopy(ids: List<FileID>, zip: Boolean): List<File>

    /** The copies of [exportCopy] or [exportVersion] that are done with. */
    fun discardCopies(urls: List<File>) {}

    val firstLoad: StateFlow<FirstLoad?>

    /** Set while Trash is being emptied. */
    val emptying: StateFlow<TrashProgress?>

    suspend fun trashSummary(): TrashSummary

    /** As [children], with [foldersFirst] false mixing folders in with the files. */
    suspend fun children(of: FileID?, sort: FileSort, reversed: Boolean, foldersFirst: Boolean, after: String?): Page<FileItem>

    /** Everything kept available offline. */
    suspend fun offlineItems(): List<FileItem>

    /** A readable copy of an earlier version. */
    suspend fun exportVersion(id: FileID, versionID: String): File

    suspend fun syncProblems(): List<SyncProblem>

    /** null = all of them. */
    suspend fun retrySync(id: String?)

    /** `.Overwrite` keeps this phone's version, `.Skip` the other one. */
    suspend fun resolveSync(id: String, choice: ConflictChoice)

    /** As [children], with [reversed] false. */
    suspend fun children(of: FileID?, sort: FileSort, after: String?): Page<FileItem> =
        children(of, sort, false, after)
}

/**
 * Uploads and new files. Also takes in, by itself, the files an older install left waiting from the share sheet.
 */
interface TransfersService {
    val items: StateFlow<List<UploadItem>>

    val conflicts: StateFlow<List<UploadConflict>>

    /** [conflicts] is filled by the time this returns. A [UploadSource.File] URL may be readable only while the job runs. */
    suspend fun add(sources: List<UploadSource>, to: FileID?)

    /** [base] if no item in the folder has it, else the core's keep-both name for it. */
    suspend fun freeName(base: String, folder: FileID?): String

    /** [folder], or null (Files itself) when it is in Trash or gone. Throws when the server cannot be asked. */
    suspend fun usable(folder: FileID?): FileID?

    suspend fun newText(name: String, kind: FileKind, folder: FileID?): FileItem

    suspend fun pause(id: String)

    suspend fun resume(id: String)

    suspend fun cancel(id: String)

    suspend fun retry(id: String)

    suspend fun drop(id: String)

    suspend fun resolve(id: String, choice: ConflictChoice, all: Boolean)
}

/** Opening a file: download, decrypt, decode and the places inside a zip. */
interface PreviewService {
    /** Download and decrypt progress (0 to 1) of what is being opened. */
    val progress: StateFlow<Map<FileID, Double>>

    /** Pictures [open] gave smaller than the file; [openOriginal] gives the file itself. */
    val reduced: StateFlow<Set<FileID>>

    suspend fun open(id: FileID): PreviewContent

    suspend fun openOriginal(id: FileID): PreviewContent

    fun close(id: FileID)

    fun prefetch(ids: List<FileID>)

    /** Throws `.Conflict` when the file changed since `baseVersion`. */
    suspend fun saveText(document: TextDocument): TextDocument

    /** The version a save made here became once it was sent: not one of somebody else. */
    fun sentVersion(id: FileID): String?

    /** What was typed and not saved, kept encrypted on this phone until it is saved or discarded; null removes it. */
    fun keepDraft(draft: TextDocument?, of: FileID)

    fun draft(of: FileID): TextDocument?

    suspend fun extract(entry: ArchiveEntry, from: FileID, to: FileID?)

    suspend fun openEntry(entry: ArchiveEntry, from: FileID): File

    /** Takes everything out, keeping the archive's folders; the core's limits are checked before anything is written. */
    suspend fun extractAll(from: FileID, to: FileID?)

    /** What the file itself says: camera, size in pixels, where it came from. */
    suspend fun mediaInfo(id: FileID): MediaInfo
}
