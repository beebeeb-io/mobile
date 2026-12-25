package io.beebeeb.drive.areas.settings

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.beebeeb.account.AccountPage
import io.beebeeb.account.AccountState
import io.beebeeb.drive.BuildConfig
import io.beebeeb.drive.R
import io.beebeeb.drive.areas.setup.accountOf
import io.beebeeb.drive.areas.setup.formatBytes
import io.beebeeb.drive.core.AppTab
import io.beebeeb.drive.core.BackupSummary
import io.beebeeb.drive.core.Permission
import io.beebeeb.drive.core.PreviewSettings
import io.beebeeb.drive.core.Route
import io.beebeeb.drive.core.Router
import io.beebeeb.drive.core.Services
import io.beebeeb.drive.core.SettingsPage
import io.beebeeb.drive.core.TrashSummary
import io.beebeeb.drive.core.UsageSlice
import io.beebeeb.kit.ABar
import io.beebeeb.kit.ABarAction
import io.beebeeb.kit.AGroup
import io.beebeeb.kit.ALead
import io.beebeeb.kit.ARow
import io.beebeeb.kit.AScreen
import io.beebeeb.kit.AkIcon
import java.text.NumberFormat
import kotlinx.coroutines.flow.MutableStateFlow

private const val SUPPORT_URL = "https://beebeeb.io/support"
private const val PRIVACY_URL = "https://beebeeb.io/privacy"
private const val STORAGE_LOCATION_URL = "https://app.beebeeb.io/settings/data-residency"
private const val TERMS_URL = "https://beebeeb.io/legal"

@Composable
fun SettingsScreen(services: Services, router: Router) {
    val context = LocalContext.current
    val account = remember { accountOf(context) }
    val accountFlow = remember { account?.state ?: MutableStateFlow<AccountState>(AccountState.Loading) }
    val accountState by accountFlow.collectAsState()
    val profile = (accountState as? AccountState.SignedIn)?.profile

    val plan by services.plan.collectAsState()
    val lockOn by services.settings.lockOn.collectAsState()
    val lockDelay by services.settings.lockDelay.collectAsState()
    val filesLocation by services.system.filesLocation.collectAsState()
    val filesLocationOff by services.system.filesLocationOff.collectAsState()
    val notifications by services.settings.notifications.collectAsState()
    val backupStatus by services.backup.status.collectAsState()
    val backupSettings by services.backup.settings.collectAsState()
    val backupSummary = remember(backupStatus, backupSettings) { services.backup.summary }

    var usage by remember { mutableStateOf<List<UsageSlice>?>(null) }
    var trash by remember { mutableStateOf<TrashSummary?>(null) }
    var previews by remember { mutableStateOf<PreviewSettings?>(null) }
    var notificationsAllowed by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        usage = try {
            services.settings.usage()
        } catch (e: Throwable) {
            null
        }
        trash = try {
            services.files.trashSummary()
        } catch (e: Throwable) {
            null
        }
        previews = try {
            services.photos.previewSettings()
        } catch (e: Throwable) {
            null
        }
        notificationsAllowed = try {
            services.system.permission(Permission.Notifications).allows
        } catch (e: Throwable) {
            false
        }
    }

    val openFailed: () -> Unit = {
        router.toast(context.getString(R.string.settings_could_not_open))
    }

    val storageValue = plan?.let {
        context.getString(
            R.string.settings_storage_value,
            formatBytes(it.used),
            formatBytes(it.limit),
        )
    }
    val filesBytes = usage?.firstOrNull { it.name.equals("Files", ignoreCase = true) }?.bytes
    val photosBytes = usage?.firstOrNull { it.name.equals("Photos", ignoreCase = true) }?.bytes
    val storageSub = listOfNotNull(
        filesBytes?.let { context.getString(R.string.settings_storage_files, formatBytes(it)) },
        photosBytes?.let { context.getString(R.string.settings_storage_photos, formatBytes(it)) },
    ).joinToString(" · ").ifEmpty { null }

    val lockValue = when {
        !lockOn -> stringResource(R.string.settings_off)
        lockDelay <= 0 -> stringResource(R.string.settings_lock_now)
        else -> stringResource(
            R.string.settings_lock_minutes,
            maxOf(1, (lockDelay + 59) / 60),
        )
    }
    val trashValue = trash?.let { summary ->
        when {
            summary.count <= 0 -> null
            summary.count == 1 -> stringResource(R.string.settings_trash_one)
            else -> context.getString(
                R.string.settings_trash_many,
                NumberFormat.getIntegerInstance().format(summary.count),
            )
        }
    }
    val previewsValue = previews?.let { settings ->
        if (!settings.enabled) {
            stringResource(R.string.settings_previews_off)
        } else {
            val size = stringResource(previewSizeLabel(settings.pixels))
            val format = stringResource(previewFormatLabel(settings.format))
            "$size $format"
        }
    }
    val backupsValue = when (backupSummary) {
        BackupSummary.Off -> stringResource(R.string.settings_backup_photos_off)
        BackupSummary.NoAccess -> stringResource(R.string.settings_backup_none)
        BackupSummary.Blocked, BackupSummary.Failed ->
            stringResource(R.string.settings_backup_attention)
        BackupSummary.WaitingForWifi, BackupSummary.Paused ->
            if (backupSettings.photos) {
                stringResource(R.string.settings_backup_photos_wifi)
            } else {
                stringResource(R.string.settings_backup_photos_off)
            }
        BackupSummary.Scanning, is BackupSummary.Uploading, BackupSummary.Waiting,
        BackupSummary.Done -> stringResource(R.string.settings_backup_photos_on)
    }

    AScreen(
        modifier = Modifier.fillMaxSize(),
        bar = {
            ABar(
                title = stringResource(R.string.settings_title),
                root = true,
                actions = listOf(
                    ABarAction(
                        icon = AkIcon.Search,
                        label = stringResource(R.string.settings_search),
                        onClick = { router.setTab(AppTab.Search) },
                    ),
                ),
            )
        },
        scroll = null,
    ) {
        LazyColumn(modifier = Modifier.fillMaxSize()) {
            item {
                AGroup(first = true) {
                    item {
                        ARow(
                            title = stringResource(R.string.settings_sign_in_device),
                            sub = stringResource(R.string.settings_sign_in_device_sub),
                            lead = ALead.Tile(AkIcon.Plus),
                            wrap = true,
                            onClick = { router.push(Route.Account(AccountPage.ApproveSignIn)) },
                        )
                    }
                }
            }
            item {
                AGroup {
                    if (profile != null) {
                        item {
                            ARow(
                                title = profile.label,
                                sub = profile.email,
                                lead = ALead.Avatar(profile.initials),
                                onClick = { router.push(Route.Account(AccountPage.Home)) },
                            )
                        }
                    }
                    item {
                        ARow(
                            title = stringResource(R.string.settings_storage),
                            sub = storageSub,
                            value = storageValue,
                            wrap = true,
                            onClick = { router.push(Route.Storage) },
                        )
                    }
                }
            }
            item {
                AGroup(title = stringResource(R.string.settings_group_security)) {
                    item {
                        ARow(
                            title = stringResource(R.string.settings_app_lock),
                            value = lockValue,
                            lead = ALead.Tile(AkIcon.Lock),
                            onClick = { router.push(Route.Account(AccountPage.AppLock)) },
                        )
                    }
                    item {
                        ARow(
                            title = stringResource(R.string.settings_sign_in_security),
                            lead = ALead.Tile(AkIcon.Key),
                            onClick = { router.push(Route.Account(AccountPage.SignInAndSecurity)) },
                        )
                    }
                    item {
                        ARow(
                            title = stringResource(R.string.settings_devices),
                            lead = ALead.Tile(AkIcon.Devices),
                            onClick = { router.push(Route.Account(AccountPage.Devices)) },
                        )
                    }
                }
            }
            item {
                AGroup(title = stringResource(R.string.settings_group_backups)) {
                    item {
                        ARow(
                            title = stringResource(R.string.settings_backups),
                            value = backupsValue,
                            lead = ALead.Tile(AkIcon.Sync),
                            onClick = { router.push(Route.SettingsPage(SettingsPage.Backups)) },
                        )
                    }
                    item {
                        ARow(
                            title = stringResource(R.string.settings_thumbnails),
                            value = previewsValue,
                            lead = ALead.Tile(AkIcon.Photo),
                            onClick = { router.push(Route.Thumbnails) },
                        )
                    }
                    item {
                        ARow(
                            title = stringResource(R.string.settings_files_app),
                            value = if (filesLocation && !filesLocationOff) {
                                stringResource(R.string.settings_on)
                            } else {
                                stringResource(R.string.settings_off)
                            },
                            lead = ALead.Tile(AkIcon.Folder),
                            onClick = { router.push(Route.FilesApp) },
                        )
                    }
                    item {
                        ARow(
                            title = stringResource(R.string.settings_trash),
                            value = trashValue,
                            lead = ALead.Tile(AkIcon.Trash),
                            onClick = { router.push(Route.Trash) },
                        )
                    }
                }
            }
            item {
                AGroup(title = stringResource(R.string.settings_group_app)) {
                    item {
                        ARow(
                            title = stringResource(R.string.settings_notifications),
                            value = if (notifications.push && notificationsAllowed) {
                                stringResource(R.string.settings_on)
                            } else {
                                stringResource(R.string.settings_off)
                            },
                            lead = ALead.Tile(AkIcon.Bell),
                            onClick = { router.push(Route.SettingsPage(SettingsPage.Notifications)) },
                        )
                    }
                    item {
                        ARow(
                            title = stringResource(R.string.settings_show_guide),
                            lead = ALead.Tile(AkIcon.Info),
                            onClick = { router.startGuide() },
                        )
                    }
                    item {
                        ARow(
                            title = stringResource(R.string.settings_help),
                            lead = ALead.Tile(AkIcon.Help),
                            external = true,
                            onClick = { openUrl(context, SUPPORT_URL, openFailed) },
                        )
                    }
                    item {
                        ARow(
                            title = stringResource(R.string.settings_speed_test),
                            lead = ALead.Tile(AkIcon.Speed),
                            onClick = { router.push(Route.SpeedTest) },
                        )
                    }
                }
            }
            item {
                AGroup(title = stringResource(R.string.settings_group_privacy)) {
                    item {
                        ARow(
                            title = stringResource(R.string.settings_privacy),
                            lead = ALead.Tile(AkIcon.Shield),
                            external = true,
                            onClick = { openUrl(context, PRIVACY_URL, openFailed) },
                        )
                    }
                    item {
                        ARow(
                            title = stringResource(R.string.settings_export),
                            lead = ALead.Tile(AkIcon.Export),
                            onClick = { router.push(Route.Account(AccountPage.Export)) },
                        )
                    }
                    item {
                        ARow(
                            title = stringResource(R.string.settings_storage_location),
                            sub = stringResource(R.string.settings_europe),
                            lead = ALead.Tile(AkIcon.Globe),
                            external = true,
                            onClick = { openUrl(context, STORAGE_LOCATION_URL, openFailed) },
                        )
                    }
                }
            }
            item {
                AGroup(title = stringResource(R.string.settings_group_about)) {
                    item {
                        ARow(
                            title = stringResource(R.string.settings_terms),
                            lead = ALead.Tile(AkIcon.Doc),
                            external = true,
                            onClick = { openUrl(context, TERMS_URL, openFailed) },
                        )
                    }
                    item {
                        ARow(
                            title = stringResource(R.string.settings_about),
                            sub = "Version " + BuildConfig.VERSION_NAME,
                            lead = ALead.Tile(AkIcon.Info),
                            onClick = { router.push(Route.About) },
                        )
                    }
                }
            }
            item { Spacer(Modifier.height(24.dp)) }
        }
    }
}

private fun openUrl(context: Context, url: String, onFail: () -> Unit) {
    try {
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
    } catch (e: Exception) {
        onFail()
    }
}

private fun previewSizeLabel(pixels: Int): Int = when (pixels) {
    1280 -> R.string.previews_size_720
    1920 -> R.string.previews_size_1080
    2560 -> R.string.previews_size_2k
    else -> R.string.previews_size_4k
}

private fun previewFormatLabel(format: PreviewSettings.Format): Int = when (format) {
    PreviewSettings.Format.Heic -> R.string.previews_heic
    PreviewSettings.Format.Jpeg -> R.string.previews_jpeg
}
