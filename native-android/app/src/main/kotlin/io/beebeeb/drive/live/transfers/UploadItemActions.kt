package io.beebeeb.drive.live.transfers

import io.beebeeb.drive.core.FileID
import io.beebeeb.drive.core.FileItem
import io.beebeeb.drive.core.FileKind
import io.beebeeb.drive.core.UploadSource
import io.beebeeb.drive.live.toDriveError
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import uniffi.beebeeb_uniffi.UploadData

/** New texts, free names, and the row buttons pause, resume, retry and drop. */

internal suspend fun LiveTransfers.createText(name: String, kind: FileKind, folder: FileID?): FileItem {
    ready()
    val records = rec ?: throw UploadErrors.locked()
    val account = uid ?: throw UploadErrors.locked()
    if (!network.online.value) throw UploadErrors.offline()
    val clean = UploadStaging.safeName(name)
    val title = if (clean.contains('.')) clean.substringBeforeLast('.') else clean
    val body = if (kind == FileKind.Markdown) "# $title\n\n" else "\n"
    val staged = staging.stage(account, UploadSource.Data(body.toByteArray(Charsets.UTF_8), clean))
    val path = staged.first
    forgetDone()
    val id = try {
        enqueueStaged(path, staged.second, folder, null)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        staging.discard(account, path)
        records.remove(path)
        throw e.toDriveError()
    }
    refresh()
    var sent: UploadData? = null
    var last: UploadData? = null
    for (step in 0 until 200) {
        val service = up ?: break
        val now = try {
            c.core { service.list().firstOrNull { it.id == id } }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }
        if (now == null) break
        last = now
        if (now.state == "succeeded") {
            sent = now
            break
        }
        if (now.state == "failed" || now.state == "cancelled") break
        delay(300)
    }
    val done = sent
    if (done != null) {
        val data = try {
            c.core { c.client.files().get(done.fileId) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            dropUpload(path)
            throw e.toDriveError()
        }
        records.remove(path)
        synchronized(lock) { this.done.removeAll { it.id == path } }
        refresh()
        val now = Instant.now()
        return FileItem(
            id = data.id,
            name = staged.second,
            parent = folder,
            size = data.sizeBytes.toLong(),
            created = now,
            modified = now,
            kind = kind,
            versionID = data.versionNumber?.toString(),
        )
    }
    val state = last?.state
    if (state == null || state == "queued" || state == "running" || state == "paused") throw UploadErrors.waiting(staged.second)
    dropUpload(path)
    throw UploadErrors.notCreated()
}

internal suspend fun LiveTransfers.freeNameFor(base: String, folder: FileID?): String {
    val taken = lookup.taken(folder, rec, null, conflictsFlow.value.filter { it.folder == folder }.map { it.name })
    if (taken.none { foldName(it) == foldName(base) }) return base
    return lookup.keepBoth(folder, base, taken)
}

internal suspend fun LiveTransfers.usableFolder(folder: FileID?): FileID? = lookup.usable(folder)

internal suspend fun LiveTransfers.pauseUpload(id: String) {
    val service = ready()
    val core = coreOf(id) ?: return
    c.core { service.pause(core) }
    refresh()
}

internal suspend fun LiveTransfers.resumeUpload(id: String) {
    val service = ready()
    val core = coreOf(id) ?: return
    c.core { service.resume(core) }
    refresh()
}

internal suspend fun LiveTransfers.dropUpload(id: String) {
    val account = uid
    val records = rec
    synchronized(lock) {
        preparing.removeAll { it.id == id }
        done.removeAll { it.id == id }
        errors.remove(id)
        clashed.remove(id)
    }
    val core = coreOf(id)
    val service = up
    if (core != null && service != null) runCatching { c.core { service.cancel(core) } }
    if (core != null) synchronized(lock) {
        coreIDs.remove(id)
        full.remove(core)
    }
    if (records != null) {
        val entry = records.find(id)
        records.remove(id)
        records.removeHeld(id)
        if (entry != null && account != null) staging.discard(account, entry.path)
    }
    conflictsFlow.value = conflictsFlow.value.filterNot { it.id == id }
    revision.incrementAndGet()
    refresh()
}

internal suspend fun LiveTransfers.retryUpload(id: String) {
    val service = ready()
    val records = rec ?: return
    val account = uid ?: return
    if (synchronized(lock) { queueing.contains(id) }) return
    val core = coreOf(id)
    if (core != null) {
        val last = try {
            c.core { service.list().firstOrNull { it.id == core }?.lastError.orEmpty() }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            ""
        }
        val kept = !id.startsWith("core-") && staging.file(account, id).isFile
        if (!kept || last.contains("completion") || last.contains("426")) {
            val started = try {
                c.core { service.retry(core) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                false
            }
            if (started) {
                synchronized(lock) {
                    errors.remove(id)
                    clashed.remove(id)
                    full.remove(core)
                }
                revision.incrementAndGet()
                refresh()
                return
            }
        }
        synchronized(lock) { full.remove(core) }
    }
    if (id.startsWith("core-")) {
        refresh()
        return
    }
    val entry = records.find(id) ?: throw UploadErrors.gone()
    if (!staging.file(account, entry.path).isFile) {
        val gone = UploadErrors.gone()
        synchronized(lock) { errors[id] = gone }
        refresh()
        throw gone
    }
    if (core != null) runCatching { c.core { service.cancel(core) } }
    revision.incrementAndGet()
    try {
        requeueEntry(entry)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        val err = e.toDriveError()
        synchronized(lock) { errors[id] = err }
        refresh()
        throw err
    }
    synchronized(lock) {
        errors.remove(id)
        clashed.remove(id)
    }
    refresh()
}
