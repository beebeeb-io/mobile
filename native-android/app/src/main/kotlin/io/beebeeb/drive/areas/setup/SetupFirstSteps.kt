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
import io.beebeeb.account.AccountPage
import io.beebeeb.account.LockAfter
import io.beebeeb.account.LockMethod
import io.beebeeb.account.LockResult
import io.beebeeb.account.backend.AccountKitError
import io.beebeeb.account.backend.Codes
import io.beebeeb.drive.DriveApp
import io.beebeeb.drive.R
import io.beebeeb.drive.core.BackupSettings
import io.beebeeb.drive.core.Permission
import io.beebeeb.drive.core.Route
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
    router: Router,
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
                // The account package's passkeys page adds one through Android's sheet after the account password.
                router.push(Route.Account(AccountPage.Passkeys))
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
                // One prompt turns the lock on; when the delay differs, a second one sets it (AppLock.setAfter is the public one).
                val turned = lock.turnOn(activity)
                when (turned) {
                    LockResult.Confirmed -> {
                        if (lock.settings.value.after != after) lock.setAfter(activity, after)
                        val set = lock.settings.value
                        runCatching { services.settings.setLockOn(set.on) }
                        runCatching { services.settings.setLockDelay(set.after.delay.inWholeSeconds.toInt()) }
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
