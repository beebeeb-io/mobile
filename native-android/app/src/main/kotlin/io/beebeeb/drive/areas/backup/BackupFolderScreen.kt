package io.beebeeb.drive.areas.backup

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items as lazyItems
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
import androidx.compose.ui.unit.dp
import io.beebeeb.account.AccountClient
import io.beebeeb.drive.R
import io.beebeeb.drive.core.BackupDevice
import io.beebeeb.drive.core.DriveError
import io.beebeeb.drive.core.FileID
import io.beebeeb.drive.core.FileItem
import io.beebeeb.drive.core.FileSort
import io.beebeeb.drive.core.Route
import io.beebeeb.drive.core.Router
import io.beebeeb.drive.core.Services
import io.beebeeb.drive.kit.FileRow
import io.beebeeb.drive.kit.StateButton
import io.beebeeb.drive.kit.StateButtonStyle
import io.beebeeb.drive.kit.StatePage
import io.beebeeb.drive.kit.formatSize
import io.beebeeb.drive.kit.opening
import io.beebeeb.drive.kit.unlocking
import io.beebeeb.drive.kit.words
import io.beebeeb.kit.ABanner
import io.beebeeb.kit.ABar
import io.beebeeb.kit.ABarAction
import io.beebeeb.kit.ABtn
import io.beebeeb.kit.ABtnKind
import io.beebeeb.kit.AMenuItem
import io.beebeeb.kit.ARow
import io.beebeeb.kit.AScreen
import io.beebeeb.kit.ASelBar
import io.beebeeb.kit.ASheet
import io.beebeeb.kit.ASkeleton
import io.beebeeb.kit.ATextAction
import io.beebeeb.kit.Ak
import io.beebeeb.kit.AkIcon
import io.beebeeb.kit.AkSize
import io.beebeeb.kit.AkTone
import io.beebeeb.kit.ALead
import io.beebeeb.kit.LocalAScreenEnd
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import io.beebeeb.drive.core.OfflineState

private data class Crumb(val id: FileID, val name: String)

/**
 * DA-0423, DA-0423b and DA-0424: one device's or Mail Backup's folder inside Backups.
 * The top level lists its folders as rows; deeper levels and mail contents use the file rows.
 */
@Composable
fun BackupFolderScreen(
    folder: FileID,
    title: String,
    mail: Boolean,
    device: BackupDevice?,
    services: Services,
    router: Router,
    account: AccountClient?,
    onOpenSettings: () -> Unit,
    onExit: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var stack by remember(folder) { mutableStateOf(listOf(Crumb(folder, title))) }
    val root = stack.size == 1
    val currentId = stack.last().id
    val showFolders = root && !mail

    var items by remember(folder) { mutableStateOf<List<FileItem>>(emptyList()) }
    var cursor by remember(folder) { mutableStateOf<String?>(null) }
    var loading by remember(folder) { mutableStateOf(true) }
    var loadingMore by remember { mutableStateOf(false) }
    var failed by remember(folder) { mutableStateOf(false) }
    var locked by remember(folder) { mutableStateOf(false) }
    var failure by remember(folder) { mutableStateOf<String?>(null) }
    var attempt by remember { mutableIntStateOf(0) }
    var revision by remember { mutableIntStateOf(0) }

    var selected by remember(folder) { mutableStateOf(setOf<FileID>()) }
    val selecting = selected.isNotEmpty()
    var sheet by remember { mutableStateOf<FileItem?>(null) }
    var protected by remember { mutableStateOf(false) }
    var codeFor by remember { mutableStateOf<List<FileItem>?>(null) }
    var busy by remember { mutableStateOf(false) }
    var wrong by remember { mutableStateOf(false) }
    var dialogError by remember { mutableStateOf<String?>(null) }

    val readOnlyWords = stringResource(R.string.backup_read_only)
    val shareFolderWords = stringResource(R.string.backup_share_folder)
    val errorDelete = stringResource(R.string.backup_error_delete)
    val errorOffline = stringResource(R.string.backup_error_offline)
    val moved = stringResource(R.string.actions_moved_trash)
    val restored = stringResource(R.string.actions_restored)
    val couldNotRestore = stringResource(R.string.actions_could_not_restore)
    val couldNotLoad = stringResource(R.string.kit_could_not_load)
    val kitTry = stringResource(R.string.kit_try_again)
    val lockedWords = stringResource(R.string.kit_locked)
    val noFiles = stringResource(R.string.backup_no_files_title)
    val emptyText = stringResource(R.string.backup_empty_text)
    val offlineWords = stringResource(R.string.actions_offline)
    val removeOfflineWords = stringResource(R.string.actions_remove_offline)
    val deleteTitle = stringResource(R.string.backup_delete_title)
    val deleteButton = stringResource(R.string.backup_delete_button)

    LaunchedEffect(currentId, attempt, revision) {
        loading = true
        failed = false
        locked = false
        failure = null
        try {
            val page = services.files.unlocking(currentId) {
                services.files.children(of = currentId, sort = FileSort.Name, reversed = mail, after = null)
            }
            items = if (showFolders) page.items.sortedBy { topRank(it.name) } else page.items
            cursor = page.next
        } catch (c: CancellationException) {
            throw c
        } catch (e: DriveError) {
            if (e.kind == DriveError.Kind.Locked) locked = true else {
                failed = true
                failure = e.words
            }
        } catch (e: Throwable) {
            failed = true
            failure = e.words
        } finally {
            loading = false
        }
    }
    LaunchedEffect(Unit) {
        services.files.changes.collectLatest {
            delay(900)
            revision++
        }
    }

    fun reload() {
        revision++
    }

    fun trashItems(targets: List<FileItem>, withCode: Boolean) {
        val ids = targets.map { it.id }
        scope.launch {
            try {
                services.files.trash(ids)
                selected = emptySet()
                sheet = null
                reload()
                toastTrashed(services, router, scope, ids, moved, restored, couldNotRestore) { reload() }
            } catch (c: CancellationException) {
                throw c
            } catch (e: Throwable) {
                router.toast(e.words ?: errorDelete)
            }
        }
        if (withCode) codeFor = null
    }

    fun toggleOffline(targets: List<FileItem>) {
        val turnOn = targets.any { it.offline !is OfflineState.Ready }
        scope.launch {
            try {
                for (item in targets) services.files.setOffline(item.id, turnOn)
                selected = emptySet()
                sheet = null
                reload()
            } catch (c: CancellationException) {
                throw c
            } catch (e: Throwable) {
                router.toast(e.words ?: errorOffline)
            }
        }
    }

    fun protectedWords() {
        sheet = null
        protected = true
    }

    fun openFolder(item: FileItem) {
        selected = emptySet()
        sheet = null
        stack = stack + Crumb(item.id, item.name)
    }

    fun openItem(item: FileItem) {
        if (item.isFolder) {
            openFolder(item)
            return
        }
        sheet = null
        router.cover(opening(item, items))
    }

    fun deleteOne(item: FileItem) {
        val topFolder = showFolders && item.isFolder
        when {
            mail -> protectedWords()
            topFolder -> {
                sheet = null
                wrong = false
                dialogError = null
                codeFor = listOf(item)
            }
            else -> trashItems(listOf(item), withCode = false)
        }
    }

    fun trashSelected() {
        val targets = items.filter { it.id in selected }
        if (targets.isEmpty()) return
        when {
            mail -> protected = true
            showFolders -> {
                wrong = false
                dialogError = null
                codeFor = targets
            }
            else -> {
                selected = emptySet()
                trashItems(targets, withCode = false)
            }
        }
    }

    val back: () -> Unit = {
        if (selecting) selected = emptySet() else if (stack.size > 1) {
            stack = stack.dropLast(1)
            selected = emptySet()
        } else onExit()
    }

    BackHandler(onBack = back)

    AScreen(
        bar = {
            if (selecting) {
                ASelBar(
                    count = selected.size,
                    onClose = { selected = emptySet() },
                    actions = buildList {
                        if (mail) {
                            add(
                                ABarAction(
                                    icon = AkIcon.Share,
                                    label = stringResource(R.string.actions_share),
                                    enabled = items.count { it.id in selected } == 1,
                                    onClick = {
                                        val target = items.singleOrNull { it.id in selected }
                                        if (target != null) {
                                            selected = emptySet()
                                            if (target.isFolder) router.toast(shareFolderWords) else router.present(Route.Share(target.id))
                                        }
                                    },
                                ),
                            )
                        }
                        add(
                            ABarAction(
                                icon = AkIcon.DownloadCircle,
                                label = if (items.filter { it.id in selected }.all { it.offline is OfflineState.Ready }) removeOfflineWords else offlineWords,
                                onClick = { toggleOffline(items.filter { it.id in selected }) },
                            ),
                        )
                        add(
                            ABarAction(
                                icon = AkIcon.Trash,
                                label = stringResource(R.string.backup_trash),
                                onClick = { trashSelected() },
                            ),
                        )
                    },
                    menu = listOf(
                        AMenuItem(
                            label = stringResource(R.string.backup_select_all),
                            icon = AkIcon.Select,
                            onClick = { selected = items.map { it.id }.toSet() },
                        ),
                    ),
                )
            } else {
                ABar(
                    title = stack.last().name,
                    onBack = back,
                    actions = listOf(
                        ABarAction(
                            icon = AkIcon.Search,
                            label = stringResource(R.string.files_search),
                            onClick = { router.push(Route.Search) },
                        ),
                    ),
                )
            }
        },
        scroll = null,
    ) {
        when {
            loading && items.isEmpty() -> ASkeleton(rows = 6, modifier = Modifier.padding(top = AkSize.gutter))
            locked -> StatePage(
                icon = AkIcon.Lock,
                title = lockedWords,
                modifier = Modifier.fillMaxSize(),
                actions = {
                    StateButton(title = kitTry, style = StateButtonStyle.Amber, onClick = { attempt++ })
                },
            )
            failed -> StatePage(
                icon = AkIcon.Warn,
                title = couldNotLoad,
                modifier = Modifier.fillMaxSize(),
                text = failure ?: "",
                actions = {
                    StateButton(title = kitTry, style = StateButtonStyle.Amber, onClick = { attempt++ })
                },
            )
            items.isEmpty() -> StatePage(
                icon = AkIcon.Folder,
                title = noFiles,
                modifier = Modifier.fillMaxSize(),
                text = emptyText,
            )
            else -> LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(bottom = LocalAScreenEnd.current),
            ) {
                if (mail && root) {
                    item(key = "notice") {
                        ABanner(
                            title = null,
                            modifier = Modifier.padding(horizontal = AkSize.gutter, vertical = 12.dp),
                            text = stringResource(R.string.backup_mail_notice),
                            tone = AkTone.Neutral,
                            icon = null,
                            action = ATextAction(
                                label = stringResource(R.string.backup_settings_word),
                                onClick = onOpenSettings,
                            ),
                            onClose = null,
                            announce = false,
                        )
                    }
                }
                lazyItems(items, key = { it.id }) { item ->
                    if (showFolders) {
                        val sub = joinedDot(
                            item.itemCount?.let { itemsCount(it) },
                            backupDayText(item.modified),
                        )
                        ARow(
                            title = item.name,
                            lead = ALead.Tile(folderSymbol(item.name), tone = AkTone.Neutral),
                            sub = sub,
                            wrap = true,
                            selected = item.id in selected,
                            selecting = selecting,
                            onLongClick = {
                                selected = if (item.id in selected) selected - item.id else selected + item.id
                            },
                            onMore = { sheet = item },
                            onClick = {
                                if (selecting) {
                                    selected = if (item.id in selected) selected - item.id else selected + item.id
                                } else openFolder(item)
                            },
                        )
                    } else {
                        val shown = item.copy(
                            readOnly = true,
                            managedBy = if (mail) "mail_backup" else item.managedBy,
                        )
                        val sub = joinedDot(
                            if (item.isFolder) item.itemCount?.let { itemsCount(it) } else formatSize(item.size),
                            backupDayText(item.modified),
                        )
                        FileRow(
                            item = shown,
                            files = services.files,
                            subtitle = sub,
                            selected = item.id in selected,
                            selecting = selecting,
                            onClick = {
                                if (selecting) {
                                    selected = if (item.id in selected) selected - item.id else selected + item.id
                                } else openItem(item)
                            },
                            onLongClick = {
                                selected = if (item.id in selected) selected - item.id else selected + item.id
                            },
                            onMore = { sheet = item },
                        )
                    }
                }
                if (cursor != null) {
                    item(key = "more") {
                        ABtn(
                            label = stringResource(R.string.backup_more),
                            onClick = {
                                val after = cursor ?: return@ABtn
                                if (loadingMore) return@ABtn
                                loadingMore = true
                                scope.launch {
                                    try {
                                        val page = services.files.unlocking(currentId) {
                                            services.files.children(of = currentId, sort = FileSort.Name, reversed = mail, after = after)
                                        }
                                        items = items + page.items
                                        cursor = page.next
                                    } catch (c: CancellationException) {
                                        throw c
                                    } catch (e: Throwable) {
                                        router.toast(e.words ?: couldNotLoad)
                                    } finally {
                                        loadingMore = false
                                    }
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                            kind = ABtnKind.Text,
                            busy = loadingMore,
                            full = true,
                        )
                    }
                }
            }
        }
    }

    sheet?.let { item ->
        ASheet(
            onDismiss = { sheet = null },
            title = item.name,
            lead = ALead.Tile(if (item.isFolder) folderSymbol(item.name) else if (isVideoName(item.name)) AkIcon.Video else AkIcon.File, tone = AkTone.Neutral),
        ) {
            BackupSheetAction(
                label = stringResource(R.string.actions_open),
                icon = if (item.isFolder) AkIcon.Folder else AkIcon.Eye,
                first = true,
                onClick = { if (item.isFolder) openFolder(item) else openItem(item) },
            )
            BackupSheetAction(
                label = stringResource(R.string.actions_share),
                icon = AkIcon.Share,
                onClick = {
                    sheet = null
                    if (item.isFolder) router.toast(shareFolderWords) else router.push(Route.Share(item.id))
                },
            )
            BackupSheetAction(
                label = if (item.offline is OfflineState.Ready) removeOfflineWords else offlineWords,
                icon = AkIcon.DownloadCircle,
                onClick = { toggleOffline(listOf(item)) },
            )
            BackupSheetAction(
                label = stringResource(R.string.actions_details),
                icon = AkIcon.Info,
                onClick = {
                    sheet = null
                    router.present(Route.Details(item.id))
                },
            )
            BackupSheetAction(
                label = stringResource(R.string.actions_rename),
                icon = AkIcon.Edit,
                onClick = {
                    if (mail) protectedWords() else {
                        sheet = null
                        router.toast(readOnlyWords)
                    }
                },
            )
            BackupSheetAction(
                label = stringResource(R.string.actions_move),
                icon = AkIcon.Move,
                onClick = {
                    if (mail) protectedWords() else {
                        sheet = null
                        router.toast(readOnlyWords)
                    }
                },
            )
            BackupSheetAction(
                label = stringResource(R.string.actions_duplicate),
                icon = AkIcon.Copy,
                onClick = {
                    if (mail) protectedWords() else {
                        sheet = null
                        router.toast(readOnlyWords)
                    }
                },
            )
            BackupSheetAction(
                label = stringResource(R.string.backup_move_to_trash),
                icon = AkIcon.Trash,
                danger = true,
                onClick = { deleteOne(item) },
            )
        }
    }

    if (protected) {
        ProtectedMailDialog(
            onDismiss = { protected = false },
            onOpenSettings = {
                protected = false
                onOpenSettings()
            },
        )
    }

    codeFor?.let { targets ->
        val words = if (targets.size == 1 && targets[0].isFolder && showFolders) {
            folderDeleteWords(targets[0], device, mail)
        } else {
            selectionDeleteWords(targets.size)
        }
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
            onDismiss = { if (!busy) { codeFor = null; wrong = false; dialogError = null } },
            onConfirm = { token ->
                if (busy) return@ConfirmGate
                busy = true
                wrong = false
                dialogError = null
                val ids = targets.map { it.id }
                scope.launch {
                    try {
                        services.files.trash(ids, token)
                        busy = false
                        codeFor = null
                        selected = emptySet()
                        sheet = null
                        reload()
                        toastTrashed(services, router, scope, ids, moved, restored, couldNotRestore) { reload() }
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
