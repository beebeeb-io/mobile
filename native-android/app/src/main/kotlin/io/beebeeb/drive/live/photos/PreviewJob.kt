package io.beebeeb.drive.live.photos

import android.content.ContentUris
import android.content.Context
import android.content.SharedPreferences
import android.database.sqlite.SQLiteDatabase
import android.provider.MediaStore
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import io.beebeeb.drive.core.DriveError
import io.beebeeb.drive.core.PreviewSettings
import io.beebeeb.drive.core.RebuildState
import io.beebeeb.drive.live.DriveLive
import io.beebeeb.drive.live.backup.MediaSource
import io.beebeeb.drive.live.LiveContext
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

/** The server's cap on one preview on the wire; nonce and tag take 28 bytes of it. */
/** What the preview run needs from the photo backup (P23): which server files came from this phone and how to read them. */
object PreviewJob {
    const val MAX_ENCODED_BYTES: Int = 8 * 1024 * 1024 - 28
    const val WORK_NAME: String = "photo-previews"

    private const val PREFS = "drive_photo_previews"
    private const val KEY_ENABLED = "preview_enabled"
    private const val KEY_FORMAT = "preview_format"
    private const val KEY_PX = "preview_px"
    private const val KEY_ACCOUNT = "preview_account"
    private const val KEY_CACHE_LIMIT = "preview_cache_limit"
    private const val KEY_REMAINING = "run_remaining"
    private const val KEY_MODE = "run_mode"
    private const val KEY_TOTAL = "run_total"
    private const val KEY_DONE = "run_done"
    private const val KEY_FAILED = "run_failed"

    private val _state = MutableStateFlow(RebuildState())
    val rebuildState: StateFlow<RebuildState> = _state.asStateFlow()

    /** Puts a new state in; the screens that show the job read [rebuildState]. */
    fun setState(state: RebuildState) {
        _state.value = state
    }

    /** Where P23 keeps the backup manifest, when it is not one of the places tried here. */
    @Volatile
    var manifestFile: File? = null

    /** The Backups folder of this phone's own camera roll (P23 sets it), so the roll list can mark it. */
    @Volatile
    var ownDeviceFolder: String? = null

    private val httpClient: OkHttpClient by lazy { OkHttpClient() }

    private fun prefs(app: Context): SharedPreferences = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    // The setting the backup worker reads after each upload, for this account only.

    fun savePreviewSetting(app: Context, userId: String, enabled: Boolean, format: String, px: Int) {
        prefs(app).edit()
            .putBoolean(KEY_ENABLED, enabled)
            .putString(KEY_FORMAT, format)
            .putInt(KEY_PX, px)
            .putString(KEY_ACCOUNT, userId)
            .apply()
    }

    fun currentPreviewSetting(app: Context, userId: String): Pair<String, Int>? {
        if (userId.isEmpty()) return null
        val p = prefs(app)
        if (p.getString(KEY_ACCOUNT, null) != userId) return null
        if (!p.getBoolean(KEY_ENABLED, false)) return null
        val format = p.getString(KEY_FORMAT, null) ?: return null
        val px = p.getInt(KEY_PX, 0)
        if (px !in PreviewSettings.sizes) return null
        return format to px
    }

    fun clearPreviewSetting(app: Context) {
        prefs(app).edit()
            .remove(KEY_ENABLED).remove(KEY_FORMAT).remove(KEY_PX).remove(KEY_ACCOUNT)
            .apply()
    }

    fun cacheLimit(app: Context): Long? =
        prefs(app).getLong(KEY_CACHE_LIMIT, -1L).takeIf { it > 0 }

    fun setCacheLimit(app: Context, bytes: Long) {
        prefs(app).edit().putLong(KEY_CACHE_LIMIT, bytes).apply()
    }

    // The run.

    /** Starts a fresh run: `all` remakes every uploaded photo, else only those missing a preview with these settings. */
    fun start(c: LiveContext, settings: PreviewSettings, all: Boolean) {
        val app = c.app
        val user = c.userId ?: return
        val p = prefs(app)
        p.edit()
            .remove(KEY_REMAINING).remove(KEY_DONE).remove(KEY_FAILED).remove(KEY_TOTAL)
            .putString(KEY_MODE, if (all) "all" else "missing")
            .putString(KEY_FORMAT, "jpeg")
            .putInt(KEY_PX, settings.pixels)
            .putString(KEY_ACCOUNT, user)
            .apply()
        _state.value = RebuildState(RebuildState.Phase.Running, 0, 0, 0)
        schedule(app, replace = true, px = settings.pixels)
    }

    /** Goes on with an unfinished run, if the setting is still enabled. True when work was put back. */
    fun resume(c: LiveContext, settings: PreviewSettings): Boolean {
        val app = c.app
        val p = prefs(app)
        val left = parseList(p.getString(KEY_REMAINING, null))
        if (left.isEmpty()) return false
        if (_state.value.phase == RebuildState.Phase.Running) return false
        _state.value = RebuildState(
            RebuildState.Phase.Running,
            p.getInt(KEY_DONE, 0),
            p.getInt(KEY_TOTAL, 0),
            p.getInt(KEY_FAILED, 0),
        )
        schedule(app, replace = false, px = settings.pixels)
        return true
    }

    /** Stops the job. [forget] drops what is left (a sign-out); a stop by the person keeps nothing to go on either. */
    fun stop(app: Context, forget: Boolean) {
        runCatching { WorkManager.getInstance(app).cancelUniqueWork(WORK_NAME) }
        if (forget) {
            clearRun(app)
            _state.value = RebuildState()
        } else {
            val current = _state.value
            _state.value = RebuildState(RebuildState.Phase.Stopped, current.done, current.total, current.failed)
        }
    }

    /** Drops what is left of the run and its counters; the setting stays. */
    fun forget(app: Context) {
        clearRun(app)
    }

    private fun clearRun(app: Context) {
        prefs(app).edit()
            .remove(KEY_REMAINING).remove(KEY_MODE)
            .remove(KEY_TOTAL).remove(KEY_DONE).remove(KEY_FAILED)
            .apply()
    }

    private fun schedule(app: Context, replace: Boolean, px: Int) {
        val request = OneTimeWorkRequestBuilder<PreviewWorker>()
            .setInputData(workDataOf("px" to px, "format" to "jpeg"))
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .build()
        val policy = if (replace) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP
        runCatching { WorkManager.getInstance(app).enqueueUniqueWork(WORK_NAME, policy, request) }
    }

    // The photos of the backup manifest.

    private fun manifest(app: Context): SQLiteDatabase? {
        val candidates = listOfNotNull(
            manifestFile,
            File(app.noBackupFilesDir, "backup/beebeeb-backup.db"),
            File(app.filesDir, "backup/beebeeb-backup.db"),
            File(app.filesDir, "SQLite/beebeeb-backup.db"),
            File(app.noBackupFilesDir, "SQLite/beebeeb-backup.db"),
        )
        for (file in candidates) {
            if (!file.isFile) continue
            val db = runCatching { SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY) }.getOrNull()
            if (db != null) return db
        }
        return null
    }

    /** Server file id -> the MediaStore id of the photo on this phone it was uploaded from. */
    fun uploaded(app: Context): Map<String, Long> {
        val db = manifest(app) ?: return emptyMap()
        val out = HashMap<String, Long>()
        try {
            db.rawQuery(
                "SELECT remote_file_id, local_asset_id FROM backup_assets " +
                    "WHERE status IN ('uploaded', 'orphaned') AND remote_file_id IS NOT NULL " +
                    "AND local_asset_id IS NOT NULL",
                null,
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    val fileId = cursor.getString(0)
                    val asset = cursor.getString(1)?.let { MediaSource.mediaIdOf(app, it) } ?: continue
                    if (!fileId.isNullOrEmpty()) out[fileId] = asset
                }
            }
        } catch (_: Throwable) {
        } finally {
            runCatching { db.close() }
        }
        return out
    }

    /** Uploaded photos whose original is no longer on this phone. */
    fun skipped(app: Context): Int {
        val db = manifest(app) ?: return 0
        return try {
            db.rawQuery(
                "SELECT COUNT(*) FROM backup_assets WHERE status IN ('orphaned', 'local_missing') " +
                    "AND asset_type = 'photo' AND remote_file_id IS NOT NULL",
                null,
            ).use { cursor -> if (cursor.moveToFirst()) cursor.getInt(0) else 0 }
        } catch (_: Throwable) {
            0
        } finally {
            runCatching { db.close() }
        }
    }

    /** The original bytes of a backed-up photo, through MediaStore. */
    fun original(app: Context, mediaId: Long): ByteArray? = try {
        val uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, mediaId)
        app.contentResolver.openInputStream(uri)?.use { it.readBytes() }
    } catch (_: Throwable) {
        null
    }

    /** Backed-up photos whose stored preview is missing or made with other settings. */
    suspend fun missing(c: LiveContext, settings: PreviewSettings): List<String> {
        val index = c.http.json("GET", "/api/v1/files/index")
        val files = index.optJSONArray("files") ?: JSONArray()
        val made = HashSet<String>()
        for (i in 0 until files.length()) {
            val file = files.optJSONObject(i) ?: continue
            if (file.optBoolean("has_preview", false) &&
                file.optString("preview_format") == "jpeg" &&
                file.optInt("preview_px", 0) == settings.pixels
            ) {
                val id = file.optString("id")
                if (id.isNotEmpty()) made += id
            }
        }
        return uploaded(c.app).keys.filter { it !in made }
    }

    // The saved run.

    internal fun saveRun(
        app: Context,
        remaining: List<String>,
        total: Int,
        done: Int,
        failed: Int,
        mode: String,
        format: String,
        px: Int,
        user: String,
    ) {
        prefs(app).edit()
            .putString(KEY_REMAINING, JSONArray(remaining).toString())
            .putString(KEY_MODE, mode)
            .putString(KEY_FORMAT, format)
            .putInt(KEY_PX, px)
            .putString(KEY_ACCOUNT, user)
            .putInt(KEY_TOTAL, total)
            .putInt(KEY_DONE, done)
            .putInt(KEY_FAILED, failed)
            .apply()
    }

    internal fun parseList(raw: String?): List<String> {
        if (raw.isNullOrEmpty()) return emptyList()
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { arr.optString(it).takeIf { s -> s.isNotEmpty() } }
        } catch (_: Throwable) {
            emptyList()
        }
    }

    internal fun putPreview(
        c: LiveContext,
        userId: String,
        token: String,
        fileId: String,
        sealed: ByteArray,
        format: String,
        px: Int,
    ) {
        val url = c.apiBase.trimEnd('/') + "/api/v1/files/$fileId/thumbnail/preview?format=$format&px=$px"
        val request = Request.Builder()
            .url(url)
            .put(sealed.toRequestBody("application/octet-stream".toMediaType()))
            .header("Authorization", "Bearer $token")
            .header("X-Beebeeb-Expected-User", userId)
            .build()
        httpClient.newCall(request).execute().use { answer ->
            if (answer.isSuccessful) return
            val body = answer.body.string()
            if (answer.code == 413 && body.contains("quota_exceeded")) throw PreviewRefusal.Quota
            throw PreviewRefusal.Refused(answer.code)
        }
    }
}

/** Which photo of this phone a server file came from; read from the manifest P23 keeps. */
internal sealed class PreviewRefusal(message: String) : Exception(message) {
    data object Quota : PreviewRefusal("quota")
    data class Refused(val status: Int) : PreviewRefusal("refused $status")
}

/**
 * Remakes the account's photo previews: reads each original from this phone, encodes it as JPEG at the chosen size,
 * seals it with the file key and puts it on the server. Every finished photo is dropped from the saved list, so a
 * job that Android stops picks up where it left off.
 */
class PreviewWorker(appContext: Context, params: WorkerParameters) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        val app = applicationContext
        val c = try {
            DriveLive.context
        } catch (_: Throwable) {
            return Result.retry()
        }
        val userId = c.userId ?: return Result.success()
        val px = inputData.getInt("px", 2560)
        val format = inputData.getString("format") ?: "jpeg"
        val settings = PreviewSettings(enabled = true, format = PreviewSettings.Format.Jpeg, pixels = px)
        val p = app.getSharedPreferences("drive_photo_previews", Context.MODE_PRIVATE)

        var remaining = PreviewJob.parseList(p.getString("run_remaining", null))
        var total = p.getInt("run_total", 0)
        var done = p.getInt("run_done", 0)
        var failed = p.getInt("run_failed", 0)
        val mode = p.getString("run_mode", "missing") ?: "missing"

        if (remaining.isEmpty()) {
            val ids = try {
                if (mode == "all") PreviewJob.uploaded(app).keys.toList() else PreviewJob.missing(c, settings)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                return Result.retry()
            }
            remaining = ids
            total = ids.size
            done = 0
            failed = 0
            if (remaining.isEmpty()) {
                PreviewJob.setState(RebuildState(RebuildState.Phase.Done, 0, 0, 0))
                PreviewJob.forget(app)
                return Result.success()
            }
            PreviewJob.saveRun(app, remaining, total, done, failed, mode, format, px, userId)
        }

        PreviewJob.setState(RebuildState(RebuildState.Phase.Running, done, total, failed))
        val assets = PreviewJob.uploaded(app)
        val left = ArrayList(remaining)
        var quota = false

        while (left.isNotEmpty()) {
            if (isStopped) return Result.retry()
            val id = left.first()
            val error = try {
                makeOne(c, userId, id, assets[id], format, px)
                null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                e
            }
            if (error is PreviewRefusal.Quota) {
                quota = true
                left.clear()
                break
            }
            if (error != null) failed++
            left.removeAt(0)
            done++
            PreviewJob.saveRun(app, left, total, done, failed, mode, format, px, userId)
            PreviewJob.setState(RebuildState(RebuildState.Phase.Running, done, total, failed))
        }

        val phase = if (quota || failed > 0) RebuildState.Phase.Partial else RebuildState.Phase.Done
        PreviewJob.setState(RebuildState(phase, done, total, failed))
        PreviewJob.forget(app)
        return Result.success()
    }

    private suspend fun makeOne(c: LiveContext, userId: String, fileId: String, assetId: Long?, format: String, px: Int) {
        if (assetId == null) {
            throw DriveError(DriveError.Kind.NotFound, "The original of this photo is not on this phone.", "not_found")
        }
        val bytes = withContext(Dispatchers.IO) { PreviewJob.original(applicationContext, assetId) }
            ?: throw DriveError(DriveError.Kind.NotFound, "The original of this photo is not on this phone.", "not_found")
        val encoded = withContext(Dispatchers.Default) {
            encodeFitting(bytes, px, PreviewJob.MAX_ENCODED_BYTES)
        } ?: throw DriveError(DriveError.Kind.Unreadable, "This photo could not be read on this phone.", "unreadable")

        val session = c.account.session()
            ?: throw DriveError(DriveError.Kind.SignedOut, "You've been signed out. Sign in again.", "session_expired")
        val key = session.masterKey
        try {
            if (session.userId != userId) {
                throw DriveError(DriveError.Kind.SignedOut, "You've been signed out. Sign in again.", "session_expired")
            }
            val fileKey = c.rawCore { key.deriveFileKey(fileId.toByteArray()) }
            try {
                val sealed = c.rawCore { fileKey.encryptChunk(encoded) }
                withContext(Dispatchers.IO) {
                    PreviewJob.putPreview(c, userId, session.token, fileId, sealed.nonce + sealed.ciphertext, format, px)
                }
            } finally {
                runCatching { fileKey.close() }
            }
        } finally {
            runCatching { key.close() }
        }
    }
}
