package io.beebeeb.drive.live.files

import io.beebeeb.drive.live.DriveLive
import io.beebeeb.drive.core.DriveError
import io.beebeeb.drive.core.DriveError.Kind
import io.beebeeb.drive.core.FileID
import io.beebeeb.drive.core.FileItem
import io.beebeeb.drive.core.Page
import io.beebeeb.drive.core.TrashProgress
import io.beebeeb.drive.core.TrashSummary
import io.beebeeb.drive.live.LiveContext
import io.beebeeb.drive.live.toDriveError
import io.beebeeb.drive.live.transfers.waitingSave
import io.beebeeb.drive.live.transfers.LiveTransfers
import java.io.File
import java.io.FileOutputStream
import java.time.Instant
import java.time.OffsetDateTime
import java.time.format.DateTimeParseException
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import uniffi.beebeeb_uniffi.BulkFileData
import uniffi.beebeeb_uniffi.DownloadData
import uniffi.beebeeb_uniffi.FileData
import uniffi.beebeeb_uniffi.FileServiceHandle
import uniffi.beebeeb_uniffi.FileSortKind
import uniffi.beebeeb_uniffi.NewItemKind

/**
 * The single-use token a password confirmation gives. The screen that shows `BeebeebConfirm`, which asks the password
 * and hands back the token (`K/README.md:156`), offers it here right before the call it confirms; [deleteForever] and
 * [emptyTrash] take it for one batch of at most [TrashProgress.part] items and throw `NeedsPassword` when none is there.
 */
object ConfirmationTokens {
    @Volatile
    private var pending: String? = null

    fun offer(token: String) {
        pending = token.takeIf { it.isNotBlank() }
    }

    fun take(): String? {
        val token = pending
        pending = null
        return token
    }

    fun clear() {
        pending = null
    }
}

/**
 * The write half of Files: new folder, rename, move, duplicate, trash, restore, delete for good, versions, and the
 * readable copies for other apps. Kotlin form of the iPhone's `LiveFiles` write side, on top of [FileCore] and
 * [OfflineFiles].
 *
 * Kept offline files stay sealed as they came; only [OfflineFiles.openCurrentCopy] (through
 * `DownloadServiceHandle.openSealedFile`) opens them. Copies made by [exportCopy] and [exportVersion] live under the
 * app's cache in `export/`, served by the app's FileProvider, and are removed by [discardCopies] and at the next start.
 */
internal class FileChanges(
    private val c: LiveContext,
    private val core: FileCore,
    private val offline: OfflineFiles,
) {
    private val emptyingFlow = MutableStateFlow<TrashProgress?>(null)
    val emptying: StateFlow<TrashProgress?> = emptyingFlow.asStateFlow()

    private val pinnedBefore = HashSet<FileID>()
    private val keptBefore = HashSet<FileID>()
    private val trashedAt = java.util.Collections.synchronizedMap(HashMap<FileID, Instant>())

    @Volatile
    private var summary: Summary? = null
    private class Summary(val at: Long, val value: TrashSummary)

    init {
        cleanupExports()
        c.onSignOut("exports", needsServer = false) {
            withContext(Dispatchers.IO) {
                cleanupExports()
                File(c.app.filesDir, "save-staging").deleteRecursively()
            }
            true
        }
        c.onRevoked {
            withContext(Dispatchers.IO) {
                cleanupExports()
                File(c.app.filesDir, "save-staging").deleteRecursively()
            }
        }
    }

    // MARK: Writes

    suspend fun newFolder(name: String, folder: FileID?): FileItem {
        val checked = checked(name, folder, null)
        val data = call { files -> files.createFolder(checked, folder) }
        core.wrote(listOf(data.id), arrived = true)
        return core.item(data)
    }

    suspend fun rename(id: FileID, to: String) {
        val data = core.current(id)
        val checked = checked(to, data.parentId, id)
        call { files -> files.rename(id, checked) }
        core.wrote(listOf(id))
    }

    suspend fun move(ids: List<FileID>, folder: FileID?) {
        each(ids) { files, id -> files.moveEntry(id, folder) }
    }

    suspend fun duplicate(id: FileID) {
        val h = core.handles()
        val made = call { files -> files.duplicate(h.store, h.downloads, h.uploads, id, null) }
            ?: throw DriveError(Kind.TooLarge, "This file is too large to duplicate on this phone.", "too_large")
        core.wrote(listOf(made.fileId), arrived = true)
    }

    /**
     * [confirmToken]: only for folders in Backups, which the server moves to Trash with a proof alone. Core's own call takes no proof yet;
     * folders in Backups are never shared, so nothing of what core does for shared folders is skipped.
     */
    suspend fun trash(ids: List<FileID>, confirmToken: String? = null) {
        if (ids.isEmpty()) return
        val defaults = LiveDefaults.of(c.app)
        synchronized(this) {
            for (id in ids) {
                if (defaults.isPinned(id)) pinnedBefore += id
                if (offline.knows(id)) keptBefore += id
            }
        }
        val onDone: suspend (List<FileID>) -> Unit = { done ->
            markTrashed(done)
            offline.dropOffline(done)
            val waiting = WaitingUploads.all()
            for (id in done) {
                defaults.setPinned(id, false)
                waiting[id]?.let { row -> runCatching { DriveLive.services.transfers.cancel(row) } }
            }
            trashChanged()
        }
        if (confirmToken == null) {
            each(ids, gone = true, onDone = onDone) { files, id -> files.trash(id) }
            return
        }
        // One request: the proof is good for one.
        try {
            c.http.json("POST", "/api/v1/files/trash", JSONObject().put("ids", JSONArray(ids)), confirmToken = confirmToken)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            throw e.toDriveError()
        }
        onDone(ids)
        core.wrote(ids, gone = true)
    }

    suspend fun restore(ids: List<FileID>) {
        if (ids.isEmpty()) return
        each(ids, back = true, onDone = { done -> restored(done) }) { files, id -> files.restore(id) }
    }

    private suspend fun restored(done: List<FileID>) {
        val defaults = LiveDefaults.of(c.app)
        forgetTrashed(done)
        trashChanged()
        for (id in done) {
            val wasPinned: Boolean
            val wasKept: Boolean
            synchronized(this) {
                wasPinned = pinnedBefore.remove(id)
                wasKept = keptBefore.remove(id)
            }
            if (wasPinned) defaults.setPinned(id, true)
            if (wasKept) {
                try {
                    offline.setOffline(id, true)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    // The copy was dropped when it went to Trash; the row shows it is not kept offline.
                }
            }
        }
        core.announce()
    }

    private suspend fun checked(name: String, folder: FileID?, except: FileID?): String {
        val h = core.handles()
        val check = call { files -> files.checkNameIn(h.store, folder, except, name, null, NewItemKind.NAMED) }
        val problem = check.problem
        if (problem != null) throw DriveError(Kind.Refused, problem, "refused")
        return check.name
    }

    private suspend fun each(
        ids: List<FileID>,
        gone: Boolean = false,
        back: Boolean = false,
        onDone: suspend (List<FileID>) -> Unit = {},
        work: suspend (FileServiceHandle, FileID) -> Unit,
    ): List<FileID> {
        if (ids.isEmpty()) return emptyList()
        val done = mutableListOf<FileID>()
        var failure: Throwable? = null
        for (id in ids) {
            try {
                c.core { work(c.client.files(), id) }
                done += id
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                if (failure == null) failure = e
            }
        }
        if (done.isNotEmpty()) {
            onDone(done)
            if (back) core.wrote(done, arrived = true) else if (gone) core.wrote(done, gone = true) else core.wrote(done)
        }
        failure?.let { throw it.toDriveError() }
        return done
    }

    private suspend fun <T> call(work: suspend (FileServiceHandle) -> T): T =
        try {
            c.core { work(c.client.files()) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            throw e.toDriveError()
        }

    // MARK: Trash and forever

    private fun confirmation(): String = ConfirmationTokens.take()
        ?: throw DriveError(Kind.NeedsPassword, "Confirm with your password, then try again.", "confirmation_required")

    suspend fun trashed(after: String?): Page<FileItem> {
        if (after == null) trashChanged()
        val raw = core.page(local = false) { files, _ -> files.listPage(null, true, after, PAGE) }
        return Page(dated(core.itemsOf(raw)), raw.next)
    }

    suspend fun trashSummary(): TrashSummary {
        val cached = summary
        val now = System.currentTimeMillis()
        if (cached != null && now - cached.at < SUMMARY_TTL_MS) return cached.value
        var count = 0
        var bytes = 0L
        var cursor: String? = null
        do {
            val raw = core.page(local = false) { files, _ -> files.listPage(null, true, cursor, 500u) }
            for (record in raw.records) {
                count += 1
                bytes += record.sizeBytes.toLong()
            }
            cursor = raw.next
        } while (cursor != null)
        val value = TrashSummary(count, bytes)
        summary = Summary(now, value)
        return value
    }

    private fun trashChanged() {
        summary = null
    }

    private fun markTrashed(ids: List<FileID>) {
        val now = Instant.now()
        for (id in ids) trashedAt[id] = now
    }

    private fun forgetTrashed(ids: List<FileID>) {
        for (id in ids) trashedAt.remove(id)
    }

    /** When each item went to Trash. The record only has the day it was last changed; unknown stays empty. */
    private suspend fun dated(items: List<FileItem>): List<FileItem> {
        val missing = items.map { it.id }.filter { trashedAt[it] == null }
        coroutineScope {
            for (chunk in missing.chunked(8)) {
                val answers = chunk.map { id -> async { id to dateOf(id) } }.awaitAll()
                for ((id, at) in answers) if (at != null) trashedAt[id] = at
            }
        }
        return items.map { it.copy(trashed = trashedAt[it.id]) }
    }

    private suspend fun dateOf(id: FileID): Instant? = try {
        val json = c.http.json("GET", "/api/v1/files/$id")
        parseInstant(json.opt("trashed_at") as? String)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        null
    }

    private fun parseInstant(text: String?): Instant? {
        if (text.isNullOrBlank()) return null
        return try {
            OffsetDateTime.parse(text).toInstant()
        } catch (_: DateTimeParseException) {
            try {
                Instant.parse(text)
            } catch (_: DateTimeParseException) {
                null
            }
        }
    }

    suspend fun deleteForever(ids: List<FileID>) {
        if (ids.isEmpty()) return
        trashChanged()
        var done = 0
        var refused = 0
        var gone = 0
        val total = ids.size
        try {
            for (batch in ids.chunked(TrashProgress.part)) {
                val token = confirmation()
                val result = call { files -> files.deleteEntriesForever(batch, token) }
                afterDelete(result)
                done += result.completed.size
                refused += result.refused.size
                gone += result.alreadyDone.size + result.missing.size
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            throw partly(e.toDriveError(), done, total)
        }
        if (refused > 0 || gone > 0) throw refusedError(refused, gone)
    }

    suspend fun emptyTrash() {
        trashChanged()
        val total = trashSummary().count
        if (total <= 0) return
        emptyingFlow.value = TrashProgress(0, total)
        var done = 0
        var refused = 0
        try {
            var more = true
            while (more) {
                val token = confirmation()
                val result = call { files -> files.emptyTrash(token) }
                afterDelete(result)
                done += result.completed.size
                refused += result.refused.size
                emptyingFlow.value = TrashProgress(minOf(done, total), total)
                more = result.more && result.completed.isNotEmpty()
            }
        } catch (e: CancellationException) {
            emptyingFlow.value = null
            throw e
        } catch (e: Throwable) {
            emptyingFlow.value = null
            throw partly(e.toDriveError(), done, total)
        }
        emptyingFlow.value = null
        if (refused > 0) {
            val text = if (refused == 1) "1 item couldn't be deleted." else "$refused items couldn't be deleted."
            throw DriveError(Kind.Refused, text, "refused")
        }
    }

    private suspend fun afterDelete(result: BulkFileData) {
        if (result.completed.isNotEmpty()) {
            offline.dropOffline(result.completed)
            core.wrote(result.completed, gone = true)
        }
        trashChanged()
    }

    private fun refusedError(refused: Int, gone: Int): DriveError {
        val parts = mutableListOf<String>()
        if (refused > 0) {
            parts += if (refused == 1) "1 item couldn't be deleted." else "$refused items couldn't be deleted."
        }
        if (gone > 0) {
            parts += if (gone == 1) {
                "1 item is no longer in Trash, so it wasn't deleted."
            } else {
                "$gone items are no longer in Trash, so they weren't deleted."
            }
        }
        return DriveError(Kind.Refused, parts.joinToString(" "), "refused")
    }

    private fun partly(error: DriveError, done: Int, total: Int?): DriveError {
        if (done == 0) return error
        val deleted = if (done == 1) "1 item is deleted for good" else "$done items are deleted for good"
        val left = total?.let { it - done }
        val rest = when {
            left == null || left <= 0 -> ""
            left == 1 -> "; 1 is still in Trash"
            else -> "; $left are still in Trash"
        }
        return DriveError(error.kind, "$deleted$rest. ${error.text}", error.code)
    }

    // MARK: Versions

    private class VersionFact(
        val id: String,
        val number: Int,
        val sizeBytes: ULong,
        val chunkCount: UInt,
        val chunkSizeBytes: ULong?,
        val metadataEncrypted: String?,
        val current: Boolean,
    )

    private suspend fun versionFacts(id: FileID): List<VersionFact> {
        val json = c.http.json("GET", "/api/v1/files/$id/versions")
        val array = json.optJSONArray("versions") ?: JSONArray()
        val out = mutableListOf<VersionFact>()
        for (i in 0 until array.length()) {
            val row = array.optJSONObject(i) ?: continue
            val vid = row.opt("id") as? String ?: continue
            if (vid.isEmpty()) continue
            val number = row.optInt("version_number", i + 1)
            val size = row.optLong("size_bytes", 0L).coerceAtLeast(0L).toULong()
            val chunks = row.optLong("chunk_count", 1L).coerceAtLeast(0L).toUInt()
            val chunkSize = row.optLong("chunk_size_bytes", 0L).takeIf { it > 0L }?.toULong()
            val meta = (row.opt("version_metadata_encrypted") as? String)?.takeIf { it.isNotEmpty() }
            out += VersionFact(vid, number, size, chunks, chunkSize, meta, row.optBoolean("is_current", false))
        }
        return out
    }

    /** A version from before chunk facts were kept: no chunk size and either no sealed name or more than one chunk. */
    private fun isOld(data: FileData, fact: VersionFact): Boolean {
        if (fact.chunkSizeBytes != null) return false
        val legacyName = fact.metadataEncrypted == null && (data.versionNumber ?: 1) > 1
        return legacyName || fact.chunkCount > 1u
    }

    private suspend fun ensureRestorable(id: FileID, versionID: String) {
        val data = core.current(id)
        val fact = versionFacts(id).firstOrNull { it.id == versionID }
            ?: throw DriveError(Kind.NotFound, "This version is no longer there.", "not_found")
        if (isOld(data, fact)) {
            throw DriveError(Kind.Refused, "This version is too old to be restored.", "refused")
        }
    }

    suspend fun restoreVersion(id: FileID, versionID: String) {
        core.gate(id)
        ensureRestorable(id, versionID)
        val h = core.handles()
        call { files -> files.restoreVersion(h.store, id, versionID) }
        core.wrote(listOf(id))
    }

    suspend fun exportVersion(id: FileID, versionID: String): File {
        core.gate(id)
        val data = core.get(id)
        val fact = versionFacts(id).firstOrNull { it.id == versionID }
            ?: throw DriveError(Kind.NotFound, "This version is no longer there.", "not_found")
        val old = isOld(data, fact)
        val chunkSize = fact.chunkSizeBytes ?: when {
            old || fact.chunkCount > 1u -> throw DriveError(
                Kind.Unreadable,
                "This version is too old to be opened here.",
                "unreadable",
            )
            else -> maxOf(fact.sizeBytes, 1uL)
        }
        val folder = File(exportRoot(), UUID.randomUUID().toString()).also { it.mkdirs() }
        val sealed = File(folder, ".sealed-${UUID.randomUUID()}")
        val out = File(folder, safeName(data.name))
        try {
            OfflineFiles.sealedGet(c, "/api/v1/files/$id/versions/$versionID/download", sealed)
            val h = core.handles()
            val encrypted = fact.metadataEncrypted ?: if (old) null else data.nameEncrypted.ifEmpty { null }
            c.core {
                h.downloads.openSealedFile(
                    fileId = id,
                    nameEncrypted = encrypted,
                    chunkSizeBytes = chunkSize,
                    sealedPath = sealed.path,
                    outputPath = out.path,
                    expectedSize = fact.sizeBytes,
                    sharedWithMe = false,
                )
            }
            sealed.delete()
            if (!out.isFile) throw DriveError(Kind.Other, "Couldn't save a copy on this phone.", "storage")
            return out
        } catch (e: CancellationException) {
            folder.deleteRecursively()
            throw e
        } catch (e: Throwable) {
            folder.deleteRecursively()
            throw e.toDriveError()
        }
    }

    // MARK: Copies for other apps

    suspend fun exportCopy(ids: List<FileID>, zip: Boolean): List<File> {
        if (ids.isEmpty()) return emptyList()
        val root = exportRoot()
        pruneExports(root)
        val folder = File(root, UUID.randomUUID().toString()).also { it.mkdirs() }
        try {
            val made = mutableListOf<File>()
            for (id in ids) made += exportItem(id, folder)
            if (!zip) return made
            val single = made.singleOrNull()
            val source = single ?: folder
            val zipName = safeName((single?.name ?: "Beebeeb") + ".zip")
            val zipFolder = File(root, UUID.randomUUID().toString()).also { it.mkdirs() }
            val target = File(zipFolder, zipName)
            try {
                writeZip(source, target, includeRoot = single != null)
            } catch (e: Throwable) {
                zipFolder.deleteRecursively()
                throw e
            }
            folder.deleteRecursively()
            return listOf(target)
        } catch (e: CancellationException) {
            folder.deleteRecursively()
            throw e
        } catch (e: Throwable) {
            folder.deleteRecursively()
            throw e.toDriveError()
        }
    }

    fun discardCopies(urls: List<File>) {
        val root = try {
            exportRoot().canonicalFile
        } catch (_: Throwable) {
            return
        }
        val rootPath = root.path
        for (file in urls) {
            val canonical = try {
                file.canonicalFile
            } catch (_: Throwable) {
                continue
            }
            val path = canonical.path
            if (path == rootPath || !path.startsWith(rootPath + File.separator)) continue
            val parent = canonical.parentFile ?: continue
            if (parent.parentFile?.path == rootPath) parent.deleteRecursively() else canonical.delete()
        }
    }

    private fun exportRoot(): File = File(c.app.cacheDir, "export").also { it.mkdirs() }

    private fun cleanupExports() {
        runCatching {
            exportRoot().listFiles()?.forEach { it.deleteRecursively() }
        }
    }

    /** Copies other apps were handed more than an hour ago are removed before a new one is made. */
    private fun pruneExports(root: File) {
        val cutoff = System.currentTimeMillis() - EXPORT_TTL_MS
        runCatching {
            root.listFiles()?.forEach { if (it.isDirectory && it.lastModified() < cutoff) it.deleteRecursively() }
        }
    }

    private suspend fun exportItem(id: FileID, folder: File): File {
        currentCoroutineContext().ensureActive()
        val data = core.current(id)
        val taken = folder.list()?.toSet().orEmpty()
        val name = uniqueName(safeName(data.name), data.isFolder, taken)
        if (data.isFolder) {
            core.gate(id)
            val inner = File(folder, name).also { it.mkdirs() }
            for (item in core.allPages(id, FileSortKind.NAME)) {
                if (!item.isFolder && item.name == ".device.json") continue
                exportItem(item.id, inner)
            }
            return inner
        }
        core.gate(id)
        val dest = File(folder, name)
        // A saved text that still waits to be sent is what the screen shows.
        val waiting = (DriveLive.services.transfers as? LiveTransfers)?.waitingSave(id)
        if (waiting != null) {
            withContext(Dispatchers.IO) { File(waiting.first).copyTo(dest, overwrite = true) }
            return dest
        }
        if (offline.openCurrentCopy(id, data, dest)) return dest
        try {
            val saved = saveFromServer(id, data, folder, name)
            if (saved.absolutePath != dest.absolutePath) {
                if (dest.exists()) dest.delete()
                if (!saved.renameTo(dest)) {
                    saved.copyTo(dest, overwrite = true)
                    saved.delete()
                }
            }
        } catch (e: CancellationException) {
            dest.delete()
            throw e
        } catch (e: Throwable) {
            dest.delete()
            throw e.toDriveError()
        }
        if (!dest.isFile) throw DriveError(Kind.Other, "Couldn't save a copy on this phone.", "storage")
        return dest
    }

    private suspend fun saveFromServer(id: FileID, data: FileData, folder: File, name: String): File {
        val unreadable = DriveError(Kind.Unreadable, "This file cannot be read.", "unreadable")
        val download = DownloadData(
            fileId = id,
            nameEncrypted = data.nameEncrypted,
            sizeBytes = data.sizeBytes,
            chunkSizeBytes = data.chunkSizeBytes ?: throw unreadable,
            chunkCount = data.chunkCount ?: throw unreadable,
            objectVersionId = data.objectVersionId ?: throw unreadable,
            sharedWithMe = false,
        )
        val h = core.handles()
        val outcome = c.core { h.downloads.saveTo(download, folder.path, name) }
        if (outcome.kind == "hand_off") {
            throw DriveError(Kind.TooLarge, "This file is too large to open here.", "too_large")
        }
        val path = outcome.path
        return if (!path.isNullOrBlank()) File(path) else File(folder, name)
    }

    private fun writeZip(source: File, target: File, includeRoot: Boolean) {
        ZipOutputStream(FileOutputStream(target)).use { zip ->
            fun add(file: File, path: String) {
                if (!file.isDirectory) {
                    zip.putNextEntry(ZipEntry(path))
                    file.inputStream().use { it.copyTo(zip) }
                    zip.closeEntry()
                    return
                }
                val children = file.listFiles()?.sortedBy { it.name }.orEmpty()
                if (path.isNotEmpty()) {
                    zip.putNextEntry(ZipEntry("$path/"))
                    zip.closeEntry()
                }
                for (child in children) {
                    val childName = safeName(child.name)
                    add(child, if (path.isEmpty()) childName else "$path/$childName")
                }
            }
            add(source, if (includeRoot) safeName(source.name) else "")
        }
    }

    private fun safeName(name: String): String {
        val cleaned = name.map { ch ->
            when {
                ch == '/' || ch == '\\' -> ':'
                ch.code < 32 -> ' '
                else -> ch
            }
        }.joinToString("").trim().trimEnd('.')
        val base = if (cleaned.isEmpty()) "file" else cleaned
        if (base.length <= MAX_NAME) return base
        val dot = base.lastIndexOf('.')
        if (dot <= 0 || dot > MAX_NAME - 16) return base.take(MAX_NAME)
        return base.take(MAX_NAME - (base.length - dot)) + base.substring(dot)
    }

    private fun uniqueName(name: String, isFolder: Boolean, taken: Set<String>): String {
        if (name !in taken) return name
        val dot = if (isFolder) -1 else name.lastIndexOf('.')
        val base = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        var n = 2
        while (true) {
            val candidate = "$base ($n)$ext"
            if (candidate !in taken) return candidate
            n += 1
        }
    }

    private companion object {
        const val PAGE: UShort = 200u
        const val MAX_NAME = 120
        const val SUMMARY_TTL_MS = 60_000L
        const val EXPORT_TTL_MS = 60 * 60 * 1000L
    }
}
