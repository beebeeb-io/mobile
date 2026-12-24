package io.beebeeb.drive.live.backup

import android.content.Context
import android.content.SharedPreferences
import io.beebeeb.drive.core.MailBackup as MailBackupModel
import io.beebeeb.drive.live.LiveContext
import java.time.Instant
import org.json.JSONObject
import uniffi.beebeeb_uniffi.FileData
import uniffi.beebeeb_uniffi.FileServiceHandle

/**
 * The Mail Backup folder in the account and whether it is on. The folder is found under the top-level folders
 * (up to three levels deep) by its `managedBy` marking; turning it off keeps the folder and remembers when that
 * happened on this phone, so a newer file in the folder means the person turned it back on elsewhere.
 */
internal object MailBackupFolders {
    private const val MANAGED_BY = "mail_backup"
    private const val PREFS = "drive_backup"
    private const val MAX_DEPTH = 6
    private const val MAX_PAGES = 200
    private const val MAX_WALK_DEPTH = 3

    suspend fun of(c: LiveContext): MailBackupModel? {
        val files = c.core { c.client.files() }
        val folder = findFolder(c, files) ?: return null
        val all = filesUnder(c, files, folder.id, 0)
        val bytes = all.sumOf { it.sizeBytes.toLong() }
        val last = all.mapNotNull { it.createdAtMs }.maxOrNull()?.let { Instant.ofEpochMilli(it) }
        val offAt = prefs(c).getLong(offKey(c), 0L).takeIf { it > 0L }?.let { Instant.ofEpochMilli(it) }
        val on = if (offAt == null) true else (last ?: Instant.EPOCH).isAfter(offAt)
        return MailBackupModel(on = on, folder = folder.id, bytes = bytes, lastBackup = last)
    }

    suspend fun turnOff(c: LiveContext, moveToTrash: Boolean) {
        if (c.userId == null) throw io.beebeeb.drive.core.DriveError(
            io.beebeeb.drive.core.DriveError.Kind.SignedOut,
            "Sign in to change Mail Backup.",
        )
        c.http.json("POST", "/api/v1/services/mail_backup/disable", JSONObject().put("move_to_trash", moveToTrash))
        prefs(c).edit().putLong(offKey(c), System.currentTimeMillis()).apply()
    }

    private suspend fun findFolder(c: LiveContext, files: FileServiceHandle): FileData? {
        var level = listChildren(c, files, null)
        var depth = 1
        while (depth <= MAX_WALK_DEPTH) {
            level.firstOrNull { it.isFolder && it.managedBy == MANAGED_BY }?.let { return it }
            val folders = level.filter { it.isFolder }.map { it.id }
            if (folders.isEmpty()) return null
            level = folders.flatMap { listChildren(c, files, it) }
            depth++
        }
        return null
    }

    private suspend fun filesUnder(c: LiveContext, files: FileServiceHandle, parentId: String, depth: Int): List<FileData> {
        if (depth > MAX_DEPTH) return emptyList()
        val out = ArrayList<FileData>()
        for (child in listChildren(c, files, parentId)) {
            if (child.isFolder) {
                out += filesUnder(c, files, child.id, depth + 1)
            } else if (child.name != ".device.json") {
                out += child
            }
        }
        return out
    }

    private suspend fun listChildren(c: LiveContext, files: FileServiceHandle, parentId: String?): List<FileData> {
        val out = ArrayList<FileData>()
        var cursor: String? = null
        var guard = 0
        while (guard++ < MAX_PAGES) {
            val page = c.core { files.listPage(parentId, false, cursor, 500u) }
            val records: List<FileData>
            val next: String?
            try {
                records = page.records()
                next = page.nextCursor()
            } finally {
                page.close()
            }
            out += records
            cursor = next
            if (cursor == null) break
        }
        return out
    }

    private fun offKey(c: LiveContext): String = "mail_backup_off_${c.userId.orEmpty()}"

    private fun prefs(c: LiveContext): SharedPreferences =
        c.app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
