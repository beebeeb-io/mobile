package io.beebeeb.drive.live.system

import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationChannelGroup
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import io.beebeeb.drive.R
import io.beebeeb.drive.core.AppTheme
import io.beebeeb.drive.core.FileSort
import io.beebeeb.drive.core.FirstRunState
import io.beebeeb.drive.core.FolderView
import io.beebeeb.drive.core.Permission
import io.beebeeb.drive.core.PhotoLoading
import io.beebeeb.drive.core.SetupItem
import io.beebeeb.drive.core.SpeedSummary
import io.beebeeb.drive.core.ViewMode
import io.beebeeb.drive.core.ThumbnailJob
import io.beebeeb.drive.live.LiveContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.time.Instant
import java.util.UUID

/** The channels of DA-0750, with the names the notifications screen shows. Android shows a server notification on the channel it names. */
internal object NotificationChannels {
    const val newDeviceLogin = "new_device_login"
    const val shareReceived = "share_received"
    const val fileUpdated = "file_updated"
    const val storageWarning = "storage_warning"
    const val fileRequestReceived = "file_request_received"
    const val sharedFolderFilesAdded = "shared_folder_files_added"
    const val sharedFolderItemsDeleted = "shared_folder_items_deleted"
    const val backupFinished = "backup_finished"
    const val backupAttention = "backup_attention"

    /** The group of Shared with you: share_received and the three events of a shared folder. */
    private const val sharedGroup = "shared"

    /** Channel ids of earlier builds with no notification ever sent on them. */
    private val legacy = listOf("security", "shared", "file_updates", "storage", "daily_summary", "weekly_checkin")

    private class Row(
        val id: String,
        val nameRes: Int,
        val importance: Int,
        val privateOnLock: Boolean,
        val group: String? = null,
    )

    private val rows = listOf(
        Row(newDeviceLogin, R.string.notify_security_title, NotificationManager.IMPORTANCE_HIGH, false),
        Row(shareReceived, R.string.notify_shared, NotificationManager.IMPORTANCE_DEFAULT, false, sharedGroup),
        Row(fileUpdated, R.string.notify_updates, NotificationManager.IMPORTANCE_DEFAULT, false),
        Row(storageWarning, R.string.notify_storage, NotificationManager.IMPORTANCE_DEFAULT, false),
        Row(fileRequestReceived, R.string.notify_shared, NotificationManager.IMPORTANCE_DEFAULT, false, sharedGroup),
        Row(sharedFolderFilesAdded, R.string.notify_shared, NotificationManager.IMPORTANCE_DEFAULT, false, sharedGroup),
        Row(sharedFolderItemsDeleted, R.string.notify_shared, NotificationManager.IMPORTANCE_DEFAULT, false, sharedGroup),
        Row(backupFinished, R.string.notify_backup_done, NotificationManager.IMPORTANCE_DEFAULT, true),
        Row(backupAttention, R.string.notify_backup_attention, NotificationManager.IMPORTANCE_DEFAULT, true),
    )

    /** Creates the channels once; a channel the user changed keeps his choice. */
    fun ensure(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        for (old in legacy) manager.deleteNotificationChannel(old)
        if (manager.getNotificationChannelGroup(sharedGroup) == null) {
            manager.createNotificationChannelGroup(NotificationChannelGroup(sharedGroup, context.getString(R.string.notify_shared)))
        }
        for (row in rows) {
            if (manager.getNotificationChannel(row.id) != null) continue
            val channel = NotificationChannel(row.id, context.getString(row.nameRes), row.importance)
            if (row.privateOnLock) channel.lockscreenVisibility = Notification.VISIBILITY_PRIVATE
            if (row.group != null) channel.group = row.group
            manager.createNotificationChannel(channel)
        }
    }
}

/** The notification switches the server keeps, per account. */
internal data class ServerPrefs(
    val fileUpdated: Boolean = false,
    val shareReceived: Boolean = true,
    val storageWarning: Boolean = true,
    val newDeviceLogin: Boolean = true,
    val backupComplete: Boolean = false,
) {
    companion object {
        fun parse(body: JSONObject): ServerPrefs {
            val source = body.optJSONObject("preferences") ?: body
            return ServerPrefs(
                fileUpdated = source.optBoolean("file_updated", false),
                shareReceived = source.optBoolean("share_received", true),
                storageWarning = source.optBoolean("storage_warning", true),
                newDeviceLogin = source.optBoolean("new_device_login", true),
                backupComplete = source.optBoolean("backup_complete", false),
            )
        }
    }
}

internal class NotificationApi(private val c: LiveContext) {
    private val path = "/api/v1/notifications/preferences"

    suspend fun load(): ServerPrefs = ServerPrefs.parse(c.http.json("GET", path))

    suspend fun save(fields: JSONObject): ServerPrefs = ServerPrefs.parse(c.http.json("PUT", path, fields))

    /** Drive's own register, as the iPhone app does: never /devices/this. */
    suspend fun register(deviceId: String, token: String, clientDeviceId: String?) {
        val body = JSONObject()
            .put("device_id", deviceId)
            .put("platform", "android")
            .put("token", token)
            .put("token_kind", "fcm")
        if (clientDeviceId != null) body.put("client_device_id", clientDeviceId)
        c.http.json("POST", "/api/v1/notifications/register-device", body)
    }

    suspend fun unregister(deviceId: String) {
        c.http.json("DELETE", "/api/v1/notifications/unregister-device", JSONObject().put("device_id", deviceId))
    }
}

/**
 * Registers this phone with the server for Google's push service, again at each start and when Google gives a new token. The id is
 * kept once the server has taken it, so that signing out can unregister it; the client device id rides along when sync has one.
 */
internal object PushRegistration {
    private val lock = Mutex()

    suspend fun register(c: LiveContext, store: DataStore<Preferences>, token: String) {
        lock.withLock {
            val prefs = try {
                store.data.first()
            } catch (_: IOException) {
                emptyPreferences()
            }
            val deviceId = prefs[Keys.pushDeviceId] ?: UUID.randomUUID().toString().lowercase()
            NotificationApi(c).register(deviceId, token, knownClientDeviceId(c.app))
            store.edit { it[Keys.pushDeviceId] = deviceId }
        }
    }

    /** Where sync on this phone (SyncDevice) keeps its id, once it has one. */
    private fun knownClientDeviceId(app: Application): String? {
        val raw = app.getSharedPreferences("drive_sync", Context.MODE_PRIVATE).getString("device_id", null) ?: return null
        return raw.takeIf { runCatching { UUID.fromString(it) }.isSuccess }
    }
}

/**
 * Tells the server to stop pushing to the devices this phone registered. Throws when the server did not take it;
 * the caller then keeps the sign-out or the old switch.
 */
internal suspend fun unregisterStoredDevices(c: LiveContext, store: DataStore<Preferences>) {
    val prefs = try {
        store.data.first()
    } catch (_: IOException) {
        emptyPreferences()
    }
    val ids = listOfNotNull(prefs[Keys.pushDeviceId], prefs[Keys.syncDeviceId]).distinct()
    if (ids.isEmpty()) return
    val api = NotificationApi(c)
    for (id in ids) api.unregister(id)
    try {
        store.edit {
            it.remove(Keys.pushDeviceId)
            it.remove(Keys.syncDeviceId)
        }
    } catch (_: IOException) {
        // The server already forgets this phone; the stored ids are harmless without it.
    }
}

/** The keys of the one preferences file on this phone. */
internal object Keys {
    val theme = stringPreferencesKey("theme")
    val viewMode = stringPreferencesKey("viewMode")
    val photoLoading = stringPreferencesKey("photoLoading")
    val photoColumns = intPreferencesKey("photoColumns")
    val recentSearches = stringPreferencesKey("recentSearches")
    val folderViews = stringPreferencesKey("folderViews")
    val downloadLimit = longPreferencesKey("downloadLimit")
    val speedSummary = stringPreferencesKey("speedSummary")
    val notificationsOff = booleanPreferencesKey("notificationsOff")
    val noticeDailySummary = booleanPreferencesKey("noticeDailySummary")
    val noticeWeeklyCheckIn = booleanPreferencesKey("noticeWeeklyCheckIn")
    val noticeNeedsAttention = booleanPreferencesKey("noticeNeedsAttention")
    val pushDeviceId = stringPreferencesKey("pushDeviceId")
    val syncDeviceId = stringPreferencesKey("syncDeviceId")
    fun firstRun(userId: String) = stringPreferencesKey("firstRun.$userId")
    fun asked(permission: Permission) = booleanPreferencesKey("asked.${permission.name.lowercase()}")
}

/** One preferences file per process, shared by settings and system. */
internal object SettingsStore {
    @Volatile private var data: DataStore<Preferences>? = null

    fun of(app: Application): DataStore<Preferences> {
        data?.let { return it }
        return synchronized(this) {
            data ?: PreferenceDataStoreFactory.create(
                corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
            ) {
                File(app.noBackupFilesDir, "settings/drive.preferences_pb").also { it.parentFile?.mkdirs() }
            }.also { data = it }
        }
    }
}

/** The state of the thumbnail queue. The worker that builds thumbnails reports its counts here. */
object ThumbnailJobs {
    private val _state = MutableStateFlow(ThumbnailJob())
    val state: StateFlow<ThumbnailJob> = _state.asStateFlow()

    fun start() { _state.update { it.copy(phase = ThumbnailJob.Phase.Running) } }
    fun pause() { _state.update { it.copy(phase = ThumbnailJob.Phase.Paused) } }
    fun report(job: ThumbnailJob) { _state.value = job }
}

/** Reads and writes the JSON stored in the preferences file. */
internal object SettingsCodec {
    fun themeOf(value: String?): AppTheme = when (value) {
        "light" -> AppTheme.Light
        "dark" -> AppTheme.Dark
        else -> AppTheme.System
    }

    fun photoLoadingOf(value: String?): PhotoLoading = when (value) {
        "light" -> PhotoLoading.DataSaver
        "smooth" -> PhotoLoading.Smooth
        else -> PhotoLoading.Balanced
    }

    /** What downloads may take on this phone: the chosen limit, else the one that goes with how photos load. */
    fun downloadLimitOf(prefs: Preferences): Long = prefs[Keys.downloadLimit] ?: when (photoLoadingOf(prefs[Keys.photoLoading])) {
        PhotoLoading.DataSaver -> 150L shl 20
        PhotoLoading.Balanced -> 500L shl 20
        PhotoLoading.Smooth -> 1500L shl 20
    }

    fun parseSearches(raw: String?): List<String> {
        if (raw.isNullOrEmpty()) return emptyList()
        return try {
            val arr = JSONArray(raw)
            val out = mutableListOf<String>()
            for (i in 0 until arr.length()) {
                val value = arr.optString(i)
                if (value.isNotEmpty()) out.add(value)
            }
            out.take(10)
        } catch (_: JSONException) {
            emptyList()
        }
    }

    fun setupKey(item: SetupItem): String = when (item) {
        SetupItem.AppLock -> "app-lock"
        SetupItem.PhotoBackup -> "photo-backup"
        SetupItem.Contacts -> "contacts"
        SetupItem.Calendar -> "calendar"
        SetupItem.Notifications -> "notifications"
    }

    fun parseFirstRun(raw: String?): FirstRunState {
        if (raw == null) return FirstRunState()
        return try {
            val obj = JSONObject(raw)
            val arr = obj.optJSONArray("remaining") ?: JSONArray()
            val remaining = mutableSetOf<SetupItem>()
            for (i in 0 until arr.length()) {
                when (arr.optString(i)) {
                    "app-lock" -> remaining.add(SetupItem.AppLock)
                    "photo-backup" -> remaining.add(SetupItem.PhotoBackup)
                    "contacts" -> remaining.add(SetupItem.Contacts)
                    "calendar" -> remaining.add(SetupItem.Calendar)
                    "notifications" -> remaining.add(SetupItem.Notifications)
                }
            }
            FirstRunState(
                done = obj.optBoolean("done", false),
                remaining = remaining,
                cardDismissed = obj.optBoolean("cardDismissed", false),
            )
        } catch (_: JSONException) {
            FirstRunState()
        }
    }

    fun sortKey(sort: FileSort): String = when (sort) {
        FileSort.Name -> "name"
        FileSort.Modified -> "modified"
        FileSort.Size -> "size"
        FileSort.Kind -> "kind"
    }

    fun parseFolderViews(raw: String?): Map<String, FolderView> {
        if (raw.isNullOrEmpty()) return emptyMap()
        return try {
            val obj = JSONObject(raw)
            val out = mutableMapOf<String, FolderView>()
            val keys = obj.keys()
            while (keys.hasNext()) {
                val id = keys.next()
                val v = obj.optJSONObject(id) ?: continue
                out[id] = FolderView(
                    mode = if (v.optString("mode") == "grid") ViewMode.Grid else ViewMode.List,
                    sort = when (v.optString("sort")) {
                        "modified" -> FileSort.Modified
                        "size" -> FileSort.Size
                        "kind" -> FileSort.Kind
                        else -> FileSort.Name
                    },
                    reversed = v.optBoolean("reversed", false),
                    foldersFirst = v.optBoolean("foldersFirst", true),
                )
            }
            out
        } catch (_: JSONException) {
            emptyMap()
        }
    }

    fun parseSpeedSummary(raw: String?): SpeedSummary? {
        if (raw.isNullOrEmpty()) return null
        return try {
            val o = JSONObject(raw)
            SpeedSummary(
                date = Instant.ofEpochMilli(o.getLong("date")),
                onWifi = o.optBoolean("onWifi", true),
                latency = o.optDouble("latency", 0.0),
                latencyMin = o.optDouble("latencyMin", 0.0),
                latencyMax = o.optDouble("latencyMax", 0.0),
                jitter = o.optDouble("jitter", 0.0),
                download = o.optDouble("download", 0.0),
                upload = if (o.has("upload") && !o.isNull("upload")) o.getDouble("upload") else null,
                encryption = if (o.has("encryption") && !o.isNull("encryption")) o.getDouble("encryption") else null,
            )
        } catch (_: JSONException) {
            null
        }
    }
}
