package io.beebeeb.drive.live.preview

import androidx.exifinterface.media.ExifInterface
import io.beebeeb.drive.core.ArchiveEntry
import io.beebeeb.drive.core.DriveError
import io.beebeeb.drive.core.FileID
import io.beebeeb.drive.core.FileItem
import io.beebeeb.drive.core.FileKind
import io.beebeeb.drive.core.MediaInfo
import io.beebeeb.drive.core.PreviewContent
import io.beebeeb.drive.core.PreviewService
import io.beebeeb.drive.core.TextDocument
import io.beebeeb.drive.live.DriveLive
import io.beebeeb.drive.live.LiveContext
import io.beebeeb.drive.live.files.FileCore
import io.beebeeb.drive.live.transfers.LiveTransfers
import io.beebeeb.drive.live.transfers.outdated
import io.beebeeb.drive.live.transfers.save
import io.beebeeb.drive.live.transfers.sentSave
import io.beebeeb.drive.live.transfers.waitingSave
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.beebeeb_uniffi.DownloadData
import uniffi.beebeeb_uniffi.FileData
import uniffi.beebeeb_uniffi.RangeReaderHandle
import uniffi.beebeeb_uniffi.isForeignItemId
import uniffi.beebeeb_uniffi.previewLimits
import androidx.media3.exoplayer.source.MediaSource
import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.round

/**
 * Opening, streaming, editing and taking out files. Media streams through core's range reader; drafts stay sealed;
 * archive limits and checks are core's.
 */
class LivePreview(private val c: LiveContext) : PreviewService {
    private val core = FileCore.of(c)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val drafts = Drafts(c)
    private val archives = Archives(c, core, ::materialize, ::downloadData) {
        queue()?.items?.value?.map { it.id } ?: emptyList()
    }
    private val progressFlow = MutableStateFlow<Map<FileID, Double>>(emptyMap())
    private val reducedFlow = MutableStateFlow<Set<FileID>>(emptySet())
    private val streams = ConcurrentHashMap<FileID, StreamHolder>()
    private val texts = ConcurrentHashMap<FileID, FileItem>()
    private val playing = ConcurrentHashMap.newKeySet<FileID>()
    @Volatile
    private var progressJob: Job? = null

    /** What the offline layer hands over when the network is away: the row and its kept copy opened on demand. */
    class OfflineKept(val item: FileItem, val open: suspend () -> File)

    /** Set by the offline layer; returns null when no copy is kept for the file. */
    @Volatile
    var offlineKept: (suspend (FileID) -> OfflineKept?)? = null

    override val progress: StateFlow<Map<FileID, Double>> = progressFlow.asStateFlow()
    override val reduced: StateFlow<Set<FileID>> = reducedFlow.asStateFlow()

    init {
        c.onOpen { startProgress() }
        c.onClose {
            progressJob?.cancel()
            progressJob = null
            scope.coroutineContext.cancelChildren()
            streams.values.forEach { it.close() }
            streams.clear()
            playing.clear()
            texts.clear()
            progressFlow.value = emptyMap()
            archives.closeAll()
        }
        c.onSignOut("unsaved text") {
            texts.clear()
            drafts.clear()
            archives.closeAll()
            progressFlow.value = emptyMap()
            true
        }
    }

    private fun startProgress() {
        if (progressJob?.isActive == true) return
        progressJob = scope.launch {
            try {
                val h = core.handles()
                val events = c.rawCore { h.downloads.events() }
                try {
                    while (isActive) {
                        val e = events.next(500UL)
                        if (e == null) continue
                        when (e.kind) {
                            "progress" -> {
                                val total = e.chunkCount.toDouble()
                                if (total > 0.0) {
                                    val fraction = (e.chunksDone.toDouble() / total).coerceIn(0.0, 1.0)
                                    progressFlow.update { it + (e.fileId to fraction) }
                                }
                            }
                            "ready", "cancelled", "hand_off" -> progressFlow.update { it - e.fileId }
                        }
                    }
                } finally {
                    runCatching { events.close() }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                progressJob = null
            }
        }
    }

    override suspend fun open(id: FileID): PreviewContent {
        core.gate(id)
        val data = try {
            // Asks the server, so that no connection is noticed here and the kept copy is used.
            core.get(id)
        } catch (e: DriveError) {
            if (e.kind == DriveError.Kind.Offline ||
                e.kind == DriveError.Kind.Unreachable ||
                e.kind == DriveError.Kind.SignedOut
            ) {
                // A text saved on this phone and not sent yet is newer than the kept copy.
                val waiting = queue()?.let { q -> runCatching { q.waitingSave(id) }.getOrNull() }
                val row = if (waiting == null) null else runCatching { core.item(core.current(id)) }.getOrNull()
                if (row != null) return PreviewContent.Text(text(row))
                val kept = try {
                    offlineKept?.invoke(id)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    null
                }
                if (kept != null) return openKept(kept)
            }
            throw e
        }
        return openItem(core.item(data), data)
    }

    override suspend fun openOriginal(id: FileID): PreviewContent = open(id)

    /** A table of plain text has the icon of a spreadsheet and opens as text. */
    private fun openedAs(item: FileItem): FileKind =
        if (item.kind == FileKind.Excel && item.name.endsWith(".csv", ignoreCase = true)) FileKind.Text else item.kind

    private suspend fun openItem(item: FileItem, data: FileData?): PreviewContent {
        return when (openedAs(item)) {
            FileKind.Video, FileKind.Audio -> {
                val d = data ?: core.get(item.id)
                playing += item.id
                val file = downloadData(d)
                val reader = c.core { core.handles().downloads.rangeReader(file) }
                val uri = RangeDataSource.uriFor(file.fileId, item.name)
                val source = RangeDataSource.mediaSource(reader, file, uri, d.mimeType)
                streams.remove(item.id)?.close()
                streams[item.id] = StreamHolder(reader, source)
                PreviewContent.Stream(source)
            }
            FileKind.Image, FileKind.Raw, FileKind.Svg -> {
                val file = materialize(item.id, item, folderOf(item.id))
                PreviewContent.Image(withContext(Dispatchers.IO) { file.readBytes() })
            }
            FileKind.Pdf, FileKind.Word, FileKind.Excel, FileKind.Powerpoint -> {
                PreviewContent.File(materialize(item.id, item, folderOf(item.id)))
            }
            FileKind.Markdown, FileKind.Code, FileKind.Text, FileKind.Html -> PreviewContent.Text(text(item))
            FileKind.Zip, FileKind.Archive -> PreviewContent.Archive(archives.list(item))
            else -> PreviewContent.Unsupported
        }
    }

    private suspend fun openKept(kept: OfflineKept): PreviewContent {
        texts[kept.item.id] = kept.item
        val file = kept.open()
        return when (openedAs(kept.item)) {
            FileKind.Video, FileKind.Audio, FileKind.Pdf, FileKind.Word, FileKind.Excel, FileKind.Powerpoint ->
                PreviewContent.File(file)
            FileKind.Image, FileKind.Raw, FileKind.Svg ->
                PreviewContent.Image(withContext(Dispatchers.IO) { file.readBytes() })
            FileKind.Markdown, FileKind.Code, FileKind.Text, FileKind.Html ->
                PreviewContent.Text(document(kept.item, file, null))
            FileKind.Zip, FileKind.Archive ->
                PreviewContent.Archive(archives.listBytes(kept.item, withContext(Dispatchers.IO) { file.readBytes() }))
            else -> PreviewContent.Unsupported
        }
    }

    override fun close(id: FileID) {
        playing.remove(id)
        streams.remove(id)?.close()
        archives.close(id)
        val folder = runCatching { folderPath(id) }.getOrNull() ?: return
        runCatching { folder.deleteRecursively() }
    }

    override fun prefetch(ids: List<FileID>) {
        for (id in ids) {
            if (!core.isOpen(id)) continue
            scope.launch {
                try {
                    val data = core.current(id)
                    val item = core.item(data)
                    if (item.kind != FileKind.Image && item.kind != FileKind.Raw) return@launch
                    if (data.sizeBytes > PREFETCH_BYTES.toULong()) return@launch
                    val file = downloadData(data)
                    val h = core.handles()
                    c.core { h.downloads.open(file) }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                }
            }
        }
    }

    override suspend fun extract(entry: ArchiveEntry, from: FileID, to: FileID?) = archives.extract(entry, from, to)

    override suspend fun openEntry(entry: ArchiveEntry, from: FileID): File = archives.openEntry(entry, from)

    override suspend fun extractAll(from: FileID, to: FileID?) = archives.extractAll(from, to)

    override fun keepDraft(draft: TextDocument?, of: FileID) = drafts.keep(draft, of)

    override fun draft(of: FileID): TextDocument? = drafts.read(of)

    override fun sentVersion(id: FileID): String? = queue()?.sentSave(id)?.let { (it + 1).toString() }

    override suspend fun saveText(document: TextDocument): TextDocument {
        val id = document.id
        val queue = queue()
            ?: throw DriveError(DriveError.Kind.Other, "Saving isn't ready yet. Try again.", "transfers")
        val cached = texts[id] ?: runCatching { core.item(core.current(id)) }.getOrNull()
            ?: throw DriveError(DriveError.Kind.NotFound, "This file is no longer here.", "not_found")
        val bytes = document.text.toByteArray(Charsets.UTF_8)
        val base = document.baseVersion?.toIntOrNull()
            ?: document.versionNumber
            ?: throw DriveError(DriveError.Kind.Conflict, "This file was changed somewhere else.", "conflict")
        val remote = try {
            core.get(id)
        } catch (e: DriveError) {
            if (e.kind != DriveError.Kind.Offline && e.kind != DriveError.Kind.Unreachable) throw e
            val number = if (queue.sentSave(id) == base) base + 1 else base
            val saved = queue.save(bytes, cached.name, id, cached.parent, number)
            return document.copy(
                versionNumber = if (saved) number + 1 else null,
                baseVersion = (if (saved) number + 1 else number).toString(),
            )
        }
        if (remote.isTrashed) {
            throw DriveError(DriveError.Kind.Refused, "This file is in Trash. Save your text as a new file.", "trashed")
        }
        val sent = queue.sentSave(id)
        val current = remote.versionNumber ?: 1
        // One version further can be this editor's own last save, sent after it was told that it waits.
        if (current != base && !(current == base + 1 && sent == base)) {
            queue.outdated(id)
            throw DriveError(DriveError.Kind.Conflict, "This file was changed somewhere else.", "conflict")
        }
        val saved = queue.save(bytes, remote.name, id, remote.parentId, current)
        if (!saved) return document.copy(versionNumber = null, baseVersion = current.toString())
        val version = runCatching { core.get(id).versionNumber }.getOrNull() ?: (current + 1)
        runCatching { core.pull() }
        core.announce()
        texts[id] = core.item(remote)
        return document.copy(versionNumber = version, baseVersion = version.toString())
    }

    private suspend fun text(item: FileItem): TextDocument {
        texts[item.id] = item
        val mayEdit = !item.readOnly && !foreign(item.id)
        val waiting = queue()?.let { q -> runCatching { q.waitingSave(item.id) }.getOrNull() }
        if (waiting != null) {
            val file = File(waiting.first)
            if (file.isFile) {
                val bytes = withContext(Dispatchers.IO) { file.readBytes() }
                val decoded = decodeOrNull(bytes)
                return TextDocument(
                    id = item.id,
                    text = decoded ?: "",
                    baseVersion = waiting.second.toString(),
                    kind = item.kind,
                    editable = mayEdit && decoded != null,
                    versionNumber = null,
                )
            }
        }
        val limits = c.core { previewLimits() }
        if (item.size > 0 && item.size.toULong() > limits.textBytes) throw tooLarge()
        // The number first: a version that arrives while the file is read must count as a newer one.
        val data = runCatching { core.current(item.id) }.getOrNull()
        val file = materialize(item.id, item, folderOf(item.id))
        return document(item, file, data?.versionNumber)
    }

    private suspend fun document(item: FileItem, file: File, version: Int?): TextDocument {
        val limits = c.core { previewLimits() }
        if (item.size > 0 && item.size.toULong() > limits.textBytes) throw tooLarge()
        val bytes = withContext(Dispatchers.IO) { file.readBytes() }
        val mayEdit = !item.readOnly && !foreign(item.id)
        val base = version?.toString()
        if (bytes.any { it == 0.toByte() }) {
            return TextDocument(
                id = item.id, text = "", baseVersion = base, kind = item.kind, editable = false,
                versionNumber = version, readOnlyReason = TextDocument.ReadOnlyReason.Binary,
            )
        }
        val decoded = decodeOrNull(bytes) ?: return TextDocument(
            id = item.id, text = "", baseVersion = base, kind = item.kind, editable = false,
            versionNumber = version, readOnlyReason = TextDocument.ReadOnlyReason.NotUTF8,
        )
        if (decoded.length.toULong() > limits.textChars) {
            val cap = min(limits.textChars.toLong(), Int.MAX_VALUE.toLong()).toInt()
            val prefix = if (cap >= decoded.length) decoded else decoded.substring(0, cap)
            return TextDocument(
                id = item.id, text = prefix, baseVersion = base, kind = item.kind, editable = false,
                versionNumber = version, totalLines = countLines(decoded),
                readOnlyReason = TextDocument.ReadOnlyReason.TooLarge,
            )
        }
        return TextDocument(
            id = item.id, text = decoded, baseVersion = base, kind = item.kind,
            editable = mayEdit && version != null, versionNumber = version,
        )
    }

    private fun decodeOrNull(bytes: ByteArray): String? = try {
        val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        decoder.decode(ByteBuffer.wrap(bytes)).toString()
    } catch (_: CharacterCodingException) {
        null
    }

    private fun countLines(text: String): Int {
        if (text.isEmpty()) return 0
        var lines = 1
        for (ch in text) if (ch == '\n') lines++
        return lines
    }

    private suspend fun foreign(id: FileID): Boolean = try {
        c.core { isForeignItemId(id) }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        false
    }

    override suspend fun mediaInfo(id: FileID): MediaInfo {
        core.gate(id)
        val data = core.current(id)
        val item = core.item(data)
        val from = backupDevice(data)
        return when (item.kind) {
            FileKind.Image, FileKind.Raw -> imageInfo(item, data, from)
            FileKind.Video -> videoInfo(item, data, from)
            else -> MediaInfo(from = from)
        }
    }

    private suspend fun imageInfo(item: FileItem, data: FileData, from: String?): MediaInfo {
        var taken: Instant? = null
        var camera: String? = null
        var lens: String? = null
        var exposure: String? = null
        var focal: String? = null
        var width: Int? = null
        var height: Int? = null
        val file = runCatching { materialize(item.id, item, folderOf(item.id)) }.getOrNull()
        if (file != null) {
            val exif = runCatching { ExifInterface(file.absolutePath) }.getOrNull()
            if (exif != null) {
                taken = takenAt(exif)
                camera = cameraOf(exif)
                lens = exif.getAttribute(ExifInterface.TAG_LENS_MODEL)?.trim()?.takeIf { it.isNotEmpty() }
                exposure = exposureOf(exif)
                focal = focalOf(exif)
                val dims = dimensionsOf(exif)
                width = dims.first
                height = dims.second
            }
        }
        val preview = previewOf(item.id, data)
        return MediaInfo(
            taken = taken,
            from = from,
            camera = camera,
            lens = lens,
            exposure = exposure,
            focalLength = focal,
            width = width,
            height = height,
            preview = preview?.first,
            previewBytes = preview?.second,
        )
    }

    private suspend fun videoInfo(item: FileItem, data: FileData, from: String?): MediaInfo {
        val preview = previewOf(item.id, data)
        return MediaInfo(from = from, preview = preview?.first, previewBytes = preview?.second)
    }

    private suspend fun previewOf(id: FileID, data: FileData): Pair<String, Long?>? {
        val json = runCatching { c.http.json("GET", "/api/v1/files/$id", null) }.getOrNull()
        val has = json?.optBoolean("has_preview", data.hasPreview) ?: data.hasPreview
        if (!has) return null
        val px = json?.optInt("preview_px", data.previewPx?.toInt() ?: 0)?.takeIf { it > 0 }
            ?: data.previewPx?.toInt()?.takeIf { it > 0 }
            ?: 0
        val format = (json?.optString("preview_format")?.takeIf { it.isNotBlank() && it != "null" }
            ?: data.previewFormat ?: "").uppercase(Locale.US)
        val bytes = json?.optLong("preview_bytes", -1L)?.takeIf { it >= 0L }
        val label = buildString {
            if (px > 0) append(if (px == 3840) "4K" else "$px px")
            if (format.isNotEmpty()) {
                if (isNotEmpty()) append(' ')
                append(format)
            }
        }
        if (label.isEmpty()) return null
        return label to bytes
    }

    private suspend fun backupDevice(data: FileData): String? {
        val up = mutableListOf<FileData>()
        val seen = HashSet<String>()
        var here: FileData? = data
        while (here != null && seen.add(here.id) && up.size < 64) {
            up += here
            val parent = here.parentId ?: break
            here = runCatching { core.current(parent) }.getOrNull()
        }
        val chain = up.reversed()
        if (chain.size > 1 && chain.first().systemRole == "backups_root") return chain[1].name
        return null
    }

    internal suspend fun materialize(id: FileID, item: FileItem, folder: File): File {
        val data = core.get(id)
        val file = downloadData(data)
        val h = core.handles()
        val outcome = if (data.sizeBytes > SAVE_LIMIT_BYTES.toULong()) {
            withContext(Dispatchers.IO) { folder.mkdirs() }
            c.core { h.downloads.saveTo(file, folder.absolutePath, keptName(item.name)) }
        } else {
            c.core { h.downloads.open(file) }
        }
        if (outcome.kind == "hand_off") {
            withContext(Dispatchers.IO) { folder.mkdirs() }
            val saved = c.core { h.downloads.saveTo(file, folder.absolutePath, keptName(item.name)) }
            if (saved.kind == "hand_off") throw tooLarge()
            val got = File(saved.path ?: File(folder, keptName(item.name)).absolutePath)
            if (!got.isFile) throw tooLarge()
            return got
        }
        val path = outcome.path ?: File(folder, keptName(item.name)).absolutePath.takeIf { File(it).isFile } ?: throw tooLarge()
        val got = File(path)
        if (!got.isFile) throw DriveError(DriveError.Kind.Unreadable, "This file could not be read.", "unreadable")
        return got
    }

    internal fun downloadData(d: FileData): DownloadData {
        val chunk = d.chunkSizeBytes
        val count = d.chunkCount
        val version = d.objectVersionId
        if (chunk == null || count == null || version == null) {
            throw DriveError(DriveError.Kind.Unreadable, "This file cannot be read.", "unreadable")
        }
        return DownloadData(d.id, d.nameEncrypted, d.sizeBytes, chunk, count, version, d.sharedRootId != null)
    }

    private fun queue(): LiveTransfers? = runCatching {
        DriveLive.services.transfers as? LiveTransfers
    }.getOrNull()

    private fun folderPath(id: FileID): File = File(File(c.cacheDir(), "open"), id)

    private fun folderOf(id: FileID): File = folderPath(id).also { it.mkdirs() }

    private class StreamHolder(val reader: RangeReaderHandle, val source: MediaSource) {
        fun close() {
            runCatching { reader.close() }
        }
    }

    private companion object {
        const val SAVE_LIMIT_BYTES = 500L * 1024L * 1024L
        const val PREFETCH_BYTES = 30L * 1024L * 1024L
        val EXIF_DATE: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy:MM:dd HH:mm:ss")
        val EXIF_OFFSET: Regex = Regex("[+-]\\d{2}:\\d{2}")
    }
}

internal fun tooLarge(): DriveError =
    DriveError(DriveError.Kind.TooLarge, "This file is too large to preview here.", "too_large")

internal fun safeName(name: String): String {
    val cleaned = name.replace('/', '_').replace('\\', '_').replace('\u0000', '_')
    val trimmed = cleaned.trim().trimEnd('.')
    return if (trimmed.isEmpty() || trimmed == "." || trimmed == "..") "file" else trimmed
}

private fun keptName(name: String): String {
    val ext = name.substringAfterLast('.', "").takeIf { it.isNotEmpty() && it.length <= 8 && it.all { ch -> ch.isLetterOrDigit() } }
    return if (ext != null) "content.$ext" else "content"
}

private fun cameraOf(exif: ExifInterface): String? {
    val make = exif.getAttribute(ExifInterface.TAG_MAKE)?.trim()?.takeIf { it.isNotEmpty() }
    val model = exif.getAttribute(ExifInterface.TAG_MODEL)?.trim()?.takeIf { it.isNotEmpty() }
    if (make == null) return model
    if (model == null) return make
    return if (model.startsWith(make, ignoreCase = true)) model else "$make $model"
}

private fun exposureOf(exif: ExifInterface): String? {
    val iso = exif.getAttribute(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY)?.trim()?.takeIf { it.isNotEmpty() }
        ?: exif.getAttribute(ExifInterface.TAG_ISO_SPEED_RATINGS)?.trim()?.takeIf { it.isNotEmpty() }
    val shutter = numberOrFraction(exif.getAttribute(ExifInterface.TAG_EXPOSURE_TIME))
    val fNumber = numberOrFraction(exif.getAttribute(ExifInterface.TAG_F_NUMBER))
        ?: numberOrFraction(exif.getAttribute(ExifInterface.TAG_APERTURE_VALUE))?.let { 2.0.pow(it / 2.0) }
    val parts = ArrayList<String>(3)
    if (iso != null) parts += "ISO $iso"
    if (shutter != null) {
        parts += if (shutter > 0.0 && shutter < 1.0) {
            "1/${round(1.0 / shutter).toInt()} s"
        } else {
            "${number(shutter)} s"
        }
    }
    if (fNumber != null) parts += "f/${number(fNumber)}"
    return parts.takeIf { it.isNotEmpty() }?.joinToString(" · ")
}

private fun focalOf(exif: ExifInterface): String? {
    val value = numberOrFraction(exif.getAttribute(ExifInterface.TAG_FOCAL_LENGTH)) ?: return null
    return if (value > 0.0) "${number(value)} mm" else null
}

private fun dimensionsOf(exif: ExifInterface): Pair<Int?, Int?> {
    var width = exif.getAttributeInt(ExifInterface.TAG_PIXEL_X_DIMENSION, 0).takeIf { it > 0 }
    var height = exif.getAttributeInt(ExifInterface.TAG_PIXEL_Y_DIMENSION, 0).takeIf { it > 0 }
    if (width == null) width = exif.getAttribute(ExifInterface.TAG_IMAGE_WIDTH)?.toIntOrNull()
    if (height == null) height = exif.getAttribute(ExifInterface.TAG_IMAGE_LENGTH)?.toIntOrNull()
    val orientation = exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
    if (width != null && height != null && orientation in 5..8) return height to width
    return width to height
}

private fun takenAt(exif: ExifInterface): Instant? {
    val raw = exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL)?.trim()?.takeIf { it.isNotEmpty() }
        ?: exif.getAttribute(ExifInterface.TAG_DATETIME)?.trim()?.takeIf { it.isNotEmpty() }
        ?: return null
    val offset = exif.getAttribute(ExifInterface.TAG_OFFSET_TIME_ORIGINAL)?.trim()
    return runCatching {
        val local = LocalDateTime.parse(raw, DateTimeFormatter.ofPattern("yyyy:MM:dd HH:mm:ss"))
        val zone: ZoneId = if (offset != null && Regex("[+-]\\d{2}:\\d{2}").matches(offset)) {
            ZoneOffset.of(offset)
        } else {
            ZoneId.systemDefault()
        }
        local.atZone(zone).toInstant()
    }.getOrNull()
}

private fun numberOrFraction(raw: String?): Double? {
    val text = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val slash = text.indexOf('/')
    if (slash > 0) {
        val top = text.substring(0, slash).trim().toDoubleOrNull() ?: return null
        val bottom = text.substring(slash + 1).trim().toDoubleOrNull() ?: return null
        return if (bottom == 0.0) null else top / bottom
    }
    return text.toDoubleOrNull()
}

private fun number(value: Double): String {
    if (value == value.toLong().toDouble()) return value.toLong().toString()
    return String.format(Locale.US, "%.1f", value).trimEnd('0').trimEnd('.')
}
