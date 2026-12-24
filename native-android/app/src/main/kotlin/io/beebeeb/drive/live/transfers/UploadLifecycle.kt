package io.beebeeb.drive.live.transfers

import io.beebeeb.drive.core.DriveError.Kind
import io.beebeeb.drive.core.UploadItem
import io.beebeeb.drive.live.files.FileCore
import io.beebeeb.drive.live.files.WaitingUploads
import io.beebeeb.drive.live.toDriveError
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import uniffi.beebeeb_uniffi.NetworkSignal
import uniffi.beebeeb_uniffi.UploadServiceHandle

/** Opening, restoring after a restart, closing and signing out; and the loops that move core's queue forward. */

/** One opening at a time: a second one waits and then finds the queue open. */
internal suspend fun LiveTransfers.open() {
    opening.withLock { openOnce() }
}

private suspend fun LiveTransfers.openOnce() {
    if (up != null) return
    val account = c.userId ?: return
    val mark = clears.get()
    val dir = File(c.userDir(account), "uploads").also { it.mkdirs() }
    val records = UploadRecords(dir)
    val handles = try {
        FileCore.of(c).handles()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        return
    }
    if (clears.get() != mark || c.userId != account) return
    uid = account
    rec = records
    staging.sources(account)
    lookup.sweep(account, records)
    // The account can have gone in the meantime: its queue is not the next one's.
    if (clears.get() != mark || c.userId != account) return
    // Only now may a screen add files: the sweep would take a source that is just being staged.
    up = handles.uploads
    ev = handles.uploads.events()
    val before = clears.get()
    try {
        restore(records, handles.uploads, account)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
    }
    if (clears.get() != before || up == null) return
    refresh()
    if (loopJob?.isActive != true) {
        loopJob = scope.launch { sendLoop() }
        tickJob = scope.launch {
            while (currentCoroutineContext().isActive) {
                delay(1000)
                runCatching { refresh() }
            }
        }
    }
}

private suspend fun LiveTransfers.restore(records: UploadRecords, service: UploadServiceHandle, account: String) {
    val list = c.core { service.list() }
    // What a killed app left running would otherwise wait out its lease of eleven minutes.
    for (u in list) {
        if (u.state != "running") continue
        try {
            c.core {
                service.pause(u.id)
                service.resume(u.id)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
        }
    }
    val byID = list.associateBy { it.id }
    for (entry in records.waiting().toList()) {
        val u = entry.uploadID?.let { byID[it] }
        val alive = u != null && u.state != "cancelled" && (entry.fileID == null || u.fileId == entry.fileID)
        if (alive) continue
        if (!staging.file(account, entry.path).isFile) {
            records.remove(entry.path)
            continue
        }
        try {
            requeueEntry(entry)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
        }
    }
    for (held in records.held().toList()) {
        if (!staging.file(account, held.path).isFile) {
            records.removeHeld(held.path)
            continue
        }
        try {
            askFor(held.path)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
        }
    }
}

internal suspend fun LiveTransfers.close() {
    clears.incrementAndGet()
    loopJob?.cancel()
    tickJob?.cancel()
    loopJob = null
    tickJob = null
    up = null
    ev = null
    rec = null
    uid = null
    backgroundWanted = false
    synchronized(lock) {
        preparing.clear()
        done.clear()
        finished.clear()
        coreIDs.clear()
        full.clear()
        clashed.clear()
        errors.clear()
        queueing.clear()
        moving.clear()
        backed.clear()
    }
    lookedUp = null
    originals = emptyMap()
    saves.clear()
    sentSaves.clear()
    shown.clear()
    revision.incrementAndGet()
    itemsFlow.value = emptyList()
    conflictsFlow.value = emptyList()
    WaitingUploads.set(emptyMap())
    UploadNotifications.cancel(c.app)
    runCatching { UploadBackground.stop(c.app) }
}

internal suspend fun LiveTransfers.clearAll(): Boolean {
    clears.incrementAndGet()
    val account = c.userId ?: uid
    transport.cancelAll()
    runCatching { close() }
    if (account != null) deleteFor(account)
    return true
}

internal suspend fun LiveTransfers.onRevoked(account: String) {
    if (account == uid || account == c.userId) runCatching { clearAll() } else runCatching { deleteFor(account) }
}

private fun LiveTransfers.deleteFor(account: String) {
    runCatching { File(c.userDir(account), "uploads").deleteRecursively() }
    runCatching { File(c.stagingDir(account), "uploads").deleteRecursively() }
}

internal suspend fun LiveTransfers.sendLoop() {
    var failures = 0
    var wasOnline = false
    var savesAsked = 0L
    while (currentCoroutineContext().isActive) {
        val service = up ?: break
        val online = network.online.value
        try {
            val now = android.os.SystemClock.elapsedRealtime()
            if (online && (!wasOnline || now - savesAsked > 30_000)) {
                savesAsked = now
                queueSaves()
            }
            if (online && !wasOnline) {
                try {
                    publish(service)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                }
            }
            wasOnline = online
            processFinished()
            if (!active(itemsFlow.value)) {
                failures = 0
                delay(400)
                continue
            }
            val signal = if (network.onMobileData.value) NetworkSignal.CELLULAR else NetworkSignal.WIFI
            val sent = if (online) sendNext(service, signal) else 0u
            drainEvents(service)
            refresh()
            processFinished()
            failures = 0
            if (sent == 0u) delay(1000)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            failures = minOf(failures + 1, 6)
            delay(minOf(1L shl minOf(failures, 5), 30L) * 1000L)
        }
        if (up == null) break
    }
}

/** Texts saved without a connection wait here, unknown to core: they are queued when it is back, and asked again every 30 seconds. */
private suspend fun LiveTransfers.queueSaves() {
    val records = rec ?: return
    val account = uid ?: return
    for (entry in records.waiting().toList()) {
        if (entry.uploadID != null || !entry.path.startsWith("v/") || entry.fileID == null) continue
        if (synchronized(lock) { queueing.contains(entry.path) }) continue
        val known = synchronized(lock) { errors[entry.path] }
        if (known != null && !waitsForLater(known) && known.kind != Kind.Other) continue
        if (!staging.file(account, entry.path).isFile) continue
        try {
            requeueEntry(entry)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            val err = e.toDriveError()
            synchronized(lock) { if (waitsForLater(err)) errors.remove(entry.path) else errors[entry.path] = err }
        }
    }
}

/** Runs upload steps for a background job until nothing is left or [shouldStop]. True when work remains. */
internal suspend fun LiveTransfers.drainInBackground(shouldStop: () -> Boolean, onUpdate: (List<UploadItem>) -> Unit): Boolean {
    // The process can have been started for this work: the session opens a moment later.
    var waited = 0
    while (up == null && waited < 60 && !shouldStop()) {
        delay(500)
        waited++
    }
    // Still signed in means that there can be work left; signed out means there is none.
    if (up == null) return c.userId != null
    var failures = 0
    var wasOnline = false
    runCatching { refresh() }
    onUpdate(itemsFlow.value)
    while (!shouldStop()) {
        val service = up ?: break
        if (!network.online.value) {
            if (failures++ > 3) break
            delay(1000)
            continue
        }
        try {
            if (!wasOnline) {
                try {
                    publish(service)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                }
            }
            wasOnline = true
            val signal = if (network.onMobileData.value) NetworkSignal.CELLULAR else NetworkSignal.WIFI
            val sent = if (active(itemsFlow.value)) sendNext(service, signal) else 0u
            drainEvents(service)
            refresh()
            processFinished()
            onUpdate(itemsFlow.value)
            if (!active(itemsFlow.value)) return false
            if (sent == 0u) delay(if (failures++ < 2) 1000 else 3000) else failures = 0
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            if (failures++ > 4) break
            delay(2000)
        }
    }
    return active(itemsFlow.value)
}

private suspend fun LiveTransfers.drainEvents(service: UploadServiceHandle) {
    val stream = ev ?: return
    while (true) {
        val event = try {
            c.core { stream.next(1uL) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        } ?: break
        if (event.kind == "quota_full") synchronized(lock) { full.add(event.id) }
    }
}
