package io.beebeeb.drive.areas.setup

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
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
import androidx.compose.ui.unit.dp
import io.beebeeb.account.AccountPage
import io.beebeeb.account.LockMethod
import io.beebeeb.drive.R
import io.beebeeb.drive.core.Permission
import io.beebeeb.drive.core.Route
import io.beebeeb.drive.core.Router
import io.beebeeb.drive.core.Services
import io.beebeeb.drive.core.SettingsPage
import io.beebeeb.kit.AGroup
import io.beebeeb.kit.ARow
import kotlinx.coroutines.launch

/** DA-0201 to DA-0208: first-time setup. Every step is a destination of its own and comes back where it was left. */
@Composable
internal fun FirstRunScreen(services: Services, router: Router) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val account = remember { accountOf(context) }
    val canLock = remember {
        services.settings.canLock.value && (account?.lock?.method ?: LockMethod.FingerprintOrFace) != LockMethod.None
    }
    var stage by remember { mutableStateOf(SetupMemory.stage(context) ?: SetupStage.Passkey) }

    fun go(next: SetupStage) {
        SetupMemory.saveStage(context, next)
        stage = next
    }

    fun nextOf(current: SetupStage): SetupStage = when (current) {
        SetupStage.Passkey -> if (canLock) SetupStage.Lock else SetupStage.Photos
        SetupStage.Lock -> SetupStage.Photos
        SetupStage.Photos, SetupStage.PhotoAccessOff -> SetupStage.Previews
        SetupStage.Previews -> SetupStage.People
        SetupStage.People -> SetupStage.Files
        SetupStage.Files -> SetupStage.Notifications
        SetupStage.Notifications -> SetupStage.Summary
        SetupStage.Summary -> SetupStage.Summary
    }

    fun previousOf(current: SetupStage): SetupStage = when (current) {
        SetupStage.Passkey -> SetupStage.Passkey
        SetupStage.Lock -> SetupStage.Passkey
        SetupStage.Photos -> if (canLock) SetupStage.Lock else SetupStage.Passkey
        SetupStage.PhotoAccessOff -> SetupStage.Photos
        SetupStage.Previews -> SetupStage.Photos
        SetupStage.People -> SetupStage.Previews
        SetupStage.Files -> SetupStage.People
        SetupStage.Notifications -> SetupStage.Files
        SetupStage.Summary -> SetupStage.Notifications
    }

    fun skipToSummary() = go(SetupStage.Summary)

    suspend fun completeSetup() {
        val current = services.settings.firstRun.value
        services.settings.setFirstRun(doneSetup(services, current))
    }

    BackHandler(enabled = true) {
        when (stage) {
            SetupStage.Passkey -> context.findActivity()?.finish()
            SetupStage.Summary -> scope.launch {
                try {
                    completeSetup()
                    SetupMemory.clear(context)
                    SetupMemory.saveGuidePending(context)
                    context.findActivity()?.finish()
                } catch (_: Exception) {
                    // Setup stays on the summary; the person can tap Open my Beebeeb to try again.
                }
            }
            else -> go(previousOf(stage))
        }
    }

    when (stage) {
        SetupStage.Passkey -> PasskeyStep(
            router = router,
            onNext = { go(nextOf(SetupStage.Passkey)) },
            onSkip = { skipToSummary() },
        )
        SetupStage.Lock -> LockStep(
            services = services,
            onNext = { go(SetupStage.Photos) },
            onSkip = { skipToSummary() },
        )
        SetupStage.Photos -> PhotosStep(
            services = services,
            onNext = { go(SetupStage.Previews) },
            onPhotoAccessOff = { go(SetupStage.PhotoAccessOff) },
            onSkip = { skipToSummary() },
        )
        SetupStage.PhotoAccessOff -> PhotoAccessOffStep(
            services = services,
            onNext = { go(SetupStage.Previews) },
            onNotNow = { go(SetupStage.Previews) },
            onSkip = { skipToSummary() },
        )
        SetupStage.Previews -> PreviewsStep(
            services = services,
            router = router,
            onNext = { go(SetupStage.People) },
            onSkip = { skipToSummary() },
        )
        SetupStage.People -> PeopleStep(
            services = services,
            onNext = { go(SetupStage.Files) },
            onSkip = { skipToSummary() },
        )
        SetupStage.Files -> FilesStep(
            services = services,
            onNext = { go(SetupStage.Notifications) },
            onSkip = { skipToSummary() },
        )
        SetupStage.Notifications -> NotificationsStep(
            services = services,
            onNext = { go(SetupStage.Summary) },
            onSkip = { skipToSummary() },
        )
        SetupStage.Summary -> SummaryStep(
            services = services,
            router = router,
            onOpen = {
                completeSetup()
                SetupMemory.clear(context)
                router.startGuide()
            },
        )
    }
}

/** DA-0208: You're set up. */
@Composable
private fun SummaryStep(
    services: Services,
    router: Router,
    onOpen: suspend () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val lockOn by services.settings.lockOn.collectAsState()
    val backup by services.backup.settings.collectAsState()
    val filesOn by services.system.filesLocation.collectAsState()
    val notifications by services.settings.notifications.collectAsState()
    val canHeic = remember { canMakeHeic() }
    val previews = remember { SetupMemory.previews(context, canHeic) }
    val passkeyAdded = remember { SetupMemory.passkeyAdded(context) }
    val failed = stringResource(R.string.setup_summary_failed)
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var notificationsOn by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        notificationsOn = try {
            services.system.permission(Permission.Notifications).allows && notifications.push
        } catch (_: Exception) {
            false
        }
    }

    val on = stringResource(R.string.setup_summary_on)
    val off = stringResource(R.string.setup_summary_off)
    val added = stringResource(R.string.setup_summary_added)
    val notAdded = stringResource(R.string.setup_summary_not_added)
    val previewValue = stringResource(R.string.setup_summary_preview_value)
    val photoValue = if (backup.wifiOnly) stringResource(R.string.setup_summary_photos_wifi) else on

    SetupScaffold(
        step = 8,
        title = stringResource(R.string.setup_done_title),
        text = stringResource(R.string.setup_done_text),
        main = stringResource(R.string.setup_done_open),
        onMain = {
            scope.launch {
                busy = true
                error = null
                try {
                    onOpen()
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    error = e.setupMessage(failed)
                } finally {
                    busy = false
                }
            }
        },
        mainBusy = busy,
        onNotNow = null,
        onSkip = null,
        error = error,
    ) {
        AGroup {
            item {
                ARow(
                    title = stringResource(R.string.setup_summary_passkey),
                    value = if (passkeyAdded) added else notAdded,
                    onClick = { router.push(Route.Account(AccountPage.Passkeys)) },
                )
            }
            item {
                ARow(
                    title = stringResource(R.string.setup_summary_lock),
                    value = if (lockOn) on else off,
                    onClick = { router.push(Route.Account(AccountPage.AppLock)) },
                )
            }
            item {
                ARow(
                    title = stringResource(R.string.setup_summary_photos),
                    value = if (backup.photos) photoValue else off,
                    onClick = { router.push(Route.Backups) },
                )
            }
            item {
                ARow(
                    title = stringResource(R.string.setup_summary_previews),
                    value = previewValue.format(
                        previewSizeName(previews.pixels),
                        previewFormatName(previews.format),
                    ),
                    onClick = { router.push(Route.PhotoPreviews) },
                )
            }
            item {
                ARow(
                    title = stringResource(R.string.setup_summary_contacts),
                    value = if (backup.contacts) on else off,
                    onClick = { router.push(Route.Backups) },
                )
            }
            item {
                ARow(
                    title = stringResource(R.string.setup_summary_calendar),
                    value = if (backup.calendar) on else off,
                    onClick = { router.push(Route.Backups) },
                )
            }
            item {
                ARow(
                    title = stringResource(R.string.setup_summary_files),
                    value = if (filesOn) on else off,
                    onClick = { router.push(Route.FilesApp) },
                )
            }
            item {
                ARow(
                    title = stringResource(R.string.setup_summary_notifications),
                    value = if (notificationsOn) on else off,
                    onClick = { router.push(Route.SettingsPage(SettingsPage.Notifications)) },
                )
            }
        }
        Spacer(Modifier.height(8.dp))
        SmallNote(stringResource(R.string.setup_done_note))
    }
}
