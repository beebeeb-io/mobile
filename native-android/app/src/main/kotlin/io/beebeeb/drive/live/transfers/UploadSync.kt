package io.beebeeb.drive.live.transfers

import io.beebeeb.drive.core.ConflictChoice
import io.beebeeb.drive.core.DriveError
import io.beebeeb.drive.core.DriveError.Kind
import io.beebeeb.drive.core.FileID
import io.beebeeb.drive.core.FileItem
import io.beebeeb.drive.core.SyncProblem
import io.beebeeb.drive.core.UploadSource
import io.beebeeb.drive.core.UploadState
import io.beebeeb.drive.live.DriveErrors
import io.beebeeb.drive.live.files.KindOf
import io.beebeeb.drive.live.toDriveError
import java.io.File
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import uniffi.beebeeb_uniffi.AuthHttpRequest
import uniffi.beebeeb_uniffi.VersionData
import uniffi.beebeeb_uniffi.planAnswer

/**
 * The text editor's saves, the Files screens' sync problems, the choice between two versions, and what sharing hands
 * over for upload. Kotlin form of the iPhone's `LiveTransfers` parts that sit on top of the queue itself.
 */

/** Failed uploads and the two versions when the server and this phone have gone apart. */
internal suspend fun LiveTransfers.syncProblems(): List<SyncProblem> {
    val problems = mutableListOf<SyncProblem>()
    for (item in itemsFlow.value) {
        val failed = item.state as? UploadState.Failed ?: continue
        val conflict = conflictOf(item.id)
        problems += SyncProblem(
            id = item.id,
            name = item.name,
            reason = if (conflict == null) failed.error.text else "Changed in two places",
            conflict = conflict,
            kind = KindOf.of(item.name, null),
        )
    }
    return problems
}

private suspend fun LiveTransfers.conflictOf(id: String): SyncProblem.Conflict? {
    if (!synchronized(lock) { clashed.contains(id) }) return null
    val entry = rec?.waiting()?.firstOrNull { it.path == id } ?: return null
    val fileID = entry.fileID ?: return null
    val account = uid ?: return null
    val staged = staging.file(account, id)
    if (!staged.isFile) return null
    val remote = try {
        c.core { c.client.files().get(fileID) }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        return null
    }
    val modified = remote.modifiedAtMs ?: return null
    val mine = Instant.ofEpochMilli(staged.lastModified())
    val theirs = Instant.ofEpochMilli(modified)
    val now = Instant.now().epochSecond.toULong().coerceAtLeast(0uL)
    val mineSec = mine.epochSecond.coerceAtLeast(0L).toULong()
    val theirsSec = theirs.epochSecond.coerceAtLeast(0L).toULong()
    val state = try {
        c.core {
            c.client.files().conflictState(
                fileId = fileID,
                local = VersionData(version = id, modifiedAt = mineSec),
                remote = VersionData(version = remote.objectVersionId ?: "", modifiedAt = theirsSec),
                base = null,
                detectedAt = now,
                now = now,
            )
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        return null
    }
    if (state.status == "clean") return null
    shown[fileID] = remote.versionNumber ?: 1
    return SyncProblem.Conflict(
        mine = SyncProblem.Side(device = null, date = mine, size = staged.length()),
        theirs = SyncProblem.Side(device = "Another device", date = theirs, size = remote.sizeBytes.toLong()),
    )
}

/** nil = all. A version in conflict is never sent again by a retry: that would pick a side for the person. */
internal suspend fun LiveTransfers.retrySync(id: String?) {
    if (id != null) {
        if (synchronized(lock) { clashed.contains(id) }) {
            throw DriveError(Kind.Conflict, "Choose which version to keep first.", "upload_clash")
        }
        retryUpload(id)
        return
    }
    var failure: Throwable? = null
    for (item in itemsFlow.value) {
        if (synchronized(lock) { clashed.contains(item.id) }) continue
        if (item.state !is UploadState.Failed) continue
        try {
            retryUpload(item.id)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            if (failure == null) failure = e
        }
    }
    failure?.let { throw it }
}

/** Overwrite keeps this phone's version, Skip the other one, KeepBoth keeps the staged file as a new file. */
internal suspend fun LiveTransfers.settle(id: String, choice: ConflictChoice) {
    val records = rec
    val account = uid
    when (choice) {
        ConflictChoice.Skip -> dropUpload(id)
        ConflictChoice.Overwrite -> {
            val entry = records?.waiting()?.firstOrNull { it.path == id }
            if (entry == null || entry.fileID == null || !id.startsWith("v/")) {
                retryUpload(id)
            } else {
                val base = version(entry.fileID)
                if (shown[entry.fileID] != base) throw UploadErrors.moved()
                discardQueued(id)
                val moved = relocate(id, "v", base)
                retryUpload(moved)
            }
        }
        ConflictChoice.KeepBoth -> {
            ready()
            val entry = records?.waiting()?.firstOrNull { it.path == id }
            if (entry == null || account == null || !staging.file(account, id).isFile) throw UploadErrors.gone()
            val taken = lookup.taken(entry.parent, records, id)
            val name = lookup.keepBoth(entry.parent, entry.name, taken)
            discardQueued(id)
            val path = if (id.startsWith("v/")) relocate(id, "n") else id
            try {
                enqueueStaged(path, name, entry.parent, null)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                throw e.toDriveError()
            }
        }
    }
    synchronized(lock) { clashed.remove(id) }
    refresh()
}

/** The version the editor's last save was made from, when that save was sent. */
internal fun LiveTransfers.sentSave(id: FileID): Int? = sentSaves[id]

/** The saved text is no longer the newest: the server has a newer version than the one it was made from. */
internal fun LiveTransfers.outdated(id: FileID) {
    for (entry in rec?.waiting().orEmpty()) {
        if (entry.fileID == id && entry.path.startsWith("v/")) synchronized(lock) { clashed.add(entry.path) }
    }
}

/** The text of a file whose new version is still on its way, with the version it was made from. */
internal suspend fun LiveTransfers.waitingSave(id: FileID): Pair<String, Int>? {
    val account = uid ?: return null
    val entry = rec?.waiting()?.lastOrNull { it.fileID == id && it.path.startsWith("v/") } ?: return null
    if (synchronized(lock) { clashed.contains(entry.path) }) return null
    val base = baseOf(entry.path) ?: return null
    val file = staging.file(account, entry.path)
    if (!file.isFile) return null
    saves[id] = entry.path
    return file.absolutePath to base
}

/** A Drive file another app has edited: the next version of [id], made from version [base]. The source is never thrown away here. */
internal suspend fun LiveTransfers.replaceWith(file: File, name: String, id: FileID, folder: FileID?, base: Int) {
    ready()
    val records = rec ?: throw UploadErrors.locked()
    val account = uid ?: throw UploadErrors.locked()
    val staged = staging.stage(account, UploadSource.Picked(name) { file })
    val path = staging.markVersion(account, staged.first, base)
    try {
        enqueueStaged(path, staged.second, folder, id)
    } catch (e: CancellationException) {
        keep(path, folder, id)
        throw e
    } catch (e: Throwable) {
        val kind = e.toDriveError().kind
        if (kind == Kind.Conflict || kind == Kind.NotFound || kind == UploadErrors.someoneElse().kind) {
            // Changed or deleted somewhere else: both are kept.
            val new = staging.markNew(account, path)
            // In the records first, so it survives when this does not go through either.
            keep(new, folder, null)
            enqueueStaged(new, lookup.keepBoth(folder, staged.second, lookup.taken(folder, records, new)), folder, null)
        } else {
            keep(path, folder, id)
        }
    }
    refresh()
}

/** The editor's new version, queued like any other: True = sent, False = it waits in the uploads. */
internal suspend fun LiveTransfers.save(bytes: ByteArray, name: String, id: FileID, folder: FileID?, base: Int): Boolean {
    ready()
    val records = rec ?: throw UploadErrors.locked()
    val account = uid ?: throw UploadErrors.locked()
    val mark = clears.get()
    // A save that is still waiting is part of this one; its text stays until this one has taken its place.
    val earlier = saves[id]?.takeIf { path -> records.waiting().any { it.path == path } }
    if (earlier != null) discardQueued(earlier)
    var path = ""
    var sending: Long? = null
    try {
        val staged = staging.stage(account, UploadSource.Data(bytes, name))
        path = staged.first
        path = staging.markVersion(account, path, base)
        try {
            sending = enqueueStaged(path, staged.second, folder, id)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            val err = e.toDriveError()
            if (err.kind != Kind.Offline && err.kind != Kind.Unreachable) throw err
            if (clears.get() != mark) throw DriveErrors.silent
            keep(path, folder, id)
            sending = null
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        if (path.isNotEmpty()) staging.discard(account, path)
        if (earlier != null && account == uid) keep(earlier, folder, id)
        throw e.toDriveError()
    }
    saves[id] = path
    sentSaves.remove(id)
    if (earlier != null) forget(earlier)
    refresh()
    val queued = sending
    if (queued == null) {
        if (earlier != null) staging.discard(account, earlier)
        return false
    }
    var state: String? = null
    for (step in 0 until 200) {
        val service = up ?: break
        state = try {
            c.core { service.list().firstOrNull { it.id == queued }?.state }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }
        if (state == "succeeded") {
            refresh()
            if (earlier != null) staging.discard(account, earlier)
            return true
        }
        if (state != "queued" && state != "running" && state != "paused") break
        if (!network.online.value) break
        delay(300)
    }
    if (state == "queued" || state == "running" || state == "paused") {
        if (earlier != null) staging.discard(account, earlier)
        return false
    }
    // So that core's entry is known to drop.
    refresh()
    dropUpload(path)
    if (earlier != null) {
        keep(earlier, folder, id)
        saves[id] = earlier
    }
    if (version(id) != base) {
        if (earlier != null) synchronized(lock) { clashed.add(earlier) }
        throw DriveError(Kind.Conflict, "This file was changed somewhere else.", "conflict")
    }
    throw DriveError(Kind.Other, "Your changes could not be saved. Try again.", "save_failed")
}

/** A readable file another service made: moved in, queued, and removed once it is sent. */
internal suspend fun LiveTransfers.uploadFile(file: File, folder: FileID?): FileItem {
    ready()
    checkAllowed()
    forgetDone()
    val records = rec ?: throw UploadErrors.locked()
    val account = uid ?: throw UploadErrors.locked()
    // No question is asked here: both are kept.
    val name = freeNameFor(file.name, folder)
    val path = "n/${UUID.randomUUID()}/$name"
    val target = staging.file(account, path)
    val size: Long
    try {
        target.parentFile?.mkdirs()
        if (!file.renameTo(target)) {
            file.copyTo(target, overwrite = true)
            file.delete()
        }
        size = target.length()
        enqueueStaged(path, name, folder, null)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        staging.discard(account, path)
        throw e.toDriveError()
    }
    val fileID = records.waiting().firstOrNull { it.path == path }?.fileID ?: throw UploadErrors.gone()
    refresh()
    val now = Instant.now()
    return FileItem(
        id = fileID,
        name = name,
        parent = folder,
        size = size,
        modified = now,
        kind = KindOf.of(name, mimeOf(name)),
        waitingUpload = true,
        uploadID = path,
    )
}

/** Core's plan answer. No usable answer lets the upload queue: the server decides again. */
internal suspend fun LiveTransfers.checkAllowed() {
    suspend fun body(path: String): String? {
        val request = AuthHttpRequest(method = "GET", path = path, bodyJson = null, needsSession = true, confirmToken = null)
        val answer = try {
            c.send(request)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }
        return if (answer?.status?.toInt() == 200) answer.bodyJson else null
    }
    val document = body("/api/v1/onboarding")
    val subscription = body("/api/v1/billing/subscription")
    val answer = planAnswer(document, subscription) ?: return
    if (answer.mayUpload) return
    throw DriveError(
        if (answer.needsPlan) Kind.NeedsPlan else Kind.ReadOnly,
        answer.reason ?: "Uploads are paused on this account.",
        if (answer.needsPlan) "plan" else "read_only",
    )
}

/** Records a staged source that core has not seen yet. [replacing] = a new version of that file. */
private fun LiveTransfers.keep(path: String, folder: FileID?, replacing: FileID?) {
    val records = rec ?: return
    val account = uid ?: return
    val file = staging.file(account, path)
    val name = path.substringAfterLast('/')
    val size = if (file.isFile) file.length() else 0L
    records.remove(path)
    records.put(Waiting(path, name, folder, replacing, null, mimeOf(name), size))
}

/** Takes a row's upload out of core; staged chunks stay until the caller discards them. */
private suspend fun LiveTransfers.discardQueued(path: String) {
    revision.incrementAndGet()
    val core = coreOf(path) ?: return
    val service = up ?: return
    runCatching { c.core { service.cancel(core) } }
    synchronized(lock) { coreIDs.remove(path) }
}

/** Takes a saved upload's record away: its staged file is discarded by the caller when the new one took its place. */
private fun LiveTransfers.forget(path: String) {
    rec?.remove(path)
    synchronized(lock) { errors.remove(path) }
    revision.incrementAndGet()
}

private suspend fun LiveTransfers.version(id: FileID): Int =
    c.core { c.client.files().get(id).versionNumber ?: 1 }

/** Moves a staged source between "n/" and "v/" and moves its record with it; answers its new path. */
private suspend fun LiveTransfers.relocate(path: String, kind: String, base: Int? = null): String {
    val account = uid ?: throw UploadErrors.locked()
    val moved = when {
        kind == "v" && base != null -> staging.markVersion(account, path, base)
        else -> staging.markNew(account, path)
    }
    val records = rec
    if (records != null) {
        val entry = records.find(path)
        if (entry != null) {
            records.remove(path)
            records.put(entry.copy(path = moved))
        }
    }
    synchronized(lock) { coreIDs.remove(path) }
    return moved
}
