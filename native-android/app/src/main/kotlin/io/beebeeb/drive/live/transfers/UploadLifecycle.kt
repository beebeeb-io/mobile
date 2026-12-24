package io.beebeeb.drive.live.transfers

import io.beebeeb.drive.core.UploadItem
import io.beebeeb.drive.live.files.FileCore
import io.beebeeb.drive.live.files.WaitingUploads
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import uniffi.beebeeb_uniffi.NetworkSignal
import uniffi.beebeeb_uniffi.UploadServiceHandle

/** Opening, restoring after a restart, closing and signing out; and the loops that move core's queue forward. */

internal suspend fun LiveTransfers.open() {
    if (up != null) return
    val account = c.userId ?: return
    val dir = File(c.userDir(account), "uploads").also { it.mkdirs() }
    val records = UploadRecords(dir)
    val handles = try {
        FileCore.of(c).handles()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        return
    }
    uid = account
    rec = records
    up = handles.uploads
    ev = handles.uploads.events()
    staging.sources(account)
    lookup.sweep(account, records)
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
    }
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
    while (currentCoroutineContext().isActive) {
        val service = up ?: break
        val online = network.online.value
        try {
            if (online && !wasOnline) c.core { service.publishPending() }
            wasOnline = online
            if (!active(itemsFlow.value)) {
                failures = 0
                delay(400)
                continue
            }
            val signal = if (network.onMobileData.value) NetworkSignal.CELLULAR else NetworkSignal.WIFI
            val sent = if (online) c.core { service.runNext(4u, signal, transport) } else 0u
            drainEvents(service)
            processFinished()
            refresh()
            if (sent == 0u) {
                failures = minOf(failures + 1, 6)
                delay(minOf(1L shl minOf(failures, 5), 30L) * 1000L)
            } else {
                failures = 0
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            failures = minOf(failures + 1, 6)
            delay(minOf(1L shl minOf(failures, 5), 30L) * 1000L)
        }
        if (up == null) break
    }
}

/** Runs upload steps for a background job until nothing is left or [shouldStop]. True when work remains. */
internal suspend fun LiveTransfers.drainInBackground(shouldStop: () -> Boolean, onUpdate: (List<UploadItem>) -> Unit): Boolean {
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
            if (!wasOnline) c.core { service.publishPending() }
            wasOnline = true
            val signal = if (network.onMobileData.value) NetworkSignal.CELLULAR else NetworkSignal.WIFI
            val sent = if (active(itemsFlow.value)) c.core { service.runNext(4u, signal, transport) } else 0u
            drainEvents(service)
            processFinished()
            refresh()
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
