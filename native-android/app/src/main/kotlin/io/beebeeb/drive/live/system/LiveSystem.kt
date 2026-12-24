package io.beebeeb.drive.live.system

import android.Manifest
import android.app.Activity
import android.app.Application
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PersistableBundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.app.NotificationManagerCompat
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import io.beebeeb.drive.BuildConfig
import io.beebeeb.drive.core.Announcement
import io.beebeeb.drive.core.DriveError
import io.beebeeb.drive.core.FilesAppStatus
import io.beebeeb.drive.core.Permission
import io.beebeeb.drive.core.PermissionState
import io.beebeeb.drive.core.Route
import io.beebeeb.drive.core.SystemService
import io.beebeeb.drive.core.UploadState
import io.beebeeb.drive.live.DriveLive
import io.beebeeb.drive.live.LiveContext
import io.beebeeb.drive.live.transfers.LiveTransfers
import io.beebeeb.drive.live.transfers.syncProblems
import io.beebeeb.drive.provider.ProviderGate
import io.beebeeb.drive.provider.ProviderSwitch
import io.beebeeb.drive.provider.ProviderWrites
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.IOException
import java.lang.ref.WeakReference
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder
import java.util.UUID
import kotlin.coroutines.resume

class LiveSystem internal constructor(
    private val c: LiveContext,
    private val scope: CoroutineScope,
    private val store: DataStore<Preferences>,
) : SystemService {
    constructor(c: LiveContext) : this(
        c,
        CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
        SettingsStore.of(c.app),
    )

    private val context: Context = c.app
    private val network = Networks.of(c.app)

    override val online: StateFlow<Boolean> = network.online
    override val onMobileData: StateFlow<Boolean> = network.onMobileData

    private val _freeSpace = MutableStateFlow(FreeSpace.on(c.app.filesDir))
    override val freeSpace: StateFlow<Long?> = _freeSpace

    private val _announcement = MutableStateFlow<Announcement?>(null)
    override val announcement: StateFlow<Announcement?> = _announcement

    override val routes: Flow<Route> = emptyFlow()
    private val _filesLocation = MutableStateFlow(runCatching { ProviderSwitch.isEnabled(c.app) }.getOrDefault(false))
    override val filesLocation: StateFlow<Boolean> = _filesLocation
    override val filesLocationOff: StateFlow<Boolean> = MutableStateFlow(false)
    private val _filesAsked = MutableStateFlow(false)
    override val filesAsked: StateFlow<Boolean> = _filesAsked
    override val coreVersion: StateFlow<String?> = MutableStateFlow(BuildConfig.CORE_REV.takeIf { it.isNotBlank() })

    @Volatile private var currentActivity: WeakReference<ComponentActivity>? = null
    private val activityCallbacks = object : Application.ActivityLifecycleCallbacks {
        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
            if (activity is ComponentActivity) currentActivity = WeakReference(activity)
        }
        override fun onActivityStarted(activity: Activity) {}
        override fun onActivityResumed(activity: Activity) {
            if (activity is ComponentActivity) currentActivity = WeakReference(activity)
            DriveLive.planChanged()
            retryClipOnResume()
        }
        override fun onActivityPaused(activity: Activity) {}
        override fun onActivityStopped(activity: Activity) {}
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
        override fun onActivityDestroyed(activity: Activity) {
            if (currentActivity?.get() === activity) currentActivity = null
        }
    }

    init {
        NotificationChannels.ensure(context)
        c.app.registerActivityLifecycleCallbacks(activityCallbacks)
        refreshFreeSpace()
        scope.launch { refreshAnnouncement() }
        ProviderGate.onUnlockAsked = { _filesAsked.value = true }
        c.onOpen {
            refreshFreeSpace()
            refreshAnnouncement()
            _filesLocation.value = runCatching { ProviderSwitch.isEnabled(c.app) }.getOrDefault(_filesLocation.value)
        }
        c.onClose { _announcement.value = null }
        c.onFilesChanged { refreshFreeSpace() }
        c.onSignOut("push notifications", needsServer = true) {
            try {
                unregisterStoredDevices(c, store)
                true
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            }
        }
    }

    // Files app

    /** DA-0746: turns the DocumentsProvider component on or off without killing the app. */
    override suspend fun setFilesLocation(on: Boolean) {
        if (c.userId == null) throw DriveError(DriveError.Kind.Locked, "Unlock Beebeeb first.", "locked")
        try {
            withContext(Dispatchers.IO) { ProviderSwitch.setEnabled(c.app, on) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            throw DriveError(DriveError.Kind.Other, "Beebeeb could not be set up in Files. Try again.", "files_failed")
        }
        _filesLocation.value = on
    }

    /** True once after the Files app asked for an unlock or sign-in; the answer is only useful while Files is on. */
    override fun takeFilesUnlockRequest(): Boolean {
        val asked = ProviderGate.takeUnlockRequest()
        _filesAsked.value = false
        return asked && _filesLocation.value
    }

    /** DA-0746 status: what waits to upload (Files docs still open + queued uploads) and what cannot sync. */
    override suspend fun filesStatus(): FilesAppStatus {
        if (!_filesLocation.value) return FilesAppStatus()
        val (pendingCount, pendingBytes) = ProviderWrites.pendingSummary()
        val transfers = runCatching { DriveLive.services.transfers }.getOrNull() as? LiveTransfers
        val items = transfers?.items?.value.orEmpty()
        val waiting = items.filter { it.state !is UploadState.Done && it.state !is UploadState.Failed }
        val syncing = waiting.any { it.state is UploadState.Preparing || it.state is UploadState.Sending }
        val problems = try {
            transfers?.syncProblems().orEmpty()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyList()
        }
        return FilesAppStatus(
            syncing = syncing,
            problems = problems,
            waitingCount = pendingCount + waiting.size,
            waitingBytes = pendingBytes + waiting.sumOf { it.size ?: 0L },
        )
    }

    // Permissions

    override suspend fun permission(permission: Permission): PermissionState {
        if (permission == Permission.Notifications) return notificationPermission()
        if (permission == Permission.Photos) return photosPermission()
        val perm = androidPermission(permission) ?: return PermissionState.Denied
        if (granted(perm)) return PermissionState.Granted
        return if (wasAsked(permission)) PermissionState.Denied else PermissionState.NotAsked
    }

    /** All that a backup of photos and videos needs, asked in one question: also the place in a photo, which Android strips otherwise. */
    private fun photoPermissions(): Array<String> = buildList {
        if (Build.VERSION.SDK_INT >= 33) {
            add(Manifest.permission.READ_MEDIA_IMAGES)
            add(Manifest.permission.READ_MEDIA_VIDEO)
        } else {
            add(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
        if (Build.VERSION.SDK_INT >= 34) add(READ_SELECTED_PHOTOS)
        if (Build.VERSION.SDK_INT >= 29) add(Manifest.permission.ACCESS_MEDIA_LOCATION)
    }.toTypedArray()

    private suspend fun requestAll(activity: ComponentActivity, permissions: Array<String>): Map<String, Boolean> =
        suspendCancellableCoroutine { continuation ->
            val launcher = activity.activityResultRegistry.register(
                "beebeeb.permission.${UUID.randomUUID()}", ActivityResultContracts.RequestMultiplePermissions(),
            ) { answer -> if (continuation.isActive) continuation.resume(answer) }
            try {
                launcher.launch(permissions)
            } catch (_: IllegalStateException) {
                if (continuation.isActive) continuation.resume(emptyMap())
            }
        }

    override suspend fun ask(permission: Permission): PermissionState {
        val state = permission(permission)
        if (state.allows) {
            // Photos allowed earlier without videos or without the place: ask for the rest once more.
            if (permission == Permission.Photos && state == PermissionState.Granted &&
                photoPermissions().any { it != READ_SELECTED_PHOTOS && !granted(it) }
            ) {
                currentActivity?.get()?.takeIf { !it.isFinishing && !it.isDestroyed }?.let { requestAll(it, photoPermissions()) }
            }
            return permission(permission)
        }
        // Before the permission is given Android always says 'off': only then its own question must come first.
        if (permission == Permission.Notifications &&
            (Build.VERSION.SDK_INT < 33 || granted(Manifest.permission.POST_NOTIFICATIONS)) &&
            !NotificationManagerCompat.from(context).areNotificationsEnabled()
        ) {
            openNotificationSettings()
            return permission(permission)
        }
        val perm = androidPermission(permission)
        if (perm == null) {
            openSettingsFor(permission)
            return permission(permission)
        }
        val activity = currentActivity?.get()?.takeIf { !it.isFinishing && !it.isDestroyed }
        if (activity == null) {
            openSettingsFor(permission)
            return permission(permission)
        }
        if (wasAsked(permission) && !activity.shouldShowRequestPermissionRationale(perm)) {
            openSettingsFor(permission)
            return permission(permission)
        }
        markAsked(permission)
        val grantedNow = if (permission == Permission.Photos) requestAll(activity, photoPermissions())[perm] == true
            else requestFromUser(activity, perm)
        val after = permission(permission)
        if (!grantedNow && !after.allows && !activity.shouldShowRequestPermissionRationale(perm)) {
            openSettingsFor(permission)
        }
        return after
    }

    override fun openSettings() { openAppDetails() }

    private suspend fun notificationPermission(): PermissionState {
        val enabled = NotificationManagerCompat.from(context).areNotificationsEnabled()
        if (!enabled) {
            if (Build.VERSION.SDK_INT >= 33 && !granted(Manifest.permission.POST_NOTIFICATIONS) &&
                !wasAsked(Permission.Notifications)
            ) return PermissionState.NotAsked
            return PermissionState.Denied
        }
        if (Build.VERSION.SDK_INT >= 33 && !granted(Manifest.permission.POST_NOTIFICATIONS)) {
            return if (wasAsked(Permission.Notifications)) PermissionState.Denied else PermissionState.NotAsked
        }
        return PermissionState.Granted
    }

    private suspend fun photosPermission(): PermissionState {
        val perm = androidPermission(Permission.Photos) ?: return PermissionState.Denied
        if (granted(perm)) return PermissionState.Granted
        if (Build.VERSION.SDK_INT >= 34 && granted(READ_SELECTED_PHOTOS)) return PermissionState.Limited
        return if (wasAsked(Permission.Photos)) PermissionState.Denied else PermissionState.NotAsked
    }

    private fun androidPermission(permission: Permission): String? = when (permission) {
        Permission.Photos -> if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_IMAGES
            else Manifest.permission.READ_EXTERNAL_STORAGE
        Permission.Contacts -> Manifest.permission.READ_CONTACTS
        Permission.Calendar -> Manifest.permission.READ_CALENDAR
        Permission.Camera -> Manifest.permission.CAMERA
        Permission.Notifications -> if (Build.VERSION.SDK_INT >= 33) Manifest.permission.POST_NOTIFICATIONS else null
    }

    private fun granted(permission: String): Boolean =
        context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    private suspend fun wasAsked(permission: Permission): Boolean = try {
        store.data.first()[Keys.asked(permission)] == true
    } catch (_: IOException) {
        false
    }

    private suspend fun markAsked(permission: Permission) {
        try {
            store.edit { it[Keys.asked(permission)] = true }
        } catch (_: IOException) {
            // Without room the flag stays as it was; Android's own state still answers.
        }
    }

    /** Android's own question, shown through the current activity's result registry. */
    private suspend fun requestFromUser(activity: ComponentActivity, permission: String): Boolean =
        suspendCancellableCoroutine { continuation ->
            val registry = activity.activityResultRegistry
            val key = "beebeeb.permission.${UUID.randomUUID()}"
            val launcher = registry.register(key, ActivityResultContracts.RequestPermission()) { allowed ->
                if (continuation.isActive) continuation.resume(allowed)
            }
            try {
                launcher.launch(permission)
            } catch (_: IllegalStateException) {
                if (continuation.isActive) continuation.resume(false)
            }
        }

    private fun openSettingsFor(permission: Permission) {
        if (permission == Permission.Notifications) openNotificationSettings() else openAppDetails()
    }

    private fun openNotificationSettings() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            openAppDetails()
            return
        }
        val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            context.startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            openAppDetails()
        }
    }

    private fun openAppDetails() {
        val intent = Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.fromParts("package", context.packageName, null),
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            context.startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            // This phone has no settings screen for the app.
        }
    }

    // Secret on the clipboard

    private data class PendingClip(val text: String, val mark: String, val at: Long)

    private var clipJob: Job? = null
    @Volatile private var pendingClip: PendingClip? = null

    override fun copySecret(text: String) {
        val manager = context.getSystemService(ClipboardManager::class.java) ?: return
        val mark = UUID.randomUUID().toString()
        val clip = ClipData.newPlainText("Beebeeb", text)
        clip.description.extras = PersistableBundle().apply {
            putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
            putString(COPY_MARK, mark)
        }
        manager.setPrimaryClip(clip)
        // Whatever was waiting to be cleared has just been replaced.
        clipJob?.cancel()
        val pending = PendingClip(text, mark, System.currentTimeMillis())
        pendingClip = pending
        clipJob = scope.launch {
            delay(CLIP_CLEAR_MS)
            clearIfStillCopied(pending)
        }
    }

    /** After 60 s: clears the clipboard when [pending] is still the secret we copied; leaves it for the next resume when Android hides it. */
    private fun clearIfStillCopied(pending: PendingClip) {
        val manager = context.getSystemService(ClipboardManager::class.java) ?: return
        // Android gives no clipboard to an app that is not in front: then clearing something else is better than leaving a link with its key.
        val description = runCatching { manager.primaryClipDescription }.getOrNull() ?: return
        val same = description.extras?.getString(COPY_MARK) == pending.mark ||
            runCatching { manager.primaryClip }.getOrNull()?.let { clip ->
                clip.itemCount > 0 && clip.getItemAt(0).coerceToText(context).toString() == pending.text
            } == true
        if (same) runCatching { manager.clearPrimaryClip() }
        if (pendingClip == pending) pendingClip = null
    }

    /** Back in front after 60 s with the clipboard hidden in the background: try again once, as it is readable now. */
    private fun retryClipOnResume() {
        val pending = pendingClip ?: return
        if (System.currentTimeMillis() - pending.at < CLIP_CLEAR_MS) return
        scope.launch {
            delay(500)
            val current = pendingClip ?: return@launch
            if (System.currentTimeMillis() - current.at < CLIP_CLEAR_MS) return@launch
            clearIfStillCopied(current)
        }
    }

    // Free space and announcement

    private fun refreshFreeSpace() {
        _freeSpace.value = FreeSpace.on(c.app.filesDir)
    }

    private suspend fun refreshAnnouncement() {
        val text = withContext(Dispatchers.IO) {
            try {
                val connection = URL("${c.apiBase.trimEnd('/')}/health").openConnection() as HttpURLConnection
                try {
                    connection.requestMethod = "GET"
                    connection.connectTimeout = 5_000
                    connection.readTimeout = 5_000
                    connection.setRequestProperty("Accept", "application/json")
                    if (connection.responseCode !in 200..299) return@withContext null
                    val raw = connection.getHeaderField("X-Beebeeb-Announcement") ?: return@withContext null
                    runCatching { URLDecoder.decode(raw, "UTF-8") }.getOrDefault(raw)
                } finally {
                    connection.disconnect()
                }
            } catch (_: IOException) {
                null
            }
        }
        _announcement.value = text?.takeIf { it.isNotBlank() }?.let { Announcement(id = it, text = it) }
    }

    private companion object {
        const val READ_SELECTED_PHOTOS = "android.permission.READ_MEDIA_VISUAL_USER_SELECTED"
        const val COPY_MARK = "io.beebeeb.drive.copy"
        const val CLIP_CLEAR_MS = 60_000L
    }
}
