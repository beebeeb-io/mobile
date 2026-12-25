package io.beebeeb.drive.areas.backup

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import io.beebeeb.account.AccountClient
import io.beebeeb.drive.R
import io.beebeeb.drive.core.BackupDevice
import io.beebeeb.drive.core.FileID
import io.beebeeb.drive.core.PhotoSource
import io.beebeeb.drive.core.Router
import io.beebeeb.drive.core.Services
import io.beebeeb.drive.kit.StateButton
import io.beebeeb.drive.kit.StateButtonStyle
import io.beebeeb.drive.kit.StatePage
import io.beebeeb.drive.kit.words
import io.beebeeb.kit.AGroup
import io.beebeeb.kit.ABar
import io.beebeeb.kit.ARow
import io.beebeeb.kit.AScreen
import io.beebeeb.kit.ASkeleton
import io.beebeeb.kit.AkIcon
import io.beebeeb.kit.LocalAScreenEnd
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import androidx.compose.ui.unit.dp

/** DA-0739: one other device's backup, with the way into its folder and its removal. */
@Composable
fun DeviceBackupScreen(
    id: FileID,
    services: Services,
    router: Router,
    account: AccountClient? = null,
) {
    val scope = rememberCoroutineScope()
    var device by remember(id) { mutableStateOf<BackupDevice?>(null) }
    var loading by remember(id) { mutableStateOf(true) }
    var missing by remember(id) { mutableStateOf(false) }
    var attempt by remember(id) { mutableIntStateOf(0) }
    var openFiles by remember(id) { mutableStateOf(false) }
    var confirming by remember(id) { mutableStateOf(false) }
    var busy by remember(id) { mutableStateOf(false) }
    var wrong by remember(id) { mutableStateOf(false) }
    var dialogError by remember(id) { mutableStateOf<String?>(null) }

    val couldNotLoad = stringResource(R.string.kit_could_not_load)
    val kitTry = stringResource(R.string.kit_try_again)
    val notThere = stringResource(R.string.backup_delete_not_there)
    val moved = stringResource(R.string.actions_moved_trash)
    val restored = stringResource(R.string.actions_restored)
    val couldNotRestore = stringResource(R.string.actions_could_not_restore)
    val errorDelete = stringResource(R.string.backup_error_delete)
    val deleteTitle = stringResource(R.string.backup_delete_title)
    val deleteButton = stringResource(R.string.backup_delete_button)

    LaunchedEffect(id, attempt) {
        loading = true
        missing = false
        try {
            val list = services.backup.devices()
            device = list.firstOrNull { it.id == id }
            if (device == null) missing = true
        } catch (c: CancellationException) {
            throw c
        } catch (_: Throwable) {
            missing = true
        } finally {
            loading = false
        }
    }

    val now = device
    if (openFiles && now != null) {
        BackupFolderScreen(
            folder = now.id,
            title = now.name,
            mail = false,
            device = now,
            services = services,
            router = router,
            account = account,
            onOpenSettings = {},
            onExit = {
                openFiles = false
                attempt++
            },
        )
        return
    }

    AScreen(
        bar = { ABar(title = now?.name ?: "", onBack = { router.dismiss() }) },
        scroll = null,
    ) {
        when {
            loading && now == null -> ASkeleton(rows = 5, modifier = Modifier.padding(top = 16.dp))
            missing || now == null -> StatePage(
                icon = AkIcon.Warn,
                title = if (missing) notThere else couldNotLoad,
                modifier = Modifier.fillMaxSize(),
                actions = {
                    StateButton(title = kitTry, style = StateButtonStyle.Amber, onClick = { attempt++ })
                },
            )
            else -> LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(bottom = LocalAScreenEnd.current),
            ) {
                item(key = "facts") {
                    AGroup(first = true) {
                        item {
                            ARow(
                                title = stringResource(R.string.backup_backed_up_row),
                                sub = deviceSummary(now) ?: stringResource(R.string.backup_never),
                            )
                        }
                        item {
                            ARow(
                                title = stringResource(R.string.backup_last_backup_row),
                                sub = backupDayText(now.lastBackup) ?: stringResource(R.string.backup_never),
                            )
                        }
                        item {
                            ARow(
                                title = stringResource(R.string.backup_status_row),
                                sub = when (now.signedIn) {
                                    true -> stringResource(R.string.backup_status_signed_in)
                                    false -> stringResource(R.string.backup_not_signed_in)
                                    null -> stringResource(R.string.backup_status_unknown)
                                },
                            )
                        }
                    }
                }
                item(key = "see") {
                    AGroup(title = stringResource(R.string.backup_see_it)) {
                        if (now.kind != BackupDevice.Kind.Computer) {
                            item {
                                ARow(
                                    title = stringResource(R.string.backup_open_in_photos),
                                    onClick = { router.openPhotos(PhotoSource.Folder(now.id)) },
                                )
                            }
                        }
                        item {
                            ARow(
                                title = stringResource(R.string.backup_open_in_files),
                                onClick = { openFiles = true },
                            )
                        }
                    }
                }
                item(key = "remove") {
                    val again = againSentence(now)
                    val footer = listOfNotNull(
                        stringResource(R.string.backup_remove_footer),
                        again,
                    ).joinToString(" ")
                    AGroup(
                        title = stringResource(R.string.backup_remove),
                        footer = footer,
                    ) {
                        item {
                            ARow(
                                title = stringResource(R.string.backup_delete_row),
                                danger = true,
                                onClick = {
                                    wrong = false
                                    dialogError = null
                                    confirming = true
                                },
                            )
                        }
                    }
                }
            }
        }
    }

    if (confirming && now != null) {
        val words = deviceDeleteWords(now)
        ConfirmGate(
            account = account,
            confirmTitle = stringResource(R.string.backup_confirm_delete),
            dialogTitle = deleteTitle,
            first = words.first,
            rest = words.rest,
            actionLabel = deleteButton,
            busy = busy,
            wrong = wrong,
            error = dialogError,
            onDismiss = {
                if (!busy) {
                    confirming = false
                    wrong = false
                    dialogError = null
                }
            },
            onConfirm = { token ->
                if (busy) return@ConfirmGate
                busy = true
                wrong = false
                dialogError = null
                val target = now
                scope.launch {
                    try {
                        services.files.trash(listOf(target.id), token)
                        busy = false
                        confirming = false
                        toastTrashed(services, router, scope, listOf(target.id), moved, restored, couldNotRestore)
                        router.dismiss()
                    } catch (c: CancellationException) {
                        throw c
                    } catch (e: Throwable) {
                        busy = false
                        if (isCodeWrong(e)) wrong = true else dialogError = e.words ?: errorDelete
                    }
                }
            },
        )
    }
}
