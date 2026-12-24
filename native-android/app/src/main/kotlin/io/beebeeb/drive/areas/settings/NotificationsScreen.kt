package io.beebeeb.drive.areas.settings

import android.app.NotificationManager
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.beebeeb.drive.DriveApp
import io.beebeeb.drive.R
import io.beebeeb.drive.core.NotificationSettings
import io.beebeeb.drive.core.Permission
import io.beebeeb.drive.core.Router
import io.beebeeb.drive.core.Services
import io.beebeeb.drive.live.system.NotificationChannels
import io.beebeeb.kit.ABanner
import io.beebeeb.kit.ABar
import io.beebeeb.kit.AGroup
import io.beebeeb.kit.Ak
import io.beebeeb.kit.AkIcon
import io.beebeeb.kit.AkSize
import io.beebeeb.kit.ARow
import io.beebeeb.kit.AScreen
import io.beebeeb.kit.ASwitchRow
import io.beebeeb.kit.ATextAction
import io.beebeeb.kit.rememberSnackState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** DA-0750: Notifications, and DA-0750b while Android has them off for Beebeeb. */
@Composable
fun NotificationsScreen(services: Services, router: Router) {
    val context = LocalContext.current
    val snack = rememberSnackState()
    val scope = rememberCoroutineScope()
    val settings by services.settings.notifications.collectAsState()
    // Without the build's FCM values or Google Play services there is no push from our server: those rows stay away (G7).
    val push = (context.applicationContext as? DriveApp)?.pushAvailable == true
    var allowed by remember { mutableStateOf<Boolean?>(null) }
    var channels by remember { mutableStateOf<Map<String, Boolean>>(emptyMap()) }
    var saving by remember { mutableStateOf(false) }
    var turningOn by remember { mutableStateOf(false) }
    val failed = stringResource(R.string.notify_save_failed)
    val androidOn = allowed != false

    fun readPermission() {
        scope.launch {
            allowed = runCatching { services.system.permission(Permission.Notifications).allows }.getOrDefault(true)
        }
    }

    fun readChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        val ids = listOf(
            NotificationChannels.newDeviceLogin,
            NotificationChannels.shareReceived,
            NotificationChannels.fileUpdated,
            NotificationChannels.storageWarning,
        )
        channels = ids.associateWith { id ->
            manager.getNotificationChannel(id)?.importance != NotificationManager.IMPORTANCE_NONE
        }
    }

    fun channelOn(id: String): Boolean = channels[id] ?: true

    fun openAndroidNotifications() {
        val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
        try {
            context.startActivity(intent)
        } catch (_: Exception) {
            services.system.openSettings()
        }
    }

    LaunchedEffect(Unit) {
        readPermission()
        readChannels()
    }
    LaunchedEffect(settings.newDeviceLogin) {
        if (!settings.newDeviceLogin) {
            runCatching { services.settings.saveNotifications(settings.copy(newDeviceLogin = true)) }
        }
    }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                readPermission()
                readChannels()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    fun save(new: NotificationSettings, askFirst: Boolean) {
        scope.launch {
            saving = true
            turningOn = askFirst
            try {
                if (askFirst) {
                    val state = services.system.ask(Permission.Notifications)
                    allowed = state.allows
                    if (!state.allows) return@launch
                }
                services.settings.saveNotifications(new.copy(newDeviceLogin = true))
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                snack.show(failed)
            } finally {
                saving = false
                turningOn = false
            }
        }
    }

    val enabled = androidOn && settings.push && !saving
    val securityOn = androidOn && channelOn(NotificationChannels.newDeviceLogin)

    AScreen(
        modifier = Modifier.fillMaxSize(),
        bar = { ABar(title = stringResource(R.string.notify_title), onBack = { router.dismiss() }) },
        snackbar = snack,
    ) {
        if (!androidOn) {
            ABanner(
                title = stringResource(R.string.notify_off_banner),
                text = stringResource(R.string.notify_off_banner_text),
                icon = AkIcon.Bell,
                action = ATextAction(label = stringResource(R.string.notify_open_settings)) { openAndroidNotifications() },
            )
            Text(
                text = stringResource(R.string.notify_no_marketing),
                modifier = Modifier.padding(start = AkSize.gutter, end = AkSize.gutter, top = 8.dp, bottom = 4.dp),
                style = Ak.type.label.copy(fontWeight = FontWeight.Normal),
                color = Ak.colors.sub,
            )
        } else {
            AGroup(footer = stringResource(R.string.notify_no_marketing), first = true) {
                item {
                    ASwitchRow(
                        title = stringResource(R.string.notify_allow),
                        checked = settings.push || turningOn,
                        onCheckedChange = { want -> save(settings.copy(push = want), askFirst = want) },
                        sub = stringResource(R.string.notify_allow_sub),
                        enabled = !saving,
                    )
                }
            }
        }
        if (push) {
            AGroup(
                title = stringResource(R.string.notify_security),
                footer = stringResource(if (securityOn) R.string.notify_security_footer else R.string.notify_security_footer_off),
                first = !androidOn,
            ) {
                item {
                    ARow(
                        title = stringResource(R.string.notify_security_title),
                        sub = stringResource(if (securityOn) R.string.notify_always_on else R.string.notify_off_in_android),
                    )
                }
            }
            AGroup(title = stringResource(R.string.notify_account)) {
                item {
                    val on = channelOn(NotificationChannels.shareReceived)
                    NotifySwitch(
                        title = stringResource(R.string.notify_shared),
                        sub = stringResource(R.string.notify_shared_sub),
                        checked = settings.shareReceived && on,
                        enabled = enabled && on,
                        onChange = { want -> save(settings.copy(shareReceived = want), askFirst = false) },
                    )
                }
                item {
                    val on = channelOn(NotificationChannels.fileUpdated)
                    NotifySwitch(
                        title = stringResource(R.string.notify_updates),
                        sub = stringResource(R.string.notify_updates_sub),
                        checked = settings.fileUpdated && on,
                        enabled = enabled && on,
                        onChange = { want -> save(settings.copy(fileUpdated = want), askFirst = false) },
                    )
                }
                item {
                    val on = channelOn(NotificationChannels.storageWarning)
                    NotifySwitch(
                        title = stringResource(R.string.notify_storage),
                        sub = stringResource(R.string.notify_storage_sub),
                        checked = settings.storageWarning && on,
                        enabled = enabled && on,
                        onChange = { want -> save(settings.copy(storageWarning = want), askFirst = false) },
                    )
                }
            }
        }
        // Daily summary and Weekly check-in are made by the app on the phone. Nothing makes them yet, so those rows stay away.
        AGroup(title = stringResource(R.string.notify_backups), first = !androidOn && !push) {
            item {
                NotifySwitch(
                    title = stringResource(R.string.notify_backup_done),
                    sub = stringResource(R.string.notify_backup_done_sub),
                    checked = settings.backupComplete,
                    enabled = enabled,
                    onChange = { want -> save(settings.copy(backupComplete = want), askFirst = false) },
                )
            }
            item {
                NotifySwitch(
                    title = stringResource(R.string.notify_backup_attention),
                    sub = stringResource(R.string.notify_backup_attention_sub),
                    checked = settings.needsAttention,
                    enabled = enabled,
                    onChange = { want -> save(settings.copy(needsAttention = want), askFirst = false) },
                )
            }
        }
    }
}

@Composable
private fun NotifySwitch(
    title: String,
    sub: String,
    checked: Boolean,
    enabled: Boolean,
    onChange: (Boolean) -> Unit,
) {
    ASwitchRow(
        title = title,
        checked = checked,
        onCheckedChange = onChange,
        sub = sub,
        enabled = enabled,
    )
}
