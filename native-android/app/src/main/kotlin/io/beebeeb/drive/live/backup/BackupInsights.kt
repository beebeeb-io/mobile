package io.beebeeb.drive.live.backup

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import io.beebeeb.drive.core.BackupAlbum
import io.beebeeb.drive.core.BackupInsights
import io.beebeeb.drive.core.BackupSettings
import io.beebeeb.drive.live.LiveContext
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale

/**
 * What the backup's manifest and the phone's photo library say: counts, bytes, the last week of uploads and the
 * failures to show. The manifest table has no upload time or error text, so the last week uses the file's
 * modification time (or when its record was made) and a failure says "Upload failed"; the last full scan is the
 * end of the last backup pass.
 */
internal object BackupInsightsStore {
    private const val DB = "beebeeb-backup.db"
    private const val DAYS_RECENT = 7
    private const val RETRY_LIMIT = 3L
    private const val FAILURE_REASON = "Upload failed"
    private const val UNREADABLE_REASON = "Couldn't read the photo"
    private const val LOG_NAME = "beebeeb-backup-log.txt"

    data class Counts(
        val uploaded: Int = 0,
        val queued: Int = 0,
        val failed: Int = 0,
        val localMissing: Int = 0,
        val removed: Int = 0,
        val total: Int = 0,
        val lastBackupMs: Long? = null,
    )

    fun counts(app: Context): Counts {
        val db = open(app, SQLiteDatabase.OPEN_READWRITE) ?: return Counts()
        try {
            var uploaded = 0
            var queued = 0
            var failed = 0
            var missing = 0
            var removed = 0
            var total = 0
            db.rawQuery("SELECT status, retry_count FROM backup_assets", null).use { c ->
                while (c.moveToNext()) {
                    val status = (if (c.isNull(0)) "" else c.getString(0)) ?: ""
                    val retry = if (c.isNull(1)) 0L else c.getLong(1)
                    total++
                    when {
                        status == "uploaded" -> uploaded++
                        status == "local_missing" -> missing++
                        status == "failed" -> failed++
                        retry >= RETRY_LIMIT -> failed++
                        status == "queued" -> queued++
                        status == "orphaned" || status == "removed" || status == "removed_elsewhere" -> removed++
                    }
                }
            }
            var last: Long? = null
            db.rawQuery("SELECT last_pass_at_ms FROM backup_pass_state WHERE id = 1", null).use { c ->
                if (c.moveToFirst() && !c.isNull(0)) last = c.getLong(0)
            }
            return Counts(uploaded, queued, failed, missing, removed, total, last)
        } catch (_: RuntimeException) {
            return Counts()
        } finally {
            runCatching { db.close() }
        }
    }

    fun read(app: Context, settings: BackupSettings): BackupInsights {
        val c = counts(app)
        val db = open(app, SQLiteDatabase.OPEN_READWRITE)
        var bytes = 0L
        var lastScan: Instant? = null
        val failures = ArrayList<BackupInsights.Failure>()
        val recent = ArrayList<BackupInsights.Day>()
        if (db != null) {
            try {
                db.rawQuery("SELECT CAST(COALESCE(SUM(size_bytes), 0) AS INTEGER) FROM backup_assets WHERE status = 'uploaded'", null).use { cur ->
                    if (cur.moveToFirst() && !cur.isNull(0)) bytes = cur.getLong(0)
                }
                db.rawQuery("SELECT last_pass_at_ms FROM backup_pass_state WHERE id = 1", null).use { cur ->
                    if (cur.moveToFirst() && !cur.isNull(0)) lastScan = Instant.ofEpochMilli(cur.getLong(0))
                }
                val ids = ArrayList<String>()
                db.rawQuery(
                    "SELECT local_asset_id FROM backup_assets WHERE status = 'failed' OR (retry_count >= ? AND status NOT IN ('uploaded', 'local_missing'))",
                    arrayOf(RETRY_LIMIT.toString()),
                ).use { cur ->
                    while (cur.moveToNext()) if (!cur.isNull(0)) ids += cur.getString(0)
                }
                val unread = PhotoBackup.unreadableIds.filter { it !in ids }
                val names = MediaLibrary.names(app, ids + unread)
                for (id in ids) {
                    failures += BackupInsights.Failure(id, names[id] ?: "Photo", FAILURE_REASON)
                }
                for (id in unread) {
                    failures += BackupInsights.Failure(id, names[id] ?: "Photo", UNREADABLE_REASON)
                }
                val cutoff = System.currentTimeMillis() - DAYS_RECENT * 24L * 60 * 60 * 1000
                val zone = ZoneId.systemDefault()
                val days = HashMap<LocalDate, Pair<Int, Long>>()
                db.rawQuery(
                    "SELECT uploaded_at, COALESCE(size_bytes, 0) FROM backup_assets WHERE uploaded_at IS NOT NULL AND status IN ('uploaded', 'local_missing')",
                    null,
                ).use { cur ->
                    while (cur.moveToNext()) {
                        val at = if (cur.isNull(0)) 0L else cur.getLong(0)
                        if (at < cutoff) continue
                        val size = if (cur.isNull(1)) 0L else cur.getLong(1)
                        val day = LocalDate.ofInstant(Instant.ofEpochMilli(at), zone)
                        val prev = days[day]
                        days[day] = if (prev == null) 1 to size else prev.first + 1 to prev.second + size
                    }
                }
                for ((day, v) in days.entries.sortedBy { it.key }) {
                    recent += BackupInsights.Day(day.atStartOfDay(zone).toInstant(), v.first, v.second)
                }
            } catch (_: RuntimeException) {
                // Keep what was read before the table gave up.
            } finally {
                runCatching { db.close() }
            }
        }
        val onDevice = if (settings.albums != null) (c.total - c.localMissing).coerceAtLeast(0)
        else MediaLibrary.count(app, settings.videos)
        return BackupInsights(
            onDevice = onDevice,
            backedUp = c.uploaded,
            waiting = c.queued,
            localMissing = c.localMissing,
            bytes = bytes,
            lastScan = lastScan,
            lastVerified = null,
            recent = recent,
            failures = failures,
        )
    }

    /** Marks every failed item for another try. Returns how many rows changed. */
    fun resetAllFailures(app: Context): Int {
        val db = open(app, SQLiteDatabase.OPEN_READWRITE) ?: return 0
        return try {
            val v = ContentValues().apply { put("retry_count", 0); put("status", "queued"); put("copy_state", "queued") }
            db.update(
                "backup_assets",
                v,
                "status = 'failed' OR (retry_count >= ? AND status NOT IN ('uploaded', 'local_missing'))",
                arrayOf(RETRY_LIMIT.toString()),
            )
        } catch (_: RuntimeException) {
            0
        } finally {
            runCatching { db.close() }
        }
    }

    /** Marks one failed item for another try. Returns how many rows changed. */
    fun resetFailure(app: Context, id: String): Int {
        val db = open(app, SQLiteDatabase.OPEN_READWRITE) ?: return 0
        return try {
            val v = ContentValues().apply { put("retry_count", 0); put("status", "queued"); put("copy_state", "queued") }
            db.update("backup_assets", v, "local_asset_id = ?", arrayOf(id))
        } catch (_: RuntimeException) {
            0
        } finally {
            runCatching { db.close() }
        }
    }

    /** Writes a diagnostic log file for support; [BackupFolder.cleanupExports] later removes old exports. */
    fun exportLog(c: LiveContext, settings: BackupSettings, stoppedWords: String?): File {
        val ins = read(c.app, settings)
        val lines = ArrayList<String>()
        lines += "Beebeeb backup log"
        lines += "Time: ${Instant.now()}"
        lines += "Photos: ${onOff(settings.photos)}, videos: ${onOff(settings.videos)}, Wi-Fi only: ${onOff(settings.wifiOnly)}"
        lines += "Contacts: ${onOff(settings.contacts)}, calendar: ${onOff(settings.calendar)}"
        lines += "Folder: ${PhotoBackup.folder ?: "none"}"
        lines += "Stopped: ${stoppedWords ?: "no"}"
        lines += "Registration: ${PhotoBackup.registrationFailure ?: "ok"}"
        lines += "Last error: ${PhotoBackup.failure ?: "none"}"
        lines += "On device: ${ins.onDevice}, backed up: ${ins.backedUp}, waiting: ${ins.waiting}, local missing: ${ins.localMissing}"
        lines += "Last scan: ${ins.lastScan?.toString() ?: "none"}"
        lines += ""
        lines += "Failures:"
        if (ins.failures.isEmpty()) {
            lines += "None."
        } else {
            for (f in ins.failures) lines += "${f.name} — ${f.reason}"
        }
        val dir = File(File(c.app.noBackupFilesDir, "backup"), "export").apply { mkdirs() }
        val file = File(dir, LOG_NAME)
        file.writeText(lines.joinToString("\n"))
        return file
    }

    private fun onOff(value: Boolean): String = if (value) "on" else "off"

    private fun open(app: Context, mode: Int): SQLiteDatabase? {
        val file = File(File(app.noBackupFilesDir, "backup"), DB)
        if (!file.exists()) return null
        return try {
            SQLiteDatabase.openDatabase(file.path, null, mode)
        } catch (_: RuntimeException) {
            null
        }
    }
}

/** The phone's own photo counts, albums and file names, read straight from MediaStore when allowed. */
internal object MediaLibrary {
    fun hasAccess(app: Context): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val full = granted(app, Manifest.permission.READ_MEDIA_IMAGES)
            val selected = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
                granted(app, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
            return full || selected
        }
        return granted(app, Manifest.permission.READ_EXTERNAL_STORAGE)
    }

    fun videosAllowed(app: Context): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return granted(app, Manifest.permission.READ_MEDIA_VIDEO) ||
                (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
                    granted(app, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED))
        }
        return hasAccess(app)
    }

    fun count(app: Context, videos: Boolean): Int {
        if (!hasAccess(app)) return 0
        var n = countUri(app, MediaStore.Images.Media.EXTERNAL_CONTENT_URI)
        if (videos && videosAllowed(app)) n += countUri(app, MediaStore.Video.Media.EXTERNAL_CONTENT_URI)
        return n
    }

    fun buckets(app: Context, videos: Boolean): List<BackupAlbum> {
        if (!hasAccess(app)) return emptyList()
        val acc = HashMap<String, Pair<String, Int>>()
        collectBuckets(app, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, acc)
        if (videos && videosAllowed(app)) collectBuckets(app, MediaStore.Video.Media.EXTERNAL_CONTENT_URI, acc)
        return acc.map { (id, v) -> BackupAlbum(id, v.first, v.second) }
            .sortedWith(compareBy<BackupAlbum> { it.name.lowercase(Locale.ROOT) }.thenBy { it.id })
    }

    /** Display names for manifest asset ids (numeric MediaStore ids or picked content URIs). */
    fun names(app: Context, ids: List<String>): Map<String, String> {
        if (ids.isEmpty()) return emptyMap()
        val out = HashMap<String, String>()
        val numbers = ids.mapNotNull { id -> MediaSource.mediaIdOf(app, id)?.let { it to id } }.toMap()
        val others = ids.filter { it.startsWith("content://") }
        if (numbers.isNotEmpty() && hasAccess(app)) {
            val sel = MediaStore.MediaColumns._ID + " IN (" + numbers.keys.joinToString(",") { "?" } + ")"
            val args = numbers.keys.map { it.toString() }.toTypedArray()
            queryNames(app, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, sel, args, out, numbers)
            if (videosAllowed(app)) {
                queryNames(app, MediaStore.Video.Media.EXTERNAL_CONTENT_URI, sel, args, out, numbers)
            }
        }
        for (raw in others) {
            runCatching {
                val uri = Uri.parse(raw)
                app.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                    if (c.moveToFirst() && !c.isNull(0)) c.getString(0)?.takeIf { it.isNotBlank() }?.let { out[raw] = it }
                }
            }
        }
        return out
    }

    private fun collectBuckets(app: Context, uri: Uri, acc: HashMap<String, Pair<String, Int>>) {
        val proj = arrayOf(MediaStore.MediaColumns.BUCKET_ID, MediaStore.MediaColumns.BUCKET_DISPLAY_NAME)
        runCatching {
            app.contentResolver.query(uri, proj, null, null, null)?.use { c ->
                val idCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns.BUCKET_ID)
                val nameCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns.BUCKET_DISPLAY_NAME)
                while (c.moveToNext()) {
                    val id = if (c.isNull(idCol)) null else c.getString(idCol)
                    if (id.isNullOrBlank()) continue
                    val name = (if (c.isNull(nameCol)) null else c.getString(nameCol))?.takeIf { it.isNotBlank() } ?: "Camera"
                    val prev = acc[id]
                    acc[id] = if (prev == null) name to 1 else prev.first to prev.second + 1
                }
            }
        }
    }

    private fun queryNames(
        app: Context,
        uri: Uri,
        selection: String,
        args: Array<String>,
        out: HashMap<String, String>,
        numbers: Map<Long, String>,
    ) {
        val proj = arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME)
        runCatching {
            app.contentResolver.query(uri, proj, selection, args, null)?.use { c ->
                while (c.moveToNext()) {
                    val number = if (c.isNull(0)) null else c.getLong(0)
                    val name = if (c.isNull(1)) null else c.getString(1)
                    val id = number?.let { numbers[it] }
                    if (id != null && !name.isNullOrBlank()) out[id] = name
                }
            }
        }
    }

    private fun countUri(app: Context, uri: Uri): Int = runCatching {
        app.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns._ID), null, null, null)?.use { it.count } ?: 0
    }.getOrDefault(0)

    private fun granted(app: Context, permission: String): Boolean =
        app.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
}
