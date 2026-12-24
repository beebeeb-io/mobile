package io.beebeeb.drive.live.preview

import android.os.StatFs
import io.beebeeb.drive.core.ArchiveEntry
import io.beebeeb.drive.core.DriveError
import io.beebeeb.drive.core.FileID
import io.beebeeb.drive.core.FileItem
import io.beebeeb.drive.live.LiveContext
import io.beebeeb.drive.live.files.FileCore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.beebeeb_uniffi.ArchiveCipher
import uniffi.beebeeb_uniffi.ArchiveDestination
import uniffi.beebeeb_uniffi.ArchiveEntryKind
import uniffi.beebeeb_uniffi.ArchiveException
import uniffi.beebeeb_uniffi.ArchiveExtractOptions
import uniffi.beebeeb_uniffi.ArchiveListResult
import uniffi.beebeeb_uniffi.ArchiveListing
import uniffi.beebeeb_uniffi.ArchivePreviewState
import uniffi.beebeeb_uniffi.ArchiveServiceHandle
import uniffi.beebeeb_uniffi.ArchiveSkipReason
import uniffi.beebeeb_uniffi.ArchiveTextArg
import uniffi.beebeeb_uniffi.ArchiveTime
import uniffi.beebeeb_uniffi.DownloadData
import uniffi.beebeeb_uniffi.ExtractOutcome
import uniffi.beebeeb_uniffi.FileData
import uniffi.beebeeb_uniffi.archiveList
import uniffi.beebeeb_uniffi.archiveText
import java.io.File
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Reading zips and other archives through core: listing, opening one entry, and taking entries out. Core owns all
 * archive limits and safety checks; nothing here writes before core has accepted the plan.
 */
internal class Archives(
    private val c: LiveContext,
    private val core: FileCore,
    private val materialize: suspend (FileID, FileItem, File) -> File,
    private val downloadData: (FileData) -> DownloadData,
    private val uploads: () -> List<String>,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val archives = ConcurrentHashMap<FileID, ULong>()
    private val entries = ConcurrentHashMap<FileID, Map<String, UInt>>()
    @Volatile
    private var archiveService: ArchiveServiceHandle? = null

    suspend fun list(item: FileItem): List<ArchiveEntry> {
        if (item.size > MAX_LIST_BYTES) throw tooLarge()
        val tmp = File(folderBase(), "${item.id}/list-${UUID.randomUUID()}")
        try {
            val file = materialize(item.id, item, tmp)
            val bytes = withContext(Dispatchers.IO) { file.readBytes() }
            return analyze(item, bytes)
        } finally {
            withContext(Dispatchers.IO) { runCatching { tmp.deleteRecursively() } }
        }
    }

    suspend fun listBytes(item: FileItem, bytes: ByteArray): List<ArchiveEntry> = analyze(item, bytes)

    private suspend fun analyze(item: FileItem, bytes: ByteArray): List<ArchiveEntry> {
        if (bytes.size.toLong() > MAX_LIST_BYTES) throw tooLarge()
        val result = try {
            c.core { archiveList(bytes, PLATFORM) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            throw tooLarge()
        }
        val listing: ArchiveListing = when (result) {
            is ArchiveListResult.Refused -> throw DriveError(DriveError.Kind.Unreadable, result.text.text, "archive")
            is ArchiveListResult.Listed -> result.listing
        }
        val index = HashMap<String, UInt>()
        for (e in listing.entries) {
            val path = e.path ?: continue
            if (e.skip == null) index[path] = e.index
        }
        val out = ArrayList<ArchiveEntry>(listing.entries.size)
        val seen = HashSet<String>()
        for (e in listing.entries) {
            val path = e.path
            val folder = e.kind == ArchiveEntryKind.FOLDER
            if (e.skip == null && path != null && index[path] != e.index) continue
            val shown = path ?: e.displayPath
            if (!folder && e.skip == null && !seen.add(shown)) continue
            out += ArchiveEntry(
                path = shown,
                name = shown.substringAfterLast('/').ifEmpty { shown },
                isFolder = folder,
                size = e.size.toLong(),
                modified = dateOf(e.modified),
                encrypted = e.cipher != ArchiveCipher.None,
                refused = e.skip?.let { words(it) },
            )
        }
        entries[item.id] = index
        return out
    }

    private suspend fun service(): ArchiveServiceHandle {
        archiveService?.let { return it }
        val h = core.handles()
        val root = File(folderBase(), "archives").also { it.mkdirs() }
        val made = c.core { c.client.archives(h.downloads, h.uploads, root.absolutePath, PLATFORM) }
        archiveService = made
        return made
    }

    private suspend fun archive(id: FileID): Pair<ArchiveServiceHandle, ULong> {
        val svc = service()
        val known = archives[id]
        if (known != null) return svc to known
        core.gate(id)
        val data = core.get(id)
        val file = downloadData(data)
        val number = c.core { svc.open(file, data.name, data.parentId) }
        var tries = 0
        while (tries < 600) {
            tries++
            try {
                c.core { svc.preview(number, emptyList(), emptyList()) }
                break
            } catch (_: ArchiveException.Reading) {
                delay(100)
            } catch (e: CancellationException) {
                throw e
            } catch (e: ArchiveException) {
                runCatching { c.core { svc.close(number) } }
                throw error(e)
            }
        }
        if (tries >= 600) {
            runCatching { c.core { svc.close(number) } }
            throw DriveError(DriveError.Kind.Other, "This archive could not be read. Try again.", "archive")
        }
        archives[id] = number
        return svc to number
    }

    suspend fun openEntry(entry: ArchiveEntry, from: FileID): File {
        val map = entries[from] ?: loadEntries(from)
        val index = map[entry.path]
            ?: throw DriveError(DriveError.Kind.NotFound, "This entry is not in the archive.", "not_found")
        val (svc, number) = archive(from)
        val bytes = try {
            c.core { svc.openEntry(number, index, null) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: ArchiveException) {
            throw error(e)
        }
        val dir = File(folderBase(), "$from/${UUID.randomUUID()}").also { it.mkdirs() }
        val out = File(dir, safeName(entry.name))
        withContext(Dispatchers.IO) { out.writeBytes(bytes) }
        return out
    }

    private suspend fun loadEntries(id: FileID): Map<String, UInt> {
        val item = core.item(core.current(id))
        list(item)
        return entries[id] ?: emptyMap()
    }

    suspend fun extract(entry: ArchiveEntry, from: FileID, to: FileID?) =
        takeOut(listOf(entry.path), from, to)

    suspend fun extractAll(from: FileID, to: FileID?) = takeOut(null, from, to)

    private suspend fun takeOut(selection: List<String>?, from: FileID, to: FileID?) {
        val (svc, number) = archive(from)
        archives.remove(from)
        val events = c.core { svc.observe() }
        var run: ULong? = null
        try {
            val free = withContext(Dispatchers.IO) {
                runCatching { StatFs(c.cacheDir().absolutePath).availableBytes }.getOrDefault(0L)
            }
            val options = ArchiveExtractOptions(
                selection = selection,
                destination = ArchiveDestination.Folder(to),
                deviceFreeBytes = free.coerceAtLeast(0L).toULong(),
            )
            val started = c.core { svc.extract(number, options, null) }
            run = started
            var lastUploads = uploads()
            var quiet = 0
            while (quiet < 600) {
                currentCoroutineContext().ensureActive()
                val event = try {
                    withContext(Dispatchers.IO) { events.next(1000UL) }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    null
                }
                val now = uploads()
                quiet = if (event == null && now == lastUploads) quiet + 1 else 0
                lastUploads = now
                if (event == null) continue
                val model = event.model
                if (model != null && model.state is ArchivePreviewState.NeedsPassword) {
                    runCatching { c.core { svc.cancel(started) } }
                    throw DriveError(
                        DriveError.Kind.Refused,
                        "This file is protected with a password, so it can't be opened here yet.",
                        "password",
                    )
                }
                val summary = event.summary
                if (event.kind == "finished" && event.extractionId == started && summary != null) {
                    runCatching { core.pull() }
                    core.announce()
                    if (summary.outcome == ExtractOutcome.Done) return
                    throw DriveError(
                        DriveError.Kind.Other,
                        "Only ${summary.filesDone} of ${summary.filesTotal} files were taken out.",
                        "archive",
                    )
                }
            }
            runCatching { c.core { svc.cancel(started) } }
            throw DriveError(DriveError.Kind.Other, "Taking the files out did not finish. Try again.", "archive")
        } catch (e: CancellationException) {
            run?.let { id -> runCatching { svc.cancel(id) } }
            throw e
        } catch (e: ArchiveException) {
            throw error(e)
        } finally {
            runCatching { events.close() }
            runCatching { svc.close(number) }
        }
    }

    fun close(id: FileID) {
        entries.remove(id)
        val number = archives.remove(id) ?: return
        val svc = archiveService ?: return
        scope.launch { runCatching { c.core { svc.close(number) } } }
    }

    suspend fun closeAll() {
        val svc = archiveService
        val list = archives.values.toList()
        archives.clear()
        entries.clear()
        if (svc != null) {
            for (number in list) runCatching { c.core { svc.close(number) } }
            runCatching { withContext(Dispatchers.IO) { svc.close() } }
            archiveService = null
        }
    }

    private suspend fun error(e: ArchiveException): DriveError = when (e) {
        is ArchiveException.Refused -> DriveError(DriveError.Kind.Refused, e.text.text, "archive")
        is ArchiveException.Unreadable -> DriveError(DriveError.Kind.Refused, e.text.text, "archive")
        is ArchiveException.PasswordNeeded, is ArchiveException.WrongPassword -> DriveError(
            DriveError.Kind.Refused,
            "This file is protected with a password, so it can't be opened here yet.",
            "password",
        )
        is ArchiveException.TooLarge -> tooLarge()
        is ArchiveException.Corrupt -> DriveError(DriveError.Kind.Unreadable, "This entry is damaged.", "corrupt")
        is ArchiveException.Skipped -> DriveError(DriveError.Kind.Refused, words(e.reason), "skipped")
        is ArchiveException.Service -> DriveError(
            DriveError.Kind.Other,
            "This archive could not be read. Try again.",
            "service",
        )
        else -> DriveError(DriveError.Kind.Other, "This archive could not be read. Try again.", "archive")
    }

    private suspend fun words(skip: ArchiveSkipReason): String {
        val key: String
        val args: List<ArchiveTextArg>
        when (skip) {
            ArchiveSkipReason.Link -> { key = "entry_link"; args = emptyList() }
            ArchiveSkipReason.Device -> { key = "entry_device"; args = emptyList() }
            ArchiveSkipReason.OutsideFolder -> { key = "entry_outside"; args = emptyList() }
            ArchiveSkipReason.UnusableName -> { key = "entry_bad_name"; args = emptyList() }
            is ArchiveSkipReason.Method -> {
                key = "entry_method"
                args = listOf(ArchiveTextArg("method", skip.name))
            }
            ArchiveSkipReason.TooLarge -> { key = "entry_too_large"; args = emptyList() }
            ArchiveSkipReason.Bomb -> { key = "entry_bomb"; args = emptyList() }
            ArchiveSkipReason.MacResource -> { key = "entry_mac_resource"; args = emptyList() }
            ArchiveSkipReason.Corrupt -> { key = "entry_corrupt"; args = emptyList() }
            ArchiveSkipReason.OtherPassword -> { key = "entry_other_password"; args = emptyList() }
            is ArchiveSkipReason.Unsupported -> {
                key = "entry_unsupported"
                args = listOf(ArchiveTextArg("what", skip.what))
            }
        }
        val text = runCatching { c.core { archiveText(key, args).text } }.getOrNull()
        return text?.takeIf { it.isNotBlank() } ?: "Can't be taken out"
    }

    private fun dateOf(time: ArchiveTime?): Instant? = when (time) {
        null -> null
        is ArchiveTime.Utc -> runCatching { Instant.ofEpochMilli(time.unixMs) }.getOrNull()
        is ArchiveTime.Local -> runCatching {
            LocalDateTime.of(
                time.year.toInt(),
                time.month.toInt(),
                time.day.toInt(),
                time.hour.toInt(),
                time.minute.toInt(),
                time.second.toInt(),
            ).atZone(ZoneId.systemDefault()).toInstant()
        }.getOrNull()
    }

    private fun folderBase(): File = File(c.cacheDir(), "open")

    private companion object {
        const val PLATFORM = "mobile_app"
        const val MAX_LIST_BYTES = 100L * 1024L * 1024L
    }
}
