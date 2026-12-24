package io.beebeeb.drive.live.backup

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.provider.Settings
import java.io.File
import io.beebeeb.drive.core.DriveError
import io.beebeeb.drive.live.LiveContext
import io.beebeeb.drive.live.files.FileCore
import io.beebeeb.drive.live.files.SyncDevice
import io.beebeeb.drive.live.photos.PreviewJob
import kotlinx.coroutines.withContext
import org.json.JSONObject
import uniffi.beebeeb_uniffi.BackupDeviceFolderCandidate
import uniffi.beebeeb_uniffi.BackupDeviceFolderChoice
import uniffi.beebeeb_uniffi.BackupDeviceSelf
import uniffi.beebeeb_uniffi.BackupRootCandidate
import uniffi.beebeeb_uniffi.BackupRootPlan
import uniffi.beebeeb_uniffi.FileData
import uniffi.beebeeb_uniffi.FileServiceHandle
import uniffi.beebeeb_uniffi.backupDeviceFolderName
import uniffi.beebeeb_uniffi.backupFindDeviceFolder
import uniffi.beebeeb_uniffi.backupResolveRoot
import uniffi.beebeeb_uniffi.backupRootName

/** Finds or makes this device's `Backups/<device>/Camera Roll` folder, as the iPhone's BackupStore does. */
internal object BackupFolder {
    private const val CAMERA_ROLL = "Camera Roll"
    private const val MAX_PAGES = 2000

    /** The Backups root: only the server can flag it, and core refuses a backup outside a flagged one. */
    internal suspend fun root(c: LiveContext, plan: BackupRootPlan): String = when (plan) {
        is BackupRootPlan.Use -> plan.id
        is BackupRootPlan.Claim -> putRoot(c, JSONObject().put("folder_id", plan.id))
        else -> {
            val (id, name) = sealName(c, backupRootName())
            putRoot(c, JSONObject().put("folder_id", id).put("name_encrypted", name))
        }
    }

    private suspend fun putRoot(c: LiveContext, body: JSONObject): String =
        c.http.json("PUT", "/api/v1/backups/root", body).getString("id")

    /** A folder inside Backups. Core's own createFolder is for a person and refuses there. */
    internal suspend fun make(c: LiveContext, name: String, parentId: String): String {
        val (id, sealedName) = sealName(c, name)
        val body = JSONObject().put("folder_id", id).put("name_encrypted", sealedName).put("parent_id", parentId)
        return c.http.json("POST", "/api/v1/files/folder", body).getString("id")
    }

    private suspend fun sealName(c: LiveContext, name: String): Pair<String, String> = withContext(c.io) {
        val key = c.account.session()?.masterKey ?: throw DriveError(DriveError.Kind.Locked, "Unlock Beebeeb first.", "locked")
        try {
            key.newOwnerItemId().use { it.idText() to it.encryptName(name, null, 0.toUByte()) }
        } finally {
            key.close()
        }
    }

    fun deviceName(app: Context): String {
        val global = runCatching { Settings.Global.getString(app.contentResolver, Settings.Global.DEVICE_NAME) }.getOrNull()
        return global?.takeIf { it.isNotBlank() } ?: Build.MODEL?.takeIf { it.isNotBlank() } ?: "Android"
    }

    suspend fun cameraRoll(c: LiveContext, userId: String, p: SharedPreferences, force: Boolean): String? {
        val cached = p.getString("roll_folder_$userId", null)
        if (!force && !cached.isNullOrBlank()) return cached
        val files = c.core { c.client.files() }
        val top = listFolders(c, files, null)
        val candidates = top.map { f ->
            BackupRootCandidate(
                id = f.id,
                name = f.name,
                isTrashed = f.isTrashed,
                createdAtMs = f.createdAtMs ?: 0L,
                systemRole = f.systemRole,
            )
        }
        val rootId = root(c, c.core { backupResolveRoot(candidates) })
        val deviceId = SyncDevice.id(c)
        val deviceName = deviceName(c.app)
        val rootChildren = listFolders(c, files, rootId)
        val canonical = runCatching { backupDeviceFolderName(deviceName, deviceId, emptyList()) }.getOrNull()
        var deviceFolderId = rootChildren.firstOrNull { it.name == canonical }?.id
        if (deviceFolderId == null) {
            val devCandidates = rootChildren.map { BackupDeviceFolderCandidate(it.id, it.name ?: "", null) }
            val choice = c.core { backupFindDeviceFolder(BackupDeviceSelf(deviceId, deviceName, "android"), devCandidates) }
            deviceFolderId = when (choice) {
                is BackupDeviceFolderChoice.Existing -> choice.folderId
                is BackupDeviceFolderChoice.AdoptLegacy -> choice.folderId
                is BackupDeviceFolderChoice.Create -> make(c, choice.name, rootId)
            }
        }
        val rollChildren = listFolders(c, files, deviceFolderId)
        val rollId = rollChildren.firstOrNull { it.name.equals(CAMERA_ROLL, ignoreCase = true) }?.id
            ?: make(c, CAMERA_ROLL, requireNotNull(deviceFolderId))
        PreviewJob.ownDeviceFolder = rollId
        p.edit().putString("device_folder_$userId", deviceFolderId).putString("roll_folder_$userId", rollId).apply()
        return rollId
    }

    /** Core's settings for this device: its folder, Wi-Fi only, the canonical device id and when setup happened. */
    fun configuration(
        c: LiveContext,
        userId: String,
        folder: String,
        settings: io.beebeeb.drive.core.BackupSettings,
        p: SharedPreferences,
    ): uniffi.beebeeb_uniffi.BackupConfigurationData {
        val key = "setup_at_$userId"
        if (!p.contains(key)) p.edit().putLong(key, System.currentTimeMillis()).apply()
        return uniffi.beebeeb_uniffi.BackupConfigurationData(
            folderId = folder,
            wifiOnly = settings.wifiOnly,
            deviceId = SyncDevice.id(c),
            setupAtMs = p.getLong(key, System.currentTimeMillis()),
            legacyLastBackupMs = null,
        )
    }

    /** Removes exported copies older than a week (a crash can leave one behind). */
    fun cleanupExports(app: Context) {
        val files = File(File(app.noBackupFilesDir, "backup"), "export").listFiles() ?: return
        val cutoff = System.currentTimeMillis() - 7L * 24 * 60 * 60 * 1000
        for (f in files) if (f.isFile && f.lastModified() < cutoff) f.delete()
    }

    private suspend fun listFolders(c: LiveContext, files: FileServiceHandle, parentId: String?): List<FileData> {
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
            out += records.filter { it.isFolder }
            cursor = next
            if (cursor == null) break
        }
        return out
    }
}
