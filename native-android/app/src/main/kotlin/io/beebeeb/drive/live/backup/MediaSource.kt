package io.beebeeb.drive.live.backup

import android.content.Context
import android.content.ContentUris
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.provider.OpenableColumns
import java.io.File
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import uniffi.beebeeb_uniffi.AssetData
import uniffi.beebeeb_uniffi.AssetKindData
import uniffi.beebeeb_uniffi.AssetSnapshotData
import uniffi.beebeeb_uniffi.AssetSourceCallback

/**
 * The phone's photos and videos as core's backup source. `snapshot` reads metadata from MediaStore one page at a
 * time in `_ID` order (images first, then videos when videos are on); it returns `null` when reading is not
 * allowed, so a picture the app cannot see is never counted as deleted. `export` copies the original bytes,
 * with place and date, through `setRequireOriginal` and ACCESS_MEDIA_LOCATION.
 */
internal class MediaSource(
    private val app: Context,
    @Volatile var videos: Boolean,
    @Volatile var albums: List<String>? = null,
) : AssetSourceCallback {

    /** Set when access vanished mid-pass, so the caller can tell "no access" from a temporary failure. */
    @Volatile
    var accessLost: Boolean = false

    private val mimes = ConcurrentHashMap<String, String>()
    private val names = ConcurrentHashMap<String, String>()

    private val projection = arrayOf(
        MediaStore.MediaColumns._ID,
        MediaStore.MediaColumns.DISPLAY_NAME,
        MediaStore.MediaColumns.MIME_TYPE,
        MediaStore.MediaColumns.DATE_MODIFIED,
        MediaStore.MediaColumns.SIZE,
    )

    override fun snapshot(kind: AssetKindData, cursor: String?, limit: ULong): AssetSnapshotData? {
        if (kind != AssetKindData.PHOTO) {
            return AssetSnapshotData(complete = true, assets = emptyList(), nextCursor = null)
        }
        val budget = limit.toInt().coerceIn(1, MAX_PAGE)
        return try {
            if (hasMediaAccess()) snapshotMediaStore(cursor, budget) else snapshotPicked(cursor, budget)
        } catch (_: SecurityException) {
            accessLost = true
            null
        } catch (_: Exception) {
            null
        }
    }

    override fun export(kind: AssetKindData, localIdentifier: String): String? {
        if (kind != AssetKindData.PHOTO) return null
        return try {
            val (uri, name) = locate(localIdentifier) ?: return null
            val dir = File(File(app.noBackupFilesDir, "backup"), "export").apply { mkdirs() }
            val safe = name.replace(SAFE_NAME, "_").take(80).ifBlank { "asset" }
            val out = File(dir, "${localIdentifier.hashCode().toUInt().toString(16)}-$safe")
            val input = openOriginal(uri) ?: return null
            input.use { source -> out.outputStream().use { target -> source.copyTo(target, 64 * 1024) } }
            if (out.length() == 0L) {
                out.delete()
                return null
            }
            out.absolutePath
        } catch (_: SecurityException) {
            accessLost = true
            null
        } catch (_: Exception) {
            null
        }
    }

    // MARK: MediaStore

    private class Row(val id: Long, val asset: AssetData)

    private fun snapshotMediaStore(cursor: String?, budget: Int): AssetSnapshotData {
        var phase = 0
        var afterId = 0L
        if (cursor != null && cursor.startsWith("v:")) {
            phase = 1
            afterId = cursor.removePrefix("v:").toLongOrNull() ?: 0L
        } else if (cursor != null && cursor.startsWith("i:")) {
            afterId = cursor.removePrefix("i:").toLongOrNull() ?: 0L
        }
        val out = ArrayList<AssetData>(budget)
        var current = phase
        var start = afterId
        while (current <= 1 && out.size < budget) {
            val isVideo = current == 1
            if (isVideo && !readVideos()) break
            val collection = if (isVideo) MediaStore.Video.Media.EXTERNAL_CONTENT_URI else MediaStore.Images.Media.EXTERNAL_CONTENT_URI
            val want = (budget - out.size) + 1
            val rows = queryPage(collection, start, want)
            val take = minOf(rows.size, budget - out.size)
            for (i in 0 until take) out += rows[i].asset
            if (rows.size >= want) {
                val lastId = rows[take - 1].id
                val cursorOut = (if (isVideo) "v:" else "i:") + lastId
                return AssetSnapshotData(complete = false, assets = out, nextCursor = cursorOut)
            }
            if (isVideo || !readVideos()) break
            current = 1
            start = 0L
            if (out.size >= budget) {
                return AssetSnapshotData(complete = false, assets = out, nextCursor = "v:0")
            }
        }
        return AssetSnapshotData(complete = true, assets = out, nextCursor = null)
    }

    private fun queryPage(collection: Uri, afterId: Long, want: Int): List<Row> {
        val out = ArrayList<Row>(want)
        val selection = "${MediaStore.MediaColumns._ID} > ?"
        val order = "${MediaStore.MediaColumns._ID} ASC"
        app.contentResolver.query(collection, projection, selection, arrayOf(afterId.toString()), order)?.use { c ->
            val idCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
            val nameCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
            val mimeCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns.MIME_TYPE)
            val dateCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_MODIFIED)
            val sizeCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
            while (c.moveToNext() && out.size < want) {
                val id = c.getLong(idCol)
                val name = c.getString(nameCol)?.takeIf { it.isNotBlank() } ?: "asset-$id"
                val mime = c.getString(mimeCol)
                val modifiedMs = if (c.isNull(dateCol)) null else c.getLong(dateCol) * 1000L
                val size = if (c.isNull(sizeCol)) null else c.getLong(sizeCol).coerceAtLeast(0L).toULong()
                val key = id.toString()
                if (mime != null) mimes[key] = mime
                names[key] = name
                out += Row(id, AssetData(key, name, mime, modifiedMs, size))
            }
        }
        return out
    }

    // MARK: Picked files (photo picker selection without full library access)

    private fun snapshotPicked(cursor: String?, budget: Int): AssetSnapshotData? {
        val picked = albums?.filter { it.isNotBlank() }?.sorted().orEmpty()
        if (picked.isEmpty()) {
            accessLost = true
            return null
        }
        val out = ArrayList<AssetData>(budget)
        var last: String? = cursor
        for (u in picked) {
            if (out.size >= budget) break
            if (cursor != null && u <= cursor) continue
            val row = readPicked(Uri.parse(u)) ?: continue
            out += row
            last = u
        }
        val more = last != null && picked.any { it > last }
        return if (more) {
            AssetSnapshotData(complete = false, assets = out, nextCursor = last)
        } else {
            AssetSnapshotData(complete = true, assets = out, nextCursor = null)
        }
    }

    private fun readPicked(uri: Uri): AssetData? {
        val cr = app.contentResolver
        var name: String? = null
        var size: Long? = null
        var modified: Long? = null
        cr.query(uri, null, null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val n = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (n >= 0 && !c.isNull(n)) name = c.getString(n)
                val s = c.getColumnIndex(OpenableColumns.SIZE)
                if (s >= 0 && !c.isNull(s)) size = c.getLong(s)
                val d = c.getColumnIndex(MediaStore.MediaColumns.DATE_MODIFIED)
                if (d >= 0 && !c.isNull(d)) modified = c.getLong(d) * 1000L
            }
        }
        val mime = cr.getType(uri)
        val display = name?.takeIf { it.isNotBlank() } ?: uri.lastPathSegment?.takeIf { it.isNotBlank() } ?: "asset"
        val key = uri.toString()
        if (mime != null) mimes[key] = mime
        names[key] = display
        return AssetData(key, display, mime, modified, size?.coerceAtLeast(0L)?.toULong())
    }

    // MARK: Export

    private fun locate(id: String): Pair<Uri, String>? {
        if (id.startsWith("content://")) {
            val uri = Uri.parse(id)
            val name = names[id] ?: readPicked(uri)?.name ?: "asset"
            return uri to name
        }
        val mediaId = id.toLongOrNull() ?: return null
        val video = mimes[id]?.startsWith("video/") == true
        val collection = if (video) MediaStore.Video.Media.EXTERNAL_CONTENT_URI else MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        val uri = ContentUris.withAppendedId(collection, mediaId)
        val name = names[id] ?: findName(collection, mediaId) ?: "asset-$mediaId"
        return uri to name
    }

    private fun findName(collection: Uri, mediaId: Long): String? {
        var found: String? = null
        val selection = "${MediaStore.MediaColumns._ID} = ?"
        app.contentResolver.query(collection, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), selection, arrayOf(mediaId.toString()), null)?.use { c ->
            if (c.moveToFirst() && !c.isNull(0)) found = c.getString(0)
        }
        return found
    }

    private fun openOriginal(uri: Uri): InputStream? {
        val cr = app.contentResolver
        val original = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching { MediaStore.setRequireOriginal(uri) }.getOrDefault(uri)
        } else {
            uri
        }
        return runCatching { cr.openInputStream(original) }.getOrNull()
            ?: runCatching { cr.openInputStream(uri) }.getOrNull()
    }

    // MARK: Access

    private fun granted(permission: String): Boolean =
        app.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    private fun hasMediaAccess(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val full = granted(android.Manifest.permission.READ_MEDIA_IMAGES)
            val selected = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
                granted(android.Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
            return full || selected
        }
        return granted(android.Manifest.permission.READ_EXTERNAL_STORAGE)
    }

    private fun readVideos(): Boolean {
        if (!videos) return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return granted(android.Manifest.permission.READ_MEDIA_VIDEO)
        }
        return hasMediaAccess()
    }

    private companion object {
        const val MAX_PAGE = 1000
        val SAFE_NAME = Regex("[^A-Za-z0-9._-]")
    }
}
