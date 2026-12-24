package io.beebeeb.drive.areas.setup

import android.content.Context
import android.os.Build
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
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

/** The account client, through the app that holds it (the kit part reads the same one). */
internal fun accountOf(context: Context): AccountClient? =
    (context.applicationContext as? DriveApp)?.account

/** DA-0201: Add a passkey. */
@Composable
internal fun PasskeyStep(
    onNext: () -> Unit,
    onSkip: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val failed = stringResource(R.string.setup_failed)

    fun addPasskey() {
        scope.launch {
            busy = true
            error = null
            try {
                val account = accountOf(context)
                val activity = context.findActivity()
                if (account == null || activity == null) {
                    error = failed
                    return@launch
                }
                // Assumed public API of the account package: opens Android's passkey sheet and adds it to this account.
                account.addPasskey(activity)
                SetupMemory.savePasskeyAdded(context)
                onNext()
            } catch (e: CancellationException) {
                throw e
            } catch (e: AccountKitError) {
                if (e.code != Codes.CANCELLED) error = failed
            } catch (e: Exception) {
                error = e.setupMessage(failed)
            } finally {
                busy = false
            }
        }
    }

    SetupScaffold(
        step = 1,
        icon = AkIcon.Key,
        title = stringResource(R.string.setup_passkey_title),
        text = stringResource(R.string.setup_passkey_text),
        main = stringResource(R.string.setup_passkey_add),
        onMain = { addPasskey() },
        mainBusy = busy,
        onNotNow = onNext,
        onSkip = onSkip,
        error = error,
    ) {
        AGroup {
            item {
                ARow(
                    title = stringResource(R.string.setup_passkey_saved),
                    wrap = true,
                    sub = stringResource(R.string.setup_passkey_saved_sub),
                )
            }
            item {
                ARow(
                    title = stringResource(R.string.setup_passkey_private),
                    wrap = true,
                    sub = stringResource(R.string.setup_passkey_private_sub),
                )
            }
        }
    }
}

/** DA-0202: App lock. A phone without a screen lock has nothing to lock with: the step is left out. */
@Composable
internal fun LockStep(
    services: Services,
    onNext: () -> Unit,
    onSkip: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val account = remember { accountOf(context) }
    val canLock = remember {
        services.settings.canLock.value && (account?.lock?.method ?: LockMethod.FingerprintOrFace) != LockMethod.None
    }
    if (!canLock) {
        LaunchedEffect(Unit) { onNext() }
        return
    }
    val currentAfter = account?.lock?.settings?.value?.after ?: LockAfter.FiveMinutes
    var lockOn by remember { mutableStateOf(true) }
    val times = listOf(
        LockAfter.Immediately to stringResource(R.string.setup_lock_immediately),
        LockAfter.FiveMinutes to stringResource(R.string.setup_lock_5),
        LockAfter.HalfHour to stringResource(R.string.setup_lock_30),
        LockAfter.Hour to stringResource(R.string.setup_lock_60),
    )
    var afterIndex by remember {
        mutableStateOf(times.indexOfFirst { it.first == currentAfter }.takeIf { it >= 0 } ?: 1)
    }
    val after = times.getOrElse(afterIndex) { LockAfter.FiveMinutes to "" }.first
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val failed = stringResource(R.string.setup_failed)

    fun save() {
        if (!lockOn) {
            onNext()
            return
        }
        scope.launch {
            busy = true
            error = null
            try {
                val activity = context.findActivity() as? FragmentActivity
                val lock = account?.lock
                if (lock == null || activity == null) {
                    error = failed
                    return@launch
                }
                // Assumed public API of the account package: one prompt turns the lock on with the chosen delay.
                when (lock.turnOn(activity, after)) {
                    LockResult.Confirmed -> {
                        runCatching { services.settings.setLockOn(true) }
                        runCatching { services.settings.setLockDelay(after.delay.inWholeSeconds.toInt()) }
                        onNext()
                    }
                    LockResult.Cancelled, LockResult.Failed -> Unit
                    LockResult.Unavailable -> onNext()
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
        step = 2,
        icon = AkIcon.Lock,
        title = stringResource(R.string.setup_lock_title),
        text = stringResource(R.string.setup_lock_text),
        main = stringResource(R.string.setup_continue),
        onMain = { save() },
        mainBusy = busy,
        onNotNow = onNext,
        onSkip = onSkip,
        error = error,
    ) {
        AGroup {
            item {
                ASwitchRow(
                    title = stringResource(R.string.setup_lock_row),
                    checked = lockOn,
                    onCheckedChange = { lockOn = it },
                    sub = stringResource(R.string.setup_lock_row_sub),
                )
            }
        }
        Spacer(Modifier.height(16.dp))
        if (lockOn) {
            SetupPick(
                label = stringResource(R.string.setup_lock_after),
                items = times.map { it.second },
                selected = afterIndex,
                onSelect = { afterIndex = it },
            )
        }
        SmallNote(stringResource(R.string.setup_lock_note))
    }
}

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
        PlaceRow(AkIcon.Phone, stringResource(R.string.setup_files_phone))
        PlaceRow(AkIcon.Folder, stringResource(R.string.setup_files_drive), on = true)
    }
}

@Composable
private fun PlaceRow(icon: AkIcon, title: String, on: Boolean = false) {
    ARow(
        title = title,
        lead = ALead.Icon(icon),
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
