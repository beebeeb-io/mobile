package io.beebeeb.drive.kit

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import io.beebeeb.drive.DriveApp
import io.beebeeb.drive.R
import io.beebeeb.drive.core.AppTab
import io.beebeeb.drive.core.FileID
import io.beebeeb.drive.core.FileItem
import io.beebeeb.drive.core.OfflineState
import io.beebeeb.drive.core.Route
import io.beebeeb.drive.core.Router
import io.beebeeb.drive.core.Services
import io.beebeeb.drive.core.TransfersService
import io.beebeeb.kit.ADialog
import io.beebeeb.kit.ADialogAction
import io.beebeeb.kit.AField
import io.beebeeb.kit.AList
import io.beebeeb.kit.ALead
import io.beebeeb.kit.ANote
import io.beebeeb.kit.ARow
import io.beebeeb.kit.ASheet
import io.beebeeb.kit.AkIcon
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import uniffi.beebeeb_uniffi.backupCheckAppMutation

/** What core's backup rules said about a change. */
internal sealed interface CoreAnswer {
    data object NotProtected : CoreAnswer
    data object Allowed : CoreAnswer
    data class Refused(val words: String) : CoreAnswer
    data object Failed : CoreAnswer
}

/** Where [item] stands for core's backup rules, or null when it stands outside Backups. */
internal fun backupPosition(item: FileItem): String? = when {
    item.isBackupsRoot -> "root"
    item.managedBy != null -> "outside"
    item.fromBackup || item.readOnly -> "inside"
    else -> null
}

/** Core's words for refusing [mutation] on [item], or [CoreAnswer.NotProtected] outside Backups. */
internal fun coreRefusal(item: FileItem, mutation: String): CoreAnswer {
    val position = backupPosition(item) ?: return CoreAnswer.NotProtected
    return try {
        val words = backupCheckAppMutation(position, mutation)
        if (words == null) CoreAnswer.Allowed else CoreAnswer.Refused(words)
    } catch (e: Exception) {
        CoreAnswer.Failed
    }
}

/**
 * The words for a change refused in Backups or a service's folder, or null when it may go ahead.
 * A service's folder always names the protected message; Backups takes core's words.
 */
internal fun mutationWords(item: FileItem, mutation: String, protected: String): String? {
    if (item.managedBy != null) return protected
    return when (val answer = coreRefusal(item, mutation)) {
        CoreAnswer.NotProtected -> if (item.readOnly) protected else null
        CoreAnswer.Allowed, CoreAnswer.Failed -> null
        is CoreAnswer.Refused -> answer.words
    }
}

/** True when a refusal names the protected folder dialog rather than a message from core. */
internal fun protectedDialog(item: FileItem): Boolean =
    item.managedBy != null || (item.readOnly && backupPosition(item) == null)

private sealed interface ActionStep {
    data object Sheet : ActionStep
    data object Rename : ActionStep
    data object Move : ActionStep
    data class Refused(val text: String) : ActionStep
}

/**
 * DA-0402: the sheet of what you can do with a file or folder. It closes first; then the chosen screen, dialog or
 * message comes. Backups and a service's folder show core's words instead of acting. A job runs in [scope].
 */
@Composable
fun FileActionsSheet(
    item: FileItem,
    services: Services,
    router: Router,
    onDismiss: () -> Unit,
    scope: CoroutineScope = (LocalContext.current.applicationContext as DriveApp).scope,
    sub: String? = null,
    onOpen: (() -> Unit)? = null,
    onOpenSettings: (() -> Unit)? = null,
    onShare: (() -> Unit)? = null,
) {
    val files = services.files
    val context = LocalContext.current
    val subtitle = sub ?: item.meta()
    var step by remember(item.id) { mutableStateOf<ActionStep>(ActionStep.Sheet) }

    val movedToTrash = stringResource(R.string.actions_moved_trash)
    val restored = stringResource(R.string.actions_restored)
    val couldNotTrash = stringResource(R.string.actions_could_not_trash)
    val couldNotRestore = stringResource(R.string.actions_could_not_restore)
    val duplicated = stringResource(R.string.actions_duplicated)
    val couldNotCopy = stringResource(R.string.actions_could_not_copy)
    val couldNotKeep = stringResource(R.string.actions_could_not_keep)
    val couldNotOpen = stringResource(R.string.actions_could_not_open)
    val keeping = stringResource(R.string.actions_keeping)
    val removedPhone = stringResource(R.string.actions_removed_phone)
    val couldNotMove = stringResource(R.string.actions_could_not_move)

    fun protectedWords(): String {
        val word = if (item.managedBy == "mail_backup") R.string.actions_protected_mail else R.string.actions_protected_service
        return context.getString(R.string.actions_protected_text, context.getString(word))
    }
    fun refusal(mutation: String): String? = mutationWords(item, mutation, protectedWords())

    // Refused: a service's folder shows the protected dialog, Backups a message; nothing changes either way.
    fun refuse(text: String) {
        if (protectedDialog(item)) step = ActionStep.Refused(text) else {
            onDismiss()
            router.toast(text)
        }
    }

    fun act(fail: String, work: suspend () -> Unit) {
        onDismiss()
        scope.launch(Dispatchers.Main) {
            try {
                work()
            } catch (c: CancellationException) {
                throw c
            } catch (e: Exception) {
                router.toast(e.words ?: fail)
            }
        }
    }

    val onPhone = item.offline is OfflineState.Ready ||
        item.offline is OfflineState.Loading || item.offline is OfflineState.Queued

    when (val shown = step) {
        ActionStep.Sheet -> ASheet(
            onDismiss = onDismiss,
            title = item.name,
            sub = subtitle,
            lead = ALead.Tile(item.symbol),
        ) {
            AList {
                item {
                    ARow(title = stringResource(R.string.actions_open), lead = ALead.Icon(AkIcon.File), onClick = {
                        when {
                            item.isBackupsRoot -> act(couldNotOpen) {
                                if (item.locked && !files.unlock(item.id)) return@act
                                router.push(Route.Backups)
                            }
                            onOpen != null -> { onDismiss(); onOpen() }
                            item.isFolder -> { onDismiss(); router.push(Route.Folder(item.id)) }
                            else -> { onDismiss(); router.present(opening(item)) }
                        }
                    })
                }
                item {
                    ARow(title = stringResource(R.string.actions_share), lead = ALead.Icon(AkIcon.Share), onClick = {
                        onDismiss()
                        if (onShare != null) onShare() else router.present(Route.Share(item.id))
                    })
                }
                item {
                    ARow(
                        title = stringResource(if (onPhone) R.string.actions_remove_offline else R.string.actions_offline),
                        lead = ALead.Icon(AkIcon.DownloadCircle),
                        onClick = {
                            val keep = !onPhone
                            act(couldNotKeep) {
                                files.setOffline(item.id, keep)
                                router.toast(if (keep) keeping else removedPhone)
                            }
                        },
                    )
                }
                item {
                    ARow(title = stringResource(R.string.actions_details), lead = ALead.Icon(AkIcon.Info), onClick = {
                        onDismiss()
                        router.present(Route.Details(item.id))
                    })
                }
                item {
                    ARow(title = stringResource(R.string.actions_rename), lead = ALead.Icon(AkIcon.Edit), onClick = {
                        val words = refusal("rename")
                        if (words != null) refuse(words) else step = ActionStep.Rename
                    })
                }
                item {
                    ARow(title = stringResource(R.string.actions_move), lead = ALead.Icon(AkIcon.Move), onClick = {
                        val words = refusal("move")
                        if (words != null) refuse(words) else step = ActionStep.Move
                    })
                }
                item {
                    ARow(title = stringResource(R.string.actions_duplicate), lead = ALead.Icon(AkIcon.Copy), onClick = {
                        val words = refusal("create")
                        if (words != null) {
                            refuse(words)
                        } else {
                            act(couldNotCopy) {
                                files.duplicate(item.id)
                                router.toast(duplicated)
                            }
                        }
                    })
                }
                item {
                    ARow(
                        title = stringResource(R.string.actions_trash),
                        lead = ALead.Icon(AkIcon.Trash),
                        danger = true,
                        onClick = {
                            val words = refusal("trash")
                            if (words != null) {
                                refuse(words)
                            } else {
                                act(couldNotTrash) {
                                    files.trash(listOf(item.id))
                                    router.toast(movedToTrash, undo = {
                                        scope.launch(Dispatchers.Main) {
                                            try {
                                                files.restore(listOf(item.id))
                                                router.toast(restored)
                                            } catch (c: CancellationException) {
                                                throw c
                                            } catch (e: Exception) {
                                                router.toast(e.words ?: couldNotRestore)
                                            }
                                        }
                                    })
                                }
                            }
                        },
                    )
                }
            }
        }

        ActionStep.Rename -> NameDialog(
            title = stringResource(R.string.actions_rename), action = stringResource(R.string.actions_save),
            initial = item.name, folder = item.parent, isFolder = item.isFolder, original = item.name,
            transfers = services.transfers, onDismiss = onDismiss, contextItem = item,
            protectedMessage = protectedWords(), onSave = { name -> files.rename(item.id, name) },
        )

        ActionStep.Move -> FolderPickerSheet(
            title = stringResource(R.string.actions_move_to), verb = stringResource(R.string.actions_move_verb),
            moving = listOf(item), from = item, services = services, onDismiss = onDismiss,
            onPick = { pick, name ->
                act(couldNotMove) {
                    files.move(listOf(item.id), pick.id)
                    router.toast(context.getString(R.string.actions_moved_to, name))
                }
            },
        )

        is ActionStep.Refused -> ADialog(
            title = stringResource(R.string.actions_protected_title), onDismiss = onDismiss, text = shown.text,
            actions = listOf(
                ADialogAction(stringResource(R.string.actions_ok), onClick = onDismiss),
                ADialogAction(stringResource(R.string.actions_open_settings), onClick = {
                    onDismiss()
                    when {
                        item.managedBy == "mail_backup" -> router.present(Route.MailBackup)
                        onOpenSettings != null -> onOpenSettings()
                        else -> {
                            router.clearPresented()
                            router.setTab(AppTab.Settings)
                        }
                    }
                }),
            ),
        )
    }
}

/**
 * DA-0410 and DA-0410b: one name in a dialog, checked on every change. [onSave] does the work; when it returns
 * without throwing, [onDone] closes the dialog. Renaming to the same name closes at once.
 */
@Composable
fun NameDialog(
    title: String, action: String, initial: String, folder: FileID?, isFolder: Boolean,
    transfers: TransfersService, onDismiss: () -> Unit, onDone: () -> Unit = onDismiss,
    original: String? = null, note: String? = null, contextItem: FileItem? = null,
    protectedMessage: String = "", onSave: suspend (String) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val focus = remember { FocusRequester() }
    var value by remember { mutableStateOf(initial) }
    var taken by remember { mutableStateOf(false) }
    var checking by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var failure by remember { mutableStateOf<String?>(null) }

    val clean = value.trim()
    val invalid = when {
        clean.isEmpty() -> stringResource(R.string.actions_name_empty)
        clean.contains('/') -> stringResource(R.string.actions_name_slash)
        clean.length > 255 -> stringResource(R.string.actions_name_long)
        else -> null
    }
    val sameName = original != null && clean.equals(original.trim(), ignoreCase = true)

    // A refused rename shows core's words in the field instead of saving.
    var refusal by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(clean, original, contextItem?.id) {
        refusal = null
        if (contextItem == null || invalid != null || clean.isEmpty() || sameName) return@LaunchedEffect
        refusal = mutationWords(contextItem, "rename", protectedMessage)
    }

    LaunchedEffect(clean, original) {
        if (invalid != null || clean.isEmpty() || sameName) {
            taken = false
            checking = false
            return@LaunchedEffect
        }
        checking = true
        delay(250)
        taken = try {
            transfers.freeName(clean, folder) != clean
        } catch (c: CancellationException) {
            throw c
        } catch (e: Exception) {
            // Save asks the server, which gives its own words.
            false
        }
        checking = false
    }

    val errorText = refusal ?: failure ?: invalid ?: if (taken) {
        context.getString(if (isFolder) R.string.actions_name_taken_folder else R.string.actions_name_taken_file, clean)
    } else {
        null
    }
    val canSave = refusal == null && invalid == null && !taken && !checking && !busy && clean.isNotEmpty()
    val submit = {
        if (canSave) {
            if (original != null && clean == original.trim()) {
                onDismiss()
            } else {
                scope.launch {
                    busy = true
                    failure = null
                    try {
                        onSave(clean)
                        busy = false
                        onDone()
                    } catch (c: CancellationException) {
                        throw c
                    } catch (e: Exception) {
                        failure = e.words ?: context.getString(R.string.actions_could_not_rename)
                        busy = false
                    }
                }
            }
        }
    }

    LaunchedEffect(Unit) {
        delay(120)
        focus.requestFocus()
    }

    ADialog(title, onDismiss, listOf(
        ADialogAction(stringResource(R.string.actions_cancel), onClick = onDismiss),
        ADialogAction(action, enabled = canSave, busy = busy, onClick = submit),
    )) {
        AField(
            value = value, onValueChange = { value = it; failure = null },
            label = stringResource(R.string.actions_name), error = errorText, singleLine = true,
            imeAction = ImeAction.Done, onImeAction = submit, focusRequester = focus, selectAll = true,
            selectTo = if (isFolder) null else initial.lastIndexOf('.').takeIf { it > 0 },
        )
        if (note != null) ANote(note, follows = true)
    }
}
