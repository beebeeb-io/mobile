package io.beebeeb.drive.areas.setup

import android.content.Context
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.fragment.app.FragmentActivity
import io.beebeeb.account.AccountClient
import io.beebeeb.account.LockAfter
import io.beebeeb.account.LockMethod
import io.beebeeb.account.LockResult
import io.beebeeb.account.backend.AccountKitError
import io.beebeeb.account.backend.Codes
import io.beebeeb.drive.DriveApp
import io.beebeeb.drive.R
import io.beebeeb.drive.core.BackupSettings
import io.beebeeb.drive.core.Permission
import io.beebeeb.drive.core.Router
import io.beebeeb.drive.core.Services
import io.beebeeb.kit.ABanner
import io.beebeeb.kit.AGroup
import io.beebeeb.kit.ALead
import io.beebeeb.kit.ARow
import io.beebeeb.kit.ASwitchRow
import io.beebeeb.kit.ATextAction
import io.beebeeb.kit.Ak
import io.beebeeb.kit.AkTone
import io.beebeeb.kit.AkIcon
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** DA-0205: Contacts and calendar. */
@Composable
internal fun PeopleStep(
    services: Services,
    onNext: () -> Unit,
    onSkip: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val settings by services.backup.settings.collectAsState()
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var refused by remember { mutableStateOf<Permission?>(null) }
    val failed = stringResource(R.string.setup_people_failed)

    fun toggle(permission: Permission, on: Boolean, apply: (BackupSettings) -> BackupSettings) {
        scope.launch {
            busy = true
            error = null
            try {
                if (on) {
                    val state = services.system.ask(permission)
                    if (state.allows) {
                        refused = null
                        services.backup.update(apply(services.backup.settings.value))
                    } else {
                        refused = permission
                    }
                } else {
                    refused = null
                    services.backup.update(apply(services.backup.settings.value))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.setupMessage(failed)
            } finally {
                busy = false
            }
        }
    }

    SetupScaffold(
        step = 5,
        icon = AkIcon.People,
        title = stringResource(R.string.setup_people_title),
        text = stringResource(R.string.setup_people_text),
        main = stringResource(R.string.setup_continue),
        onMain = onNext,
        mainEnabled = !busy,
        onNotNow = onNext,
        onSkip = onSkip,
        error = error,
    ) {
        AGroup {
            item {
                ASwitchRow(
                    title = stringResource(R.string.setup_contacts_row),
                    checked = settings.contacts,
                    onCheckedChange = { on -> toggle(Permission.Contacts, on) { it.copy(contacts = on) } },
                    sub = stringResource(R.string.setup_contacts_sub),
                    lead = ALead.Tile(AkIcon.People),
                )
            }
            item {
                ASwitchRow(
                    title = stringResource(R.string.setup_calendar_row),
                    checked = settings.calendar,
                    onCheckedChange = { on -> toggle(Permission.Calendar, on) { it.copy(calendar = on) } },
                    sub = stringResource(R.string.setup_calendar_sub),
                    lead = ALead.Tile(AkIcon.Calendar),
                )
            }
        }
        Spacer(Modifier.height(8.dp))
        when (refused) {
            Permission.Contacts -> ABanner(
                title = stringResource(R.string.setup_contacts_refused),
                modifier = Modifier.padding(horizontal = 16.dp),
                tone = AkTone.Amber,
                action = ATextAction(stringResource(R.string.setup_people_open_settings)) { services.system.openSettings() },
            )
            Permission.Calendar -> ABanner(
                title = stringResource(R.string.setup_calendar_refused),
                modifier = Modifier.padding(horizontal = 16.dp),
                tone = AkTone.Amber,
                action = ATextAction(stringResource(R.string.setup_people_open_settings)) { services.system.openSettings() },
            )
            else -> Unit
        }
        SmallNote(stringResource(R.string.setup_people_note))
    }
}

/** DA-0206: Turn on Beebeeb in Files. The picture of Android's Files app is one image; nothing in it can be tapped. */
@Composable
internal fun FilesStep(
    services: Services,
    onNext: () -> Unit,
    onSkip: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var checked by remember { mutableStateOf(true) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val failed = stringResource(R.string.setup_files_failed)

    fun apply(turn: Boolean, then: () -> Unit = onNext) {
        scope.launch {
            busy = true
            error = null
            try {
                services.system.setFilesLocation(turn)
                then()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.setupMessage(failed)
            } finally {
                busy = false
            }
        }
    }

    SetupScaffold(
        step = 6,
        title = stringResource(R.string.setup_files_title),
        text = stringResource(R.string.setup_files_text),
        main = stringResource(R.string.setup_continue),
        onMain = { apply(checked) },
        mainBusy = busy,
        onNotNow = {
            if (services.system.filesLocation.value) apply(false) else onNext()
        },
        onSkip = {
            if (services.system.filesLocation.value) apply(false, onSkip) else onSkip()
        },
        error = error,
    ) {
        AGroup {
            item {
                ASwitchRow(
                    title = stringResource(R.string.setup_files_row),
                    checked = checked,
                    onCheckedChange = { checked = it },
                )
            }
        }
        Spacer(Modifier.height(16.dp))
        FilesPlacesPicture(Modifier.padding(horizontal = 16.dp))
        Spacer(Modifier.height(16.dp))
    }
}

/** The picture of the list of places in Android's Files app (SuPlaces): one image for TalkBack, nothing tappable. */
@Composable
private fun FilesPlacesPicture(modifier: Modifier = Modifier) {
    val description = stringResource(R.string.setup_files_picture)
    val context = LocalContext.current
    val phoneName = remember {
        Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME) ?: Build.MODEL
    }
    io.beebeeb.kit.ACard(
        modifier = modifier.semantics {
            contentDescription = description
            role = Role.Image
        },
    ) {
        androidx.compose.material3.Text(
            stringResource(R.string.setup_files_open_from),
            style = Ak.type.label,
            color = Ak.colors.sub,
            modifier = Modifier.padding(bottom = 4.dp),
        )
        PlaceRow(AkIcon.Download, stringResource(R.string.setup_files_downloads))
        PlaceRow(AkIcon.Phone, phoneName)
        PlaceRow(
            ALead.Custom {
                Image(
                    painter = painterResource(R.drawable.app_mark),
                    contentDescription = null,
                    modifier = Modifier.size(24.dp).clip(RoundedCornerShape(6.dp)),
                )
            },
            stringResource(R.string.setup_files_drive),
            on = true,
        )
    }
}

@Composable
private fun PlaceRow(icon: AkIcon, title: String, on: Boolean = false) {
    PlaceRow(ALead.Icon(icon), title, on)
}

@Composable
private fun PlaceRow(lead: ALead, title: String, on: Boolean = false) {
    ARow(
        title = title,
        lead = lead,
        selected = on,
    )
}

/** DA-0207: Stay informed. */
@Composable
internal fun NotificationsStep(
    services: Services,
    onNext: () -> Unit,
    onSkip: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val failed = stringResource(R.string.setup_notify_failed)
    val offFailed = stringResource(R.string.setup_notify_turn_off_failed)
    val runtimeAsk = Build.VERSION.SDK_INT >= 33

    fun allow() {
        scope.launch {
            busy = true
            error = null
            try {
                // Channels are made by the notification layer before Android's question; whichever answer, setup goes on.
                services.system.ask(Permission.Notifications)
                val current = services.settings.notifications.value
                services.settings.saveNotifications(current.copy(push = true))
                onNext()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.setupMessage(failed)
            } finally {
                busy = false
            }
        }
    }

    fun leaveOff(then: () -> Unit) {
        if (runtimeAsk) {
            then()
            return
        }
        scope.launch {
            busy = true
            error = null
            try {
                val current = services.settings.notifications.value
                services.settings.saveNotifications(current.copy(push = false))
                then()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.setupMessage(offFailed)
            } finally {
                busy = false
            }
        }
    }

    SetupScaffold(
        step = 7,
        icon = AkIcon.Bell,
        title = stringResource(R.string.setup_notify_title),
        text = stringResource(R.string.setup_notify_text),
        main = stringResource(R.string.setup_notify_allow),
        onMain = { allow() },
        mainBusy = busy,
        onNotNow = { leaveOff(onNext) },
        onSkip = { leaveOff(onSkip) },
        error = error,
    ) {}
}
