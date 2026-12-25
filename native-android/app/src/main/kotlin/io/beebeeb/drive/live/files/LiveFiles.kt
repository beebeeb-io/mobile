package io.beebeeb.drive.live.files

import io.beebeeb.drive.core.ConflictChoice
import io.beebeeb.drive.core.FileID
import io.beebeeb.drive.core.FileItem
import io.beebeeb.drive.core.FileKind
import io.beebeeb.drive.core.FileSort
import io.beebeeb.drive.core.FilesService
import io.beebeeb.drive.core.FirstLoad
import io.beebeeb.drive.core.OfflineState
import io.beebeeb.drive.core.Page
import io.beebeeb.drive.core.SearchFilter
import io.beebeeb.drive.core.SyncProblem
import io.beebeeb.drive.core.SyncState
import io.beebeeb.drive.core.ThumbSize
import io.beebeeb.drive.core.TrashProgress
import io.beebeeb.drive.core.TrashSummary
import io.beebeeb.drive.live.DriveLive
import io.beebeeb.drive.live.LiveContext
import io.beebeeb.drive.live.preview.LivePreview
import io.beebeeb.drive.live.preview.safeName
import io.beebeeb.drive.live.transfers.LiveTransfers
import io.beebeeb.drive.live.transfers.retrySync
import io.beebeeb.drive.live.transfers.settle
import io.beebeeb.drive.live.transfers.syncProblems
import java.io.File
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/**
 * Files for the screens: the read side (P18), the write side and kept copies (P19) behind one [FilesService]. The
 * screens call only this; nothing outside `live/files` sees core handles.
 */
internal class LiveFiles(
    private val c: LiveContext,
) : FilesService {
    private val core = FileCore.of(c)
    private val read = LiveFilesRead(c)
    private val offline = OfflineFiles(c, core)
    private val writes = FileChanges(c, core, offline)

    // P20 owns sync problems; the single transfers object of the running app is reached through DriveLive.
    private val transfers: LiveTransfers
        get() = DriveLive.services.transfers as? LiveTransfers
            ?: error("DriveLive.services.transfers is not a LiveTransfers")

    override val changes: Flow<FileID?> get() = read.changes
    override val syncState: StateFlow<SyncState> get() = read.syncState
    override val firstLoad: StateFlow<FirstLoad?> get() = read.firstLoad
    override val emptying: StateFlow<TrashProgress?> get() = writes.emptying

    var askUnlock: (suspend (Set<FileID>) -> Boolean)?
        get() = read.askUnlock
        set(value) {
            read.askUnlock = value
        }

    var offlineOf: ((FileID) -> OfflineState)?
        get() = core.offlineOf
        set(value) {
            core.offlineOf = value
        }

    // MARK: Reading

    override suspend fun children(
        of: FileID?,
        sort: FileSort,
        reversed: Boolean,
        after: String?,
    ): Page<FileItem> = read.children(of, sort, reversed, after)

    override suspend fun children(
        of: FileID?,
        sort: FileSort,
        reversed: Boolean,
        foldersFirst: Boolean,
        after: String?,
    ): Page<FileItem> = read.children(of, sort, reversed, foldersFirst, after)

    override suspend fun children(of: FileID?, sort: FileSort, after: String?): Page<FileItem> =
        read.children(of, sort, after)

    override suspend fun recent(): List<FileItem> = read.recent()

    override suspend fun unlock(id: FileID): Boolean = read.unlock(id)

    override suspend fun refresh(folder: FileID?) = read.refresh(folder)

    override suspend fun search(query: String, filter: SearchFilter, after: String?): Page<FileItem> =
        read.search(query, filter, after)

    override suspend fun item(id: FileID): FileItem = read.item(id)

    override suspend fun path(id: FileID): List<FileItem> = read.path(id)

    override suspend fun pins(): List<FileItem> = read.pins()

    override suspend fun setPinned(id: FileID, on: Boolean) = read.setPinned(id, on)

    override suspend fun setLocked(id: FileID, on: Boolean) = read.setLocked(id, on)

    override suspend fun details(id: FileID) = read.details(id)

    override suspend fun thumbnail(id: FileID, size: ThumbSize): ByteArray? = read.thumbnail(id, size)

    // MARK: Changing

    override suspend fun newFolder(name: String, folder: FileID?): FileItem = writes.newFolder(name, folder)

    override suspend fun rename(id: FileID, to: String) = writes.rename(id, to)

    override suspend fun move(ids: List<FileID>, to: FileID?) = writes.move(ids, to)

    override suspend fun duplicate(id: FileID) = writes.duplicate(id)

    override suspend fun setOffline(id: FileID, on: Boolean) = offline.setOffline(id, on)

    override suspend fun trash(ids: List<FileID>, confirmToken: String?) = writes.trash(ids, confirmToken)

    override suspend fun trashed(after: String?): Page<FileItem> = writes.trashed(after)

    override suspend fun restore(ids: List<FileID>) = writes.restore(ids)

    override suspend fun deleteForever(ids: List<FileID>) = writes.deleteForever(ids)

    override suspend fun emptyTrash() = writes.emptyTrash()

    override suspend fun restoreVersion(id: FileID, versionID: String) = writes.restoreVersion(id, versionID)

    // MARK: Copies and offline

    override suspend fun exportCopy(ids: List<FileID>, zip: Boolean): List<File> = writes.exportCopy(ids, zip)

    override fun discardCopies(urls: List<File>) = writes.discardCopies(urls)

    override suspend fun trashSummary(): TrashSummary = writes.trashSummary()

    override suspend fun offlineItems(): List<FileItem> = offline.offlineItems()

    /** What the preview service opens when the network is away: the row and its kept copy written on demand. */
    suspend fun offlineKept(id: FileID): LivePreview.OfflineKept? {
        val item = offline.keptItem(id) ?: return null
        return LivePreview.OfflineKept(item) {
            val dir = File(File(c.cacheDir(), "open"), id)
            dir.mkdirs()
            val destination = File(dir, safeName(item.name))
            if (!offline.openKeptCopy(id, destination)) {
                destination.delete()
                throw io.beebeeb.drive.core.DriveError(
                    io.beebeeb.drive.core.DriveError.Kind.Offline,
                    "This file is not available offline.",
                    "offline",
                )
            }
            destination
        }
    }

    override suspend fun exportVersion(id: FileID, versionID: String): File = writes.exportVersion(id, versionID)

    // MARK: Sync problems

    override suspend fun syncProblems(): List<SyncProblem> = transfers.syncProblems()

    override suspend fun retrySync(id: String?) = transfers.retrySync(id)

    override suspend fun resolveSync(id: String, choice: ConflictChoice) = transfers.settle(id, choice)
}
