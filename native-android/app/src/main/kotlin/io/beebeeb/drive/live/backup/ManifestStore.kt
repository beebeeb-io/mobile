package io.beebeeb.drive.live.backup

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import java.io.File
import org.json.JSONArray
import uniffi.beebeeb_uniffi.BackupCopyStateData
import uniffi.beebeeb_uniffi.BackupManifestRecordData
import uniffi.beebeeb_uniffi.BackupManifestStoreCallback
import uniffi.beebeeb_uniffi.BackupPassStateData

/**
 * Core's backup manifest in the app's SQLite file `noBackupFilesDir/backup/beebeeb-backup.db`, the same file the
 * photo previews read (`backup_assets`). Core calls every method while it holds its own locks: nothing here calls
 * back into the backup service. A `null` / `false` answer means the store failed.
 */
internal class ManifestStore(app: Context, private val accountId: String) : BackupManifestStoreCallback {

    private val dir = File(app.noBackupFilesDir, "backup").apply { mkdirs() }
    val file: File = File(dir, DATABASE)

    private val lock = Any()
    private var db: SQLiteDatabase? = null
    private var closed = false

    /** Photos that no longer need their exported copy. Called under core's lock: never call back into core. */
    @Volatile
    var onSettled: (Set<String>) -> Unit = {}
    private var needed: Set<String> = emptySet()

    /** What the table holds, so a write touches only the rows that changed. Null: unknown, write all. */
    private var saved: HashMap<String, BackupManifestRecordData>? = null
    private val uploadedAt = HashMap<String, Long>()

    private fun needs(r: BackupManifestRecordData) =
        r.state == BackupCopyStateData.QUEUED || r.state == BackupCopyStateData.UPLOAD_FAILED

    override fun load(): List<BackupManifestRecordData>? = try {
        synchronized(lock) {
            val d = open()
            // Rows of another account are not this one's backup.
            if (d.delete("backup_assets", "uploaded_account_id IS NOT ?", arrayOf(accountId)) > 0) d.delete("backup_pass_state", null, null)
            val out = ArrayList<BackupManifestRecordData>()
            d.rawQuery(
                "SELECT local_asset_id, remote_file_id, status, copy_state, local_present, retry_count, modified_ms, size_bytes, uploaded_at FROM backup_assets",
                null,
            ).use { c ->
                while (c.moveToNext()) {
                    val localId = c.getString(0)
                    val fileId = if (c.isNull(1)) "" else c.getString(1)
                    val state = stateOf(if (c.isNull(3)) c.getString(2) else c.getString(3))
                    val present = c.getInt(4) != 0
                    val retry = c.getLong(5).coerceAtLeast(0L).toUInt()
                    val modified = if (c.isNull(6)) null else c.getLong(6)
                    val size = if (c.isNull(7)) null else c.getLong(7).coerceAtLeast(0L).toULong()
                    if (!c.isNull(8)) uploadedAt[localId] = c.getLong(8)
                    out += BackupManifestRecordData(localId, fileId, state, present, retry, modified, size)
                }
            }
            needed = out.filter { needs(it) }.mapTo(HashSet()) { it.localIdentifier }
            saved = out.associateByTo(HashMap()) { it.localIdentifier }
            out
        }
    } catch (_: SQLiteException) {
        null
    } catch (_: RuntimeException) {
        null
    }

    override fun replace(records: List<BackupManifestRecordData>): Boolean = try {
        synchronized(lock) {
            val d = open()
            val before = saved
            val next = records.associateByTo(HashMap()) { it.localIdentifier }
            val changed = if (before == null) records else records.filter { before[it.localIdentifier] != it }
            val gone = before?.keys?.filter { it !in next }.orEmpty()
            if (before != null && changed.isEmpty() && gone.isEmpty()) return@synchronized true
            val stamp = System.currentTimeMillis()
            val now = stamp.toString()
            d.beginTransaction()
            try {
                if (before == null) d.delete("backup_assets", null, null)
                else for (id in gone) { d.delete("backup_assets", "local_asset_id = ?", arrayOf(id)); uploadedAt.remove(id) }
                for (r in changed) {
                    if (before?.get(r.localIdentifier)?.state == BackupCopyStateData.QUEUED && r.state == BackupCopyStateData.ACTIVE) {
                        uploadedAt[r.localIdentifier] = stamp
                    }
                    val v = ContentValues()
                    v.put("local_asset_id", r.localIdentifier)
                    v.put("remote_file_id", r.fileId)
                    v.put("status", statusOf(r.state, r.localPresent))
                    v.put("copy_state", r.state.name)
                    v.put("asset_type", "photo")
                    v.put("local_present", if (r.localPresent) 1 else 0)
                    v.put("retry_count", r.retryCount.toLong())
                    if (r.modifiedMs != null) v.put("modified_ms", r.modifiedMs) else v.putNull("modified_ms")
                    val size = r.sizeBytes
                    if (size != null) v.put("size_bytes", size.toLong()) else v.putNull("size_bytes")
                    v.put("created_at", r.modifiedMs?.toString() ?: now)
                    v.put("uploaded_account_id", accountId)
                    uploadedAt[r.localIdentifier]?.let { v.put("uploaded_at", it) }
                    d.insertWithOnConflict("backup_assets", null, v, SQLiteDatabase.CONFLICT_REPLACE)
                }
                d.setTransactionSuccessful()
            } finally {
                d.endTransaction()
            }
            val left = records.filter { needs(it) }.mapTo(HashSet()) { it.localIdentifier }
            val settled = needed - left
            needed = left
            if (settled.isNotEmpty()) runCatching { onSettled(settled) }
            saved = next
            true
        }
    } catch (_: SQLiteException) {
        false
    } catch (_: RuntimeException) {
        false
    }

    override fun loadPassState(): BackupPassStateData? = try {
        synchronized(lock) {
            val d = open()
            d.rawQuery("SELECT last_pass_at_ms, stopped_reason, acknowledged FROM backup_pass_state WHERE id = 1", null).use { c ->
                if (!c.moveToFirst()) {
                    BackupPassStateData(lastPassAtMs = null, stoppedReason = null, acknowledged = emptyList())
                } else {
                    val last = if (c.isNull(0)) null else c.getLong(0)
                    val stopped = if (c.isNull(1)) null else c.getString(1)
                    BackupPassStateData(last, stopped, acknowledged(if (c.isNull(2)) null else c.getString(2)))
                }
            }
        }
    } catch (_: SQLiteException) {
        null
    } catch (_: RuntimeException) {
        null
    }

    override fun savePassState(state: BackupPassStateData): Boolean = try {
        synchronized(lock) {
            val d = open()
            val v = ContentValues()
            v.put("id", 1)
            if (state.lastPassAtMs != null) v.put("last_pass_at_ms", state.lastPassAtMs) else v.putNull("last_pass_at_ms")
            if (state.stoppedReason != null) v.put("stopped_reason", state.stoppedReason) else v.putNull("stopped_reason")
            v.put("acknowledged", JSONArray(state.acknowledged).toString())
            d.insertWithOnConflict("backup_pass_state", null, v, SQLiteDatabase.CONFLICT_REPLACE)
            true
        }
    } catch (_: SQLiteException) {
        false
    } catch (_: RuntimeException) {
        false
    }

    override fun clear(): Boolean = try {
        synchronized(lock) {
            val d = open()
            d.delete("backup_assets", null, null)
            d.delete("backup_pass_state", null, null)
            saved = null
            uploadedAt.clear()
            true
        }
    } catch (_: SQLiteException) {
        false
    } catch (_: RuntimeException) {
        false
    }

    fun close() {
        synchronized(lock) {
            closed = true
            saved = null
            uploadedAt.clear()
            runCatching { db?.close() }
            db = null
        }
    }

    private fun open(): SQLiteDatabase {
        if (closed) throw SQLiteException("store closed")
        db?.let { if (it.isOpen) return it }
        val d = SQLiteDatabase.openOrCreateDatabase(file, null)
        try {
            // This one answers with a row, and execSQL refuses a statement that does.
            d.rawQuery("PRAGMA busy_timeout = 5000", null).use { it.moveToFirst() }
            d.execSQL(CREATE_ASSETS)
            runCatching { d.execSQL("ALTER TABLE backup_assets ADD COLUMN uploaded_at INTEGER") }
            d.execSQL(CREATE_PASS)
        } catch (e: RuntimeException) {
            d.close()
            throw e
        }
        db = d
        return d
    }

    private fun acknowledged(raw: String?): List<String> {
        if (raw.isNullOrBlank()) return emptyList()
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { arr.optString(it).takeIf { s -> s.isNotBlank() } }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun statusOf(state: BackupCopyStateData, present: Boolean): String = when (state) {
        BackupCopyStateData.ACTIVE -> if (present) "uploaded" else "local_missing"
        BackupCopyStateData.QUEUED -> "queued"
        BackupCopyStateData.TRASHED -> "orphaned"
        BackupCopyStateData.DELETED -> "removed"
        BackupCopyStateData.UPLOAD_FAILED -> "failed"
        BackupCopyStateData.REMOVED_ELSEWHERE -> "removed_elsewhere"
    }

    private fun stateOf(raw: String?): BackupCopyStateData = when (raw?.uppercase()) {
        "ACTIVE", "uploaded", "local_missing" -> BackupCopyStateData.ACTIVE
        "QUEUED", "queued" -> BackupCopyStateData.QUEUED
        "TRASHED", "orphaned" -> BackupCopyStateData.TRASHED
        "DELETED", "removed" -> BackupCopyStateData.DELETED
        "UPLOAD_FAILED", "failed" -> BackupCopyStateData.UPLOAD_FAILED
        "REMOVED_ELSEWHERE", "removed_elsewhere" -> BackupCopyStateData.REMOVED_ELSEWHERE
        else -> BackupCopyStateData.ACTIVE
    }

    private companion object {
        const val DATABASE = "beebeeb-backup.db"
        const val CREATE_ASSETS = """CREATE TABLE IF NOT EXISTS backup_assets (
            local_asset_id TEXT PRIMARY KEY NOT NULL,
            remote_file_id TEXT,
            status TEXT NOT NULL,
            copy_state TEXT,
            asset_type TEXT NOT NULL DEFAULT 'photo',
            local_present INTEGER NOT NULL DEFAULT 1,
            retry_count INTEGER NOT NULL DEFAULT 0,
            modified_ms INTEGER,
            size_bytes INTEGER,
            created_at TEXT,
            uploaded_account_id TEXT,
            uploaded_at INTEGER)"""
        const val CREATE_PASS = """CREATE TABLE IF NOT EXISTS backup_pass_state (
            id INTEGER PRIMARY KEY NOT NULL,
            last_pass_at_ms INTEGER,
            stopped_reason TEXT,
            acknowledged TEXT)"""
    }
}
