package io.beebeeb.drive.live.backup

import io.beebeeb.drive.core.BackupDevice
import io.beebeeb.drive.live.LiveContext
import io.beebeeb.drive.live.files.FileCore
import java.time.Instant
import java.util.Locale
import org.json.JSONArray
import uniffi.beebeeb_uniffi.BackupRootCandidate
import uniffi.beebeeb_uniffi.BackupRootPlan
import uniffi.beebeeb_uniffi.FileData
import uniffi.beebeeb_uniffi.FileServiceHandle
import uniffi.beebeeb_uniffi.FileSortKind
import uniffi.beebeeb_uniffi.backupResolveRoot

/**
 * The devices with a folder under Backups, as the iPhone's `devices()` lists them: each device's folder, its
 * Camera Roll count, bytes and last backup. Folders of Mail Backup and trash are left out; when the list of
 * signed-in devices comes back from the server, a device in that list counts as signed in.
 */
internal object Devices {
    private const val MAIL_BACKUP = "mail_backup"
    private const val CAMERA_ROLL = "Camera Roll"
    private const val MAX_PAGES = 2000
    private const val MAX_DEPTH = 8

    suspend fun of(c: LiveContext, ownFolder: String?): List<BackupDevice> {
        val files = c.core { c.client.files() }
        val rootId = backupsRoot(c, files) ?: return emptyList()
        val folderNodes = listChildren(c, files, rootId)
            .filter { it.isFolder && it.managedBy != MAIL_BACKUP }
        val server = serverDevices(c)
        // Until then the phone's own list has too little, and a full backup would read as an empty one.
        FileCore.of(c).walked()
        val localName = BackupFolder.deviceName(c.app)
        val out = ArrayList<BackupDevice>()
        for (folder in folderNodes) {
            val children = onPhone(c, folder.id)
            val camera = children.firstOrNull { it.isFolder && it.name == CAMERA_ROLL }
            val filesUnderDevice = filesUnder(c, folder.id, 0)
            val rollFiles = if (camera != null) filesUnder(c, camera.id, 0) else null
            val bytes = filesUnderDevice.sumOf { it.sizeBytes.toLong() }
            val last = filesUnderDevice.mapNotNull { it.createdAtMs }.maxOrNull()?.let { Instant.ofEpochMilli(it) }
            val isThis = (camera != null && camera.id == ownFolder) || folder.name == localName
            val name = folder.name
            val match = server.firstOrNull { it.first.equals(name, ignoreCase = true) }
            val kind = kindOf(name, match?.first, isThis)
            val signedIn = when {
                isThis -> true
                match != null -> true
                else -> null
            }
            out += BackupDevice(
                id = folder.id,
                name = name,
                kind = kind,
                thisDevice = isThis,
                signedIn = signedIn,
                photos = rollFiles?.size,
                bytes = bytes,
                lastBackup = last,
            )
        }
        out.sortWith(compareByDescending<BackupDevice> { it.thisDevice }.thenBy { it.name.lowercase(Locale.ROOT) })
        return out
    }

    private suspend fun backupsRoot(c: LiveContext, files: FileServiceHandle): String? {
        val top = listChildren(c, files, null).filter { it.isFolder && !it.isTrashed }
        val candidates = top.map { f ->
            BackupRootCandidate(
                id = f.id,
                name = f.name,
                isTrashed = f.isTrashed,
                createdAtMs = f.createdAtMs ?: 0L,
                systemRole = f.systemRole,
            )
        }
        return when (val plan = c.core { backupResolveRoot(candidates) }) {
            is BackupRootPlan.Use -> plan.id
            is BackupRootPlan.Claim -> plan.id
            else -> null
        }
    }

    private suspend fun serverDevices(c: LiveContext): List<Pair<String, String>> = runCatching {
        val obj = c.http.json("GET", "/api/v1/account/devices")
        val arr: JSONArray = obj.optJSONArray("devices") ?: return@runCatching emptyList()
        val out = ArrayList<Pair<String, String>>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val name = o.optString("name", "").trim()
            if (name.isEmpty()) continue
            out += name to o.optString("kind", "").trim()
        }
        out
    }.getOrDefault(emptyList())

    private fun kindOf(folderName: String, serverName: String?, isThis: Boolean): BackupDevice.Kind {
        if (isThis) return BackupDevice.Kind.Phone
        val text = listOfNotNull(folderName, serverName).joinToString(" ").lowercase(Locale.ROOT)
        return when {
            text.contains("ipad") || text.contains("tablet") -> BackupDevice.Kind.Tablet
            listOf("phone", "ios", "android", "mobile").any { text.contains(it) } -> BackupDevice.Kind.Phone
            listOf("desktop", "mac", "windows", "linux", "computer", "cli").any { text.contains(it) } ->
                BackupDevice.Kind.Computer
            else -> BackupDevice.Kind.Other
        }
    }

    private suspend fun filesUnder(c: LiveContext, parentId: String, depth: Int): List<FileData> {
        if (depth > MAX_DEPTH) return emptyList()
        val out = ArrayList<FileData>()
        for (child in onPhone(c, parentId)) {
            if (child.isTrashed) continue
            if (child.isFolder) {
                out += filesUnder(c, child.id, depth + 1)
            } else if (child.name != ".device.json") {
                out += child
            }
        }
        return out
    }

    /** A folder from the list this phone keeps: the server would send every photo's thumbnail along, each time Backups opens. */
    private suspend fun onPhone(c: LiveContext, folder: String): List<FileData> {
        val out = ArrayList<FileData>()
        var after: String? = null
        do {
            val page = FileCore.of(c).page { files, store -> files.childrenPage(store, folder, FileSortKind.NAME, after, 500u) }
            out += page.records
            after = page.next
        } while (after != null)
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
}
