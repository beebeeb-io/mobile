package io.beebeeb.drive.live.transfers

import io.beebeeb.drive.core.ConflictChoice
import io.beebeeb.drive.core.DriveError
import io.beebeeb.drive.core.DriveError.Kind
import io.beebeeb.drive.core.FileID
import io.beebeeb.drive.core.UploadConflict
import io.beebeeb.drive.core.UploadItem
import io.beebeeb.drive.core.UploadSource
import io.beebeeb.drive.core.UploadState
import io.beebeeb.drive.live.DriveErrors
import io.beebeeb.drive.live.toDriveError
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.CancellationException
import uniffi.beebeeb_uniffi.UploadEnqueueData
import uniffi.beebeeb_uniffi.UploadReplacementData

/** Adding files, asking about names that exist, and the choices on a conflict. */

internal suspend fun LiveTransfers.addAll(sources: List<UploadSource>, folder: FileID?) {
    ready()
    val records = rec ?: throw UploadErrors.locked()
    val account = uid ?: throw UploadErrors.locked()
    val mark = clears.get()
    forgetDone()
    val rows = sources.map { UploadItem(UUID.randomUUID().toString(), staging.nameOf(it), folder, 0.0, UploadState.Preparing, null) }
    synchronized(lock) { preparing.addAll(rows) }
    refresh()
    var failure: DriveError? = null
    for ((index, source) in sources.withIndex()) {
        val row = rows[index]
        if (clears.get() != mark) throw DriveErrors.silent
        var path: String? = null
        try {
            if (synchronized(lock) { preparing.none { it.id == row.id } }) continue
            val staged = staging.stage(account, source)
            path = staged.first
            val name = staged.second
            if (synchronized(lock) { preparing.none { it.id == row.id } }) {
                staging.discard(account, path)
                continue
            }
            val clash = lookup.clash(name, folder)
            if (clash != null) {
                records.setHeld(Held(path, name, folder, clash, null))
                askFor(path)
            } else {
                val taken = lookup.taken(folder, records, path)
                val finalName = if (taken.any { foldName(it) == foldName(name) }) lookup.keepBoth(folder, name, taken) else name
                enqueueStaged(path, finalName, folder, null)
            }
        } catch (e: CancellationException) {
            // Stopped: none of the rows of this call may stay behind on 'Preparing'.
            synchronized(lock) { preparing.removeAll { p -> rows.any { it.id == p.id } } }
            throw e
        } catch (e: Throwable) {
            if (clears.get() != mark) throw DriveErrors.silent
            val err = e.toDriveError()
            val kept = path
            if (kept != null) {
                // A camera photo or scan is the only copy: keep it as a failed row so Try again can send it.
                if (err.kind == Kind.Offline || err.kind == Kind.Unreachable || err.kind is Kind.WaitSeconds) {
                    synchronized(lock) { errors[kept] = err }
                    runCatching { records.put(Waiting(kept, staging.nameOf(source), folder, null, null, mimeOf(staging.nameOf(source)), staging.file(account, kept).length())) }
                } else if (clashHeld(records, kept)) {
                    // Held for the person's choice; the record stands.
                } else {
                    staging.discard(account, kept)
                }
            }
            if (failure == null) failure = err
        } finally {
            synchronized(lock) { preparing.removeAll { it.id == row.id } }
            runCatching { refresh() }
        }
    }
    refresh()
    failure?.let { throw it }
}

/** Reads the existing file a held name clashes with and puts the choice on [LiveTransfers.conflicts]. */
internal suspend fun LiveTransfers.askFor(path: String) {
    val records = rec ?: return
    val account = uid ?: return
    val held = records.held().firstOrNull { it.path == path } ?: return
    val data = try {
        c.core { c.client.files().get(held.existing) }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        null
    }
    // The question stays, also when the other file cannot be looked up now: this can be the only copy.
    if (records.held().none { it.path == path }) return
    val updated = held.copy(version = data?.let { it.versionNumber ?: 1 })
    records.setHeld(updated)
    val file = staging.file(account, path)
    val conflict = UploadConflict(
        id = path,
        name = updated.name,
        folder = updated.folder,
        newSize = if (file.isFile) file.length() else null,
        existingSize = data?.sizeBytes?.toLong(),
        newDate = if (file.isFile) Instant.ofEpochMilli(file.lastModified()) else null,
        existingDate = data?.modifiedAtMs?.let { Instant.ofEpochMilli(it) },
        existingDevice = null,
    )
    conflictsFlow.value = conflictsFlow.value.filterNot { it.id == path } + conflict
}

/** Puts a staged file into core's queue, as a new file or as the next version of [replacing]. */
internal suspend fun LiveTransfers.enqueueStaged(path: String, name: String, folder: FileID?, replacing: FileID?): Long {
    val service = up ?: throw UploadErrors.locked()
    val records = rec ?: throw UploadErrors.locked()
    val account = uid ?: throw UploadErrors.locked()
    val source = staging.file(account, path)
    if (!source.isFile) throw UploadErrors.gone()
    val bytes = source.length()
    val mime = mimeOf(name)
    synchronized(lock) {
        queueing.add(path)
        revision.incrementAndGet()
    }
    try {
        val id = if (replacing != null) {
            val file = c.core { c.client.files().get(replacing) }
            val base = baseOf(path) ?: file.versionNumber ?: 1
            val data = UploadReplacementData(
                sourcePath = source.absolutePath,
                name = file.name,
                mimeType = file.mimeType ?: mime,
                fileId = replacing,
                baseVersionNumber = base,
                currentNameEncrypted = file.nameEncrypted,
            )
            try {
                c.core { service.enqueueReplacement(data).also { records.put(Waiting(path, name, folder, replacing, it, mime, bytes)) } }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                val err = e.toDriveError()
                throw when (err.kind) {
                    Kind.Conflict, Kind.Refused, Kind.Unreadable -> UploadErrors.someoneElse()
                    else -> err
                }
            }
        } else {
            val data = UploadEnqueueData(
                sourcePath = source.absolutePath,
                name = name,
                mimeType = mime,
                parentId = folder,
                sharedFolderId = null,
            )
            c.core { service.enqueue(data).also { records.put(Waiting(path, name, folder, null, it, mime, bytes)) } }
        }
        val fileId = try {
            c.core { service.list().lastOrNull { it.id == id }?.fileId }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }
        records.put(Waiting(path, name, folder, fileId, id, mime, bytes))
        synchronized(lock) {
            errors.remove(path)
            clashed.remove(path)
            coreIDs[path] = id
        }
        revision.incrementAndGet()
        return id
    } finally {
        synchronized(lock) { queueing.remove(path) }
    }
}

/** Queues a waiting entry again: as a new version when its file is still there, else as a new file. */
internal suspend fun LiveTransfers.requeueEntry(entry: Waiting) {
    val records = rec ?: throw UploadErrors.locked()
    val account = uid ?: throw UploadErrors.locked()
    if (!staging.file(account, entry.path).isFile) throw UploadErrors.gone()
    if (entry.path.startsWith("v/") && entry.fileID != null) {
        try {
            enqueueStaged(entry.path, entry.name, entry.parent, entry.fileID)
            return
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            val err = e.toDriveError()
            val still = lookup.trashed(entry.fileID)
            if (waitsForLater(err) || still != null) throw err
        }
    }
    var path = entry.path
    if (path.startsWith("v/")) path = staging.markNew(account, path)
    val folder = try {
        lookup.usable(entry.parent)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        entry.parent
    }
    val taken = lookup.taken(folder, records, path, conflictsFlow.value.filter { it.folder == folder }.map { it.name })
    val name = if (taken.any { foldName(it) == foldName(entry.name) }) lookup.keepBoth(folder, entry.name, taken) else entry.name
    records.remove(entry.path)
    records.put(Waiting(path, name, folder, null, null, entry.mimeType, staging.file(account, path).length()))
    enqueueStaged(path, name, folder, null)
}

private fun clashHeld(records: UploadRecords, path: String): Boolean = records.held().any { it.path == path }

internal fun waitsForLater(err: DriveError): Boolean = when (err.kind) {
    Kind.Locked, Kind.SignedOut, Kind.NeedsPassword, Kind.Offline, Kind.Unreachable -> true
    is Kind.WaitSeconds -> true
    else -> false
}

internal suspend fun LiveTransfers.resolveConflict(id: String, choice: ConflictChoice, all: Boolean) {
    ready()
    val records = rec ?: return
    val account = uid ?: return
    var movedAgain = false
    var failure: DriveError? = null
    ops.lock()
    try {
        val targets = conflictsFlow.value.filter { all || it.id == id }.map { it.id }
        for (path in targets) {
            val held = records.held().firstOrNull { it.path == path } ?: continue
            try {
                when (choice) {
                    ConflictChoice.Skip -> {
                        staging.discard(account, path)
                        records.remove(path)
                        records.removeHeld(path)
                        conflictsFlow.value = conflictsFlow.value.filterNot { it.id == path }
                    }
                    ConflictChoice.KeepBoth -> {
                        val taken = lookup.taken(held.folder, records, path)
                        val name = if (taken.any { foldName(it) == foldName(held.name) }) {
                            lookup.keepBoth(held.folder, held.name, taken)
                        } else {
                            held.name
                        }
                        enqueueStaged(path, name, held.folder, null)
                        records.removeHeld(path)
                        conflictsFlow.value = conflictsFlow.value.filterNot { it.id == path }
                    }
                    ConflictChoice.Overwrite -> {
                        val existing = c.core { c.client.files().get(held.existing) }
                        val base = existing.versionNumber ?: 1
                        if (base != held.version) {
                            records.setHeld(held.copy(version = base))
                            askFor(path)
                            movedAgain = true
                            continue
                        }
                        val versionPath = staging.markVersion(account, path, base)
                        records.remove(path)
                        synchronized(lock) { queueing.add(versionPath) }
                        val size = staging.file(account, versionPath).length()
                        records.put(Waiting(versionPath, held.name, held.folder, held.existing, null, mimeOf(held.name), size))
                        try {
                            enqueueStaged(versionPath, held.name, held.folder, held.existing)
                        } catch (e: CancellationException) {
                            synchronized(lock) { queueing.remove(versionPath) }
                            throw e
                        } catch (e: Throwable) {
                            // The held entry still remembers the file under its old path; a second record would send it by itself.
                            synchronized(lock) { queueing.remove(versionPath) }
                            records.remove(versionPath)
                            runCatching { staging.markNew(account, versionPath) }
                            throw e
                        }
                        records.removeHeld(path)
                        conflictsFlow.value = conflictsFlow.value.filterNot { it.id == path }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                failure = e.toDriveError()
                break
            }
        }
    } finally {
        ops.unlock()
    }
    refresh()
    failure?.let { throw it }
    if (movedAgain) throw UploadErrors.moved()
}
