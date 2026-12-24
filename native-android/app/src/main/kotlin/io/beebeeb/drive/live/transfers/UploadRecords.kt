package io.beebeeb.drive.live.transfers

import io.beebeeb.drive.core.FileID
import java.io.File
import org.json.JSONArray
import org.json.JSONObject

/** A file waiting in core's queue, with what its row needs after a restart. */
internal data class Waiting(
    val path: String,
    val name: String,
    val parent: FileID?,
    val fileID: FileID?,
    val uploadID: Long?,
    val mimeType: String?,
    val size: Long,
)

/** A name that is already in the folder and waits for the person's choice. */
internal data class Held(
    val path: String,
    val name: String,
    val folder: FileID?,
    val existing: FileID,
    val version: Int?,
)

/** The uploads that are still on their way and the choices that still wait, kept in the account's own folder. */
internal class UploadRecords(private val dir: File) {
    private val lock = Any()
    private val waitingFile = File(dir, "uploads.json")
    private val heldFile = File(dir, "held.json")
    private var cachedWaiting: List<Waiting>? = null
    private var cachedHeld: List<Held>? = null

    fun waiting(): List<Waiting> = synchronized(lock) {
        cachedWaiting ?: decodeWaiting().also { cachedWaiting = it }
    }

    fun find(path: String): Waiting? = waiting().firstOrNull { it.path == path }

    fun put(entry: Waiting) {
        synchronized(lock) {
            val all = waiting().filterNot { it.path == entry.path } + entry
            cachedWaiting = all
            save(waitingFile, encodeWaiting(all))
        }
    }

    fun remove(path: String) {
        synchronized(lock) {
            val before = waiting()
            val all = before.filterNot { it.path == path }
            if (all.size != before.size) {
                cachedWaiting = all
                save(waitingFile, encodeWaiting(all))
            }
        }
    }

    fun held(): List<Held> = synchronized(lock) {
        cachedHeld ?: decodeHeld().also { cachedHeld = it }
    }

    fun setHeld(entry: Held) {
        synchronized(lock) {
            val all = held().filterNot { it.path == entry.path } + entry
            cachedHeld = all
            save(heldFile, encodeHeld(all))
        }
    }

    fun removeHeld(path: String) {
        synchronized(lock) {
            val before = held()
            val all = before.filterNot { it.path == path }
            if (all.size != before.size) {
                cachedHeld = all
                save(heldFile, encodeHeld(all))
            }
        }
    }

    private fun encodeWaiting(all: List<Waiting>): String {
        val array = JSONArray()
        for (w in all) {
            array.put(
                JSONObject().apply {
                    put("path", w.path)
                    put("name", w.name)
                    putOpt("parent", w.parent)
                    putOpt("fileID", w.fileID)
                    putOpt("uploadID", w.uploadID)
                    putOpt("mimeType", w.mimeType)
                    put("size", w.size)
                }
            )
        }
        return array.toString()
    }

    private fun decodeWaiting(): List<Waiting> {
        val text = read(waitingFile) ?: return emptyList()
        return try {
            val array = JSONArray(text)
            (0 until array.length()).mapNotNull { index ->
                val o = array.optJSONObject(index) ?: return@mapNotNull null
                val path = o.str("path") ?: return@mapNotNull null
                Waiting(
                    path = path,
                    name = o.str("name") ?: path.substringAfterLast('/'),
                    parent = o.str("parent"),
                    fileID = o.str("fileID"),
                    uploadID = if (o.isNull("uploadID")) null else o.optLong("uploadID"),
                    mimeType = o.str("mimeType"),
                    size = o.optLong("size", 0L),
                )
            }
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun encodeHeld(all: List<Held>): String {
        val array = JSONArray()
        for (h in all) {
            array.put(
                JSONObject().apply {
                    put("path", h.path)
                    put("name", h.name)
                    putOpt("folder", h.folder)
                    put("existing", h.existing)
                    putOpt("version", h.version)
                }
            )
        }
        return array.toString()
    }

    private fun decodeHeld(): List<Held> {
        val text = read(heldFile) ?: return emptyList()
        return try {
            val array = JSONArray(text)
            (0 until array.length()).mapNotNull { index ->
                val o = array.optJSONObject(index) ?: return@mapNotNull null
                val path = o.str("path") ?: return@mapNotNull null
                val existing = o.str("existing") ?: return@mapNotNull null
                Held(
                    path = path,
                    name = o.str("name") ?: path.substringAfterLast('/'),
                    folder = o.str("folder"),
                    existing = existing,
                    version = if (o.isNull("version")) null else o.optInt("version"),
                )
            }
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun JSONObject.str(key: String): String? = if (isNull(key)) null else optString(key).takeIf { it.isNotEmpty() }

    private fun save(file: File, text: String) {
        runCatching {
            dir.mkdirs()
            val tmp = File(dir, file.name + ".tmp")
            tmp.writeText(text)
            if (file.exists()) file.delete()
            if (!tmp.renameTo(file)) {
                file.writeText(text)
                tmp.delete()
            }
        }
    }

    private fun read(file: File): String? = try {
        if (file.isFile) file.readText() else null
    } catch (_: Throwable) {
        null
    }
}
