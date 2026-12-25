package io.beebeeb.drive.live.backup

import android.content.Context
import android.content.SharedPreferences
import io.beebeeb.drive.core.MailBackup as MailBackupModel
import io.beebeeb.drive.live.LiveContext
import io.beebeeb.drive.live.files.FileCore
import java.time.Instant
import org.json.JSONObject
import uniffi.beebeeb_uniffi.BackupRootCandidate
import uniffi.beebeeb_uniffi.BackupRootPlan
import uniffi.beebeeb_uniffi.FileData
import uniffi.beebeeb_uniffi.FileServiceHandle
import uniffi.beebeeb_uniffi.backupResolveRoot

/**
 * The Mail Backup folder in the account and whether it is on. The folder is found among the top-level folders and
 * under the Backups root and its device folders by its `managedBy` marking; turning it off keeps the folder and
 * remembers when that happened on this phone, so a newer file in the folder means the person turned it back on elsewhere.
 */
internal object MailBackupFolders {
    private const val MANAGED_BY = "mail_backup"
    private const val PREFS = "drive_backup"
    private const val MAX_DEPTH = 6
    private const val MAX_PAGES = 2000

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
        fun mail(list: List<FileData>) = list.firstOrNull { it.isFolder && it.managedBy == MANAGED_BY }
        val top = listChildren(c, files, null)
        mail(top)?.let { return it }
        val candidates = top.filter { it.isFolder && !it.isTrashed }.map { f ->
            BackupRootCandidate(
                id = f.id, name = f.name, isTrashed = f.isTrashed,
                createdAtMs = f.createdAtMs ?: 0L, systemRole = f.systemRole,
            )
        }
        val root = when (val plan = c.core { backupResolveRoot(candidates) }) {
            is BackupRootPlan.Use -> plan.id
            is BackupRootPlan.Claim -> plan.id
            else -> return null
        }
        val devices = listChildren(c, files, root)
        mail(devices)?.let { return it }
        for (device in devices) {
            if (!device.isFolder || device.isTrashed) continue
            mail(listChildren(c, files, device.id))?.let { return it }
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
            val page = c.core { files.listPage(parentId, false, cursor, FileCore.SERVER_PAGE) }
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
