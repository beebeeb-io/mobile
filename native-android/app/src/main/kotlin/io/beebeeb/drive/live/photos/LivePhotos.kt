package io.beebeeb.drive.live.photos

import android.content.Context
import android.os.StatFs
import io.beebeeb.drive.core.CameraRoll
import io.beebeeb.drive.core.DriveError
import io.beebeeb.drive.core.FileID
import io.beebeeb.drive.core.FileItem
import io.beebeeb.drive.core.Page
import io.beebeeb.drive.core.PhotoListingNotice
import io.beebeeb.drive.core.PhotoSection
import io.beebeeb.drive.core.PhotoSource
import io.beebeeb.drive.core.PhotoTotals
import io.beebeeb.drive.core.PhotosService
import io.beebeeb.drive.core.PreviewSettings
import io.beebeeb.drive.core.PreviewUsage
import io.beebeeb.drive.core.RebuildState
import io.beebeeb.drive.live.LiveContext
import io.beebeeb.drive.live.files.FileCore
import java.io.File
import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import uniffi.beebeeb_uniffi.AuthHttpRequest
import uniffi.beebeeb_uniffi.FileData
import uniffi.beebeeb_uniffi.FileSortKind
import uniffi.beebeeb_uniffi.PreviewKind
import uniffi.beebeeb_uniffi.StoreHandle
import uniffi.beebeeb_uniffi.previewKind

/**
 * Photos and the previews of the backup: one timeline of the Drive folders and the camera roll backups the person
 * chose, plus the setting that has Beebeeb make smaller previews of backed-up photos and the job that remakes them.
 * Kotlin form of the iPhone's `LivePhotos`, on top of [FileCore].
 *
 * The grid comes from the list in core's store, so it opens offline too. The choice of folders lives in the account's
 * `photo_sources` preference, kept here so the chips answer at once, and asked for again in the background.
 */
class LivePhotos(private val c: LiveContext) : PhotosService {
    private val core: FileCore = FileCore.of(c)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val changesFlow = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    override val changes: Flow<Unit> = changesFlow.asSharedFlow()

    override val rebuildState: StateFlow<RebuildState> = PreviewJob.rebuildState

    /** The grid is read from the list on this phone; nothing is left half listed. */
    override val listingNotice: StateFlow<PhotoListingNotice?> = MutableStateFlow(null)

    @Volatile
    private var asked = 0L

    private val prefs get() = c.app.getSharedPreferences("drive_photo_live", Context.MODE_PRIVATE)

    init {
        c.onFilesChanged { changesFlow.tryEmit(Unit) }
        c.onOpen {
            val settings = runCatching { previewSettings() }.getOrNull()
            if (settings != null && settings.enabled) PreviewJob.resume(c, settings)
        }
        c.onSignOut("photo previews", needsServer = false) {
            PreviewJob.stop(c.app, forget = true)
            PreviewJob.clearPreviewSetting(c.app)
            c.userId?.let { prefs.edit().remove(choiceKey(it)).apply() }
            runCatching { trim(0) }
            true
        }
    }

    // Grid

    override suspend fun sections(source: PhotoSource): List<PhotoSection> {
        var found = days(source)
        // Before the first sync has ended, an empty grid may only be one that was not read yet.
        if (found.isEmpty() && core.firstLoad.value != null) {
            withTimeoutOrNull(15_000) { core.firstLoad.first { it == null } }
            found = days(source)
        }
        val zone = ZoneId.systemDefault()
        return found.map { day ->
            val start = Instant.ofEpochMilli(day.newestMs).atZone(zone).toLocalDate().atStartOfDay(zone).toInstant()
            PhotoSection(start, day.count.toLong().coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
        }
    }

    private suspend fun days(source: PhotoSource): List<uniffi.beebeeb_uniffi.PhotoDayData> {
        val folders = folders(source)
        // To core, no folder at all means the whole Drive.
        if (folders.isEmpty()) return emptyList()
        val store = core.handles().store
        return c.core { c.client.files().photoDays(store, folders) }
    }

    override suspend fun photos(section: PhotoSection, from: PhotoSource, after: String?): Page<FileItem> {
        val folders = folders(from)
        if (folders.isEmpty()) return Page(emptyList())
        val zone = ZoneId.systemDefault()
        val day = section.day.atZone(zone).toLocalDate()
        val fromMs = day.atStartOfDay(zone).toInstant().toEpochMilli()
        val untilMs = day.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
        val store = core.handles().store
        return c.core {
            val page = c.client.files().photosPage(store, folders, fromMs, untilMs, after, 200u)
            try {
                Page(page.records().map { core.item(it) }, page.nextCursor())
            } finally {
                page.close()
            }
        }
    }

    override suspend fun totals(source: PhotoSource): PhotoTotals {
        val folders = folders(source)
        if (folders.isEmpty()) return PhotoTotals(0, 0, 0)
        val store = core.handles().store
        return c.core {
            var photos = 0
            var videos = 0
            var bytes = 0L
            var after: String? = null
            do {
                val page = c.client.files().photosPage(store, folders, null, null, after, 500u)
                try {
                    for (d in page.records()) {
                        if (previewKind(d.name, d.mimeType) == PreviewKind.VIDEO) videos++ else photos++
                        bytes += d.sizeBytes.toLong()
                    }
                    after = page.nextCursor()
                } finally {
                    page.close()
                }
            } while (after != null)
            PhotoTotals(photos, videos, bytes)
        }
    }

    // Sources

    /** The folders the grid reads for a source. A locked one is left out until it is unlocked. */
    private suspend fun folders(source: PhotoSource): List<String> {
        val inside = core.inLockedFolders()
        fun open(id: FileID): Boolean = core.isOpen(id) && id !in inside
        var found = when (source) {
            is PhotoSource.Folder -> {
                if (!open(source.id)) throw DriveError(DriveError.Kind.Locked, "This folder is locked.", "locked")
                return listOf(source.id)
            }
            is PhotoSource.All -> sources().filter(::open)
            is PhotoSource.CameraRoll -> emptyList()
        }
        val camera = choice().optJSONObject("camera_roll")
        if (camera?.optBoolean("enabled", true) ?: true) {
            val selected = camera?.optJSONArray("devices")?.let { arr ->
                (0 until arr.length()).map { arr.optString(it) }.filter { it.isNotEmpty() }.toSet()
            }
            found += rolls().filter { selected == null || it.first in selected }.map { it.third }
        }
        return found
    }

    /** Every device under Backups that has a camera roll folder: device id, device name, folder id. */
    private suspend fun rolls(): List<Triple<String, String, String>> {
        val store = core.handles().store
        return c.core {
            val files = c.client.files()
            val top = allChildren(files, store, null)
            val root = top.firstOrNull { it.isFolder && it.systemRole == "backups_root" }
                ?: top.firstOrNull { it.isFolder && it.name == "Backups" }
                ?: return@core emptyList()
            val out = mutableListOf<Triple<String, String, String>>()
            for (device in allChildren(files, store, root.id)) {
                if (!device.isFolder) continue
                val roll = allChildren(files, store, device.id)
                    .firstOrNull { it.isFolder && it.name == "Camera Roll" } ?: continue
                out += Triple(device.id, device.name, roll.id)
            }
            out
        }
    }

    private fun allChildren(
        files: uniffi.beebeeb_uniffi.FileServiceHandle,
        store: StoreHandle,
        parent: String?,
    ): List<FileData> {
        val out = mutableListOf<FileData>()
        var after: String? = null
        do {
            val page = files.childrenPage(store, parent, FileSortKind.NAME, after, 500u)
            try {
                out += page.records()
                after = page.nextCursor()
            } finally {
                page.close()
            }
        } while (after != null)
        return out
    }

    /** What shows in Photos, for the whole account: the last one read, asked again in the background. */
    private suspend fun choice(): JSONObject {
        val user = c.userId ?: return JSONObject()
        val kept = readKept(user)
        if (kept == null) return readChoice(user)
        if (System.currentTimeMillis() - asked > 60_000) {
            asked = System.currentTimeMillis()
            scope.launch { runCatching { readChoice(user) } }
        }
        return kept
    }

    private suspend fun readChoice(user: String): JSONObject {
        asked = System.currentTimeMillis()
        val kept = readKept(user)
        val value = try {
            getPreference("photo_sources") ?: JSONObject()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            return kept ?: JSONObject()
        }
        if (c.userId != user) return value
        keep(user, value)
        if (kept != null && kept.toString() != value.toString()) changesFlow.tryEmit(Unit)
        return value
    }

    private fun choiceKey(user: String): String = "photo_sources.$user"

    private fun readKept(user: String): JSONObject? {
        val raw = prefs.getString(choiceKey(user), null) ?: return null
        return runCatching { JSONObject(raw) }.getOrNull()
    }

    private fun keep(user: String, value: JSONObject) {
        prefs.edit().putString(choiceKey(user), value.toString()).apply()
    }

    /** Changed on the server's copy, never on the one kept here. */
    private suspend fun choose(key: String, value: Any) {
        val all = getPreference("photo_sources")?.let { JSONObject(it.toString()) } ?: JSONObject().apply {
            put("camera_roll", JSONObject().put("enabled", true).put("devices", "all"))
            put("folders", JSONArray())
        }
        all.put(key, value)
        setPreference("photo_sources", all)
        c.userId?.let { keep(it, all) }
        changesFlow.tryEmit(Unit)
    }

    override suspend fun sources(): List<FileID> {
        val arr = choice().optJSONArray("folders") ?: return emptyList()
        return (0 until arr.length()).mapNotNull { arr.optString(it).takeIf { s -> s.isNotEmpty() } }
    }

    override suspend fun setSources(folders: List<FileID>) {
        choose("folders", JSONArray(folders))
    }

    override suspend fun cameraRoll(): CameraRoll {
        val saved = choice().optJSONObject("camera_roll")
        val found = rolls()
        val store = core.handles().store
        val counts = found.map { roll ->
            c.core {
                c.client.files().photoDays(store, listOf(roll.third))
                    .sumOf { it.count.toLong().coerceAtMost(Int.MAX_VALUE.toLong()) }.toInt()
            }
        }
        val devices = found.mapIndexed { i, roll ->
            CameraRoll.Device(
                id = roll.first,
                name = roll.second,
                count = counts[i],
                thisDevice = roll.third == PreviewJob.ownDeviceFolder,
            )
        }
        val selected = saved?.optJSONArray("devices")?.let { arr ->
            (0 until arr.length()).map { arr.optString(it) }.filter { it.isNotEmpty() }
        }
        return CameraRoll(enabled = saved?.optBoolean("enabled", true) ?: true, devices = devices, selected = selected)
    }

    override suspend fun setCameraRoll(cameraRoll: CameraRoll) {
        val devices: Any = cameraRoll.selected?.let { JSONArray(it) } ?: "all"
        choose("camera_roll", JSONObject().put("enabled", cameraRoll.enabled).put("devices", devices))
    }

    // Previews

    override suspend fun previewSettings(): PreviewSettings {
        val saved = getPreference("photo_previews")
        val enabled = saved?.optBoolean("enabled", false) ?: false
        val px = saved?.optInt("px", 2560)?.takeIf { it in PreviewSettings.sizes } ?: 2560
        // Android writes previews as JPEG; it has no HEIC encoder.
        val settings = PreviewSettings(enabled = enabled, format = PreviewSettings.Format.Jpeg, pixels = px)
        mirror(settings)
        return settings
    }

    /** The backup worker reads this copy after each upload, only for this account. */
    private fun mirror(settings: PreviewSettings) {
        val user = c.userId ?: return
        PreviewJob.savePreviewSetting(c.app, user, settings.enabled, "jpeg", settings.pixels)
    }

    override suspend fun apply(settings: PreviewSettings) {
        val px = settings.pixels.takeIf { it in PreviewSettings.sizes } ?: 2560
        val saved = PreviewSettings(enabled = settings.enabled, format = PreviewSettings.Format.Jpeg, pixels = px)
        setPreference(
            "photo_previews",
            JSONObject().put("enabled", saved.enabled).put("format", "jpeg").put("px", px),
        )
        mirror(saved)
        stopRebuild()
        if (saved.enabled) {
            PreviewJob.start(c, saved, all = false)
        } else {
            val answer = c.http.send(
                AuthHttpRequest(method = "DELETE", path = "/api/v1/files/previews", bodyJson = null, needsSession = true, confirmToken = null),
            )
            if (answer.status.toInt() >= 300) {
                throw DriveError(DriveError.Kind.Other, "The stored previews could not be removed.", "previews")
            }
            PreviewJob.forget(c.app)
            PreviewJob.rebuildState.value = RebuildState()
            trim(0)
        }
    }

    override suspend fun rebuild() {
        val settings = previewSettings()
        if (settings.enabled) PreviewJob.start(c, settings, all = true)
    }

    override fun stopRebuild() {
        PreviewJob.stop(c.app, forget = true)
    }

    override suspend fun clear() {
        trim(0)
    }

    override suspend fun compare(id: FileID, settings: PreviewSettings?): Pair<ByteArray, ByteArray> {
        val used = settings ?: previewSettings()
        val px = used.pixels.takeIf { it in PreviewSettings.sizes } ?: 2560
        val asset = PreviewJob.uploaded(c.app)[id]
            ?: throw DriveError(DriveError.Kind.NotFound, "The original of this photo is not on this phone.", "not_found")
        val bytes = withContext(Dispatchers.IO) { PreviewJob.original(c.app, asset) }
            ?: throw DriveError(DriveError.Kind.NotFound, "The original of this photo is not on this phone.", "not_found")
        return withContext(Dispatchers.Default) {
            val original = encodeJpeg(bytes, 3840, 100f)
                ?: throw DriveError(DriveError.Kind.Unreadable, "This photo could not be read on this phone.", "unreadable")
            val preview = encodeFitting(bytes, px, PreviewJob.MAX_ENCODED_BYTES)
                ?: throw DriveError(DriveError.Kind.Unreadable, "This photo could not be read on this phone.", "unreadable")
            original to preview
        }
    }

    override suspend fun usage(of settings: PreviewSettings): PreviewUsage {
        val count = runCatching { PreviewJob.missing(c, settings).size }.getOrDefault(0)
        // Typical size of one preview.
        val typical = mapOf(
            1280 to 420_000L,
            1920 to 760_000L,
            2560 to 1_250_000L,
            3840 to 2_200_000L,
        )
        val gb = 1L shl 30
        val stat = runCatching { StatFs(c.cacheDir().path) }.getOrNull()
        val total = stat?.totalBytes ?: 0L
        val free = stat?.availableBytes ?: 0L
        val limit = PreviewJob.cacheLimit(c.app) ?: minOf(20 * gb, total / 10)
        val stored = runCatching { c.http.json("GET", "/api/v1/files/previews/summary") }.getOrNull()
        val storedPhotos = stored?.takeIf { it.has("count") && !it.isNull("count") }?.optInt("count")
        val storedBytes = stored?.takeIf { it.has("totalBytes") && !it.isNull("totalBytes") }?.optLong("totalBytes")
        val skipped = PreviewJob.skipped(c.app)
        return PreviewUsage(
            photos = count,
            estimatedBytes = typical[settings.pixels]?.times(count.toLong()),
            skipped = skipped,
            cacheBytes = cacheBytes(),
            cacheLimit = limit,
            cacheLimitRange = gb..maxOf(2 * gb, free / 2),
            storedPhotos = storedPhotos,
            storedBytes = storedBytes,
        )
    }

    override suspend fun setCacheLimit(bytes: Long) {
        PreviewJob.setCacheLimit(c.app, bytes)
        trim(bytes)
    }

    // The on-phone preview folder.

    private fun cacheDir(): File = File(c.cacheDir(), "photo-previews-v1")

    private fun cacheBytes(): Long {
        val dir = cacheDir()
        if (!dir.exists()) return 0L
        var total = 0L
        dir.walkTopDown().forEach { if (it.isFile) total += it.length() }
        return total
    }

    private fun trim(to: Long) {
        val dir = cacheDir()
        if (dir.exists() && cacheBytes() > to) dir.deleteRecursively()
    }

    // The account's preferences.

    private suspend fun getPreference(key: String): JSONObject? {
        val answer = try {
            c.http.json("GET", "/api/v1/preferences/$key")
        } catch (e: DriveError) {
            if (e.kind == DriveError.Kind.NotFound) return null
            throw e
        } catch (e: CancellationException) {
            throw e
        }
        val value = answer.opt("value") ?: return answer
        return when (value) {
            is String -> runCatching { JSONObject(value) }.getOrNull()
            is JSONObject -> value
            else -> null
        }
    }

    private suspend fun setPreference(key: String, value: JSONObject) {
        c.http.json("PUT", "/api/v1/preferences/$key", JSONObject().put("value", value))
    }
}
