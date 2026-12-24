package io.beebeeb.drive.areas.backup

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Text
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.beebeeb.account.AccountClient
import io.beebeeb.drive.R
import io.beebeeb.drive.core.MailBackup
import io.beebeeb.drive.core.Router
import io.beebeeb.drive.core.Services
import io.beebeeb.drive.kit.StateButton
import io.beebeeb.drive.kit.StateButtonStyle
import io.beebeeb.drive.kit.StatePage
import io.beebeeb.drive.kit.formatSize
import io.beebeeb.drive.kit.words
import io.beebeeb.kit.ADialog
import io.beebeeb.kit.ADialogAction
import io.beebeeb.kit.AGroup
import io.beebeeb.kit.AHero
import io.beebeeb.kit.ABar
import io.beebeeb.kit.ARow
import io.beebeeb.kit.AScreen
import io.beebeeb.kit.ASkeleton
import io.beebeeb.kit.ATile
import io.beebeeb.kit.Ak
import io.beebeeb.kit.AkIcon
import io.beebeeb.kit.AkTone
import io.beebeeb.kit.LocalAScreenEnd
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** DA-0740 and DA-0740b: Mail Backup's settings: on, off, turning off and keeping its files. */
@Composable
fun MailBackupScreen(
    services: Services,
    router: Router,
    account: AccountClient? = null,
) {
    val scope = rememberCoroutineScope()
    var mail by remember { mutableStateOf<MailBackup?>(null) }
    var loading by remember { mutableStateOf(true) }
    var failed by remember { mutableStateOf(false) }
    var attempt by remember { mutableIntStateOf(0) }
    var openFolder by remember { mutableStateOf(false) }
    var confirming by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var wrong by remember { mutableStateOf(false) }
    var dialogError by remember { mutableStateOf<String?>(null) }
    var keep by remember { mutableStateOf(false) }
    var trashing by remember { mutableStateOf(false) }

    val couldNotLoad = stringResource(R.string.kit_could_not_load)
    val kitTry = stringResource(R.string.kit_try_again)
    val moved = stringResource(R.string.actions_moved_trash)
    val restored = stringResource(R.string.actions_restored)
    val couldNotRestore = stringResource(R.string.actions_could_not_restore)
    val errorTurnOff = stringResource(R.string.backup_error_turn_off)
    val errorMove = stringResource(R.string.backup_error_move_files)
    val turnOffTitle = stringResource(R.string.backup_turn_off_title)

    LaunchedEffect(attempt) {
        loading = mail == null
        failed = false
        try {
            mail = services.backup.mailBackup()
        } catch (c: CancellationException) {
            throw c
        } catch (_: Throwable) {
            failed = true
        } finally {
            loading = false
        }
    }
    LaunchedEffect(Unit) {
        while (true) {
            delay(10_000)
            try {
                val fresh = services.backup.mailBackup()
                if (fresh != null) mail = fresh
            } catch (c: CancellationException) {
                throw c
            } catch (_: Throwable) {
                // Next round tries again.
            }
        }
    }

    val now = mail
    if (openFolder && now?.folder != null) {
        BackupFolderScreen(
            folder = now.folder,
            title = stringResource(R.string.backup_mail_title),
            mail = true,
            device = null,
            services = services,
            router = router,
            account = account,
            onOpenSettings = { openFolder = false },
            onExit = {
                openFolder = false
                attempt++
            },
        )
        return
    }

    AScreen(
        bar = { ABar(title = stringResource(R.string.backup_mail_title), onBack = { router.dismiss() }) },
        scroll = null,
    ) {
        when {
            loading && now == null -> ASkeleton(rows = 4, modifier = Modifier.padding(top = 16.dp))
            failed && now == null -> StatePage(
                icon = AkIcon.Warn,
                title = couldNotLoad,
                modifier = Modifier.fillMaxSize(),
                actions = {
                    StateButton(title = kitTry, style = StateButtonStyle.Amber, onClick = { attempt++ })
                },
            )
            now == null -> StatePage(
                icon = AkIcon.Mail,
                title = stringResource(R.string.backup_mail_off_title),
                modifier = Modifier.fillMaxSize(),
                text = stringResource(R.string.backup_mail_off_footer),
            )
            else -> LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(bottom = LocalAScreenEnd.current),
            ) {
                item(key = "hero") {
                    AHero(
                        title = if (now.on) {
                            stringResource(R.string.backup_mail_on_title)
                        } else {
                            stringResource(R.string.backup_mail_off_title)
                        },
                        text = if (now.on) {
                            stringResource(R.string.backup_mail_on_sub)
                        } else {
                            stringResource(R.string.backup_mail_off_sub)
                        },
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                        lead = { ATile(icon = AkIcon.Mail, tone = AkTone.Neutral, size = 40.dp) },
                    )
                }
                if (now.on) {
                    item(key = "facts") {
                        AGroup(first = true) {
                            item {
                                ARow(
                                    title = stringResource(R.string.backup_used),
                                    sub = formatSize(now.bytes),
                                )
                            }
                            item {
                                ARow(
                                    title = stringResource(R.string.backup_last_backup_row),
                                    sub = backupDateTime(now.lastBackup) ?: stringResource(R.string.backup_never),
                                )
                            }
                        }
                    }
                    if (now.folder != null) {
                        item(key = "open") {
                            AGroup {
                                item {
                                    ARow(
                                        title = stringResource(R.string.backup_open_folder),
                                        onClick = { openFolder = true },
                                    )
                                }
                            }
                        }
                    }
                    item(key = "off") {
                        AGroup(
                            title = stringResource(R.string.backup_turn_off_group),
                            footer = stringResource(R.string.backup_turn_off_footer),
                        ) {
                            item {
                                ARow(
                                    title = stringResource(R.string.backup_turn_off_row),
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
                } else {
                    if (now.folder != null) {
                        item(key = "kept") {
                            AGroup(first = true) {
                                item {
                                    ARow(
                                        title = stringResource(R.string.backup_kept_folder),
                                        sub = stringResource(R.string.backup_kept_readonly, formatSize(now.bytes)),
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
                                        title = stringResource(R.string.backup_open_folder),
                                        onClick = { openFolder = true },
                                    )
                                }
                            }
                        }
                    }
                    item(key = "how") {
                        AGroup(footer = stringResource(R.string.backup_mail_off_footer)) {
                            item {}
                        }
                    }
                }
            }
        }
    }

    if (confirming && now != null) {
        ConfirmGate(
            account = account,
            confirmTitle = stringResource(R.string.backup_confirm_turn_off),
            dialogTitle = turnOffTitle,
            first = stringResource(R.string.backup_turn_off_first),
            rest = stringResource(R.string.backup_turn_off_rest),
            actionLabel = stringResource(R.string.backup_turn_off_button),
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
            onConfirm = {
                if (busy) return@ConfirmGate
                busy = true
                wrong = false
                dialogError = null
                val before = mail
                scope.launch {
                    try {
                        services.backup.turnOffMailBackup(false)
                        val fresh = try {
                            services.backup.mailBackup()
                        } catch (c: CancellationException) {
                            throw c
                        } catch (_: Throwable) {
                            before?.copy(on = false)
                        }
                        mail = fresh ?: before?.copy(on = false)
                        busy = false
                        confirming = false
                        if (before?.folder != null) keep = true
                    } catch (c: CancellationException) {
                        throw c
                    } catch (e: Throwable) {
                        busy = false
                        if (isCodeWrong(e)) wrong = true else dialogError = e.words ?: errorTurnOff
                    }
                }
            },
        )
    }

    if (keep && now != null) {
        ADialog(
            icon = AkIcon.Mail,
            title = stringResource(R.string.backup_keep_title),
            onDismiss = { if (!trashing) keep = false },
            actions = listOf(
                ADialogAction(
                    label = stringResource(R.string.backup_keep_move),
                    enabled = !trashing,
                    busy = trashing,
                    onClick = {
                        if (trashing) return@ADialogAction
                        trashing = true
                        val folder = mail?.folder
                        scope.launch {
                            try {
                                services.backup.turnOffMailBackup(true)
                                val fresh = try {
                                    services.backup.mailBackup()
                                } catch (c: CancellationException) {
                                    throw c
                                } catch (_: Throwable) {
                                    mail?.copy(folder = null, bytes = 0)
                                }
                                mail = fresh ?: mail?.copy(folder = null, bytes = 0)
                                trashing = false
                                keep = false
                                if (folder != null) {
                                    toastTrashed(services, router, scope, listOf(folder), moved, restored, couldNotRestore)
                                }
                            } catch (c: CancellationException) {
                                throw c
                            } catch (e: Throwable) {
                                trashing = false
                                router.toast(e.words ?: errorMove)
                            }
                        }
                    },
                ),
                ADialogAction(
                    label = stringResource(R.string.backup_keep_keep),
                    enabled = !trashing,
                    onClick = { keep = false },
                ),
            ),
        ) {
            Text(
                text = stringResource(R.string.backup_keep_first, formatSize(now.bytes)),
                style = Ak.type.body.copy(fontWeight = FontWeight.SemiBold),
                color = Ak.colors.ink,
            )
            Text(
                text = stringResource(R.string.backup_keep_rest),
                modifier = Modifier.padding(top = 8.dp),
                style = Ak.type.sub,
                color = Ak.colors.sub,
            )
        }
    }
}
