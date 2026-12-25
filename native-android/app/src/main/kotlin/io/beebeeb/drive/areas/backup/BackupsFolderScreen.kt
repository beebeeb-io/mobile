package io.beebeeb.drive.areas.backup

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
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
import io.beebeeb.drive.core.MailBackup
import io.beebeeb.drive.core.Route
import io.beebeeb.drive.core.Router
import io.beebeeb.drive.core.Services
import io.beebeeb.drive.kit.StateButton
import io.beebeeb.drive.kit.StateButtonStyle
import io.beebeeb.drive.kit.StatePage
import io.beebeeb.drive.kit.formatSize
import io.beebeeb.drive.kit.words
import io.beebeeb.kit.ABar
import io.beebeeb.kit.ABarAction
import io.beebeeb.kit.AMenuItem
import io.beebeeb.kit.ARow
import io.beebeeb.kit.AScreen
import io.beebeeb.kit.ASelBar
import io.beebeeb.kit.ASheet
import io.beebeeb.kit.ASkeleton
import io.beebeeb.kit.AkIcon
import io.beebeeb.kit.AkTone
import io.beebeeb.kit.ALead
import io.beebeeb.kit.LocalAScreenEnd
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import androidx.compose.ui.unit.dp

private sealed interface RootEntry {
    val key: FileID
    val name: String
    data class Device(val device: BackupDevice) : RootEntry {
        override val key: FileID get() = device.id
        override val name: String get() = device.name
    }
    data class Mail(val mail: MailBackup, override val name: String) : RootEntry {
        override val key: FileID get() = mail.folder ?: "mail-backup"
    }
}

/** DA-0422: the Backups folder: this phone, other devices and Beebeeb services. */
@Composable
fun BackupsFolderScreen(services: Services, router: Router, account: AccountClient? = null) {
    val scope = rememberCoroutineScope()
    val mailName = stringResource(R.string.backup_mail_name)
    val rootTitle = stringResource(R.string.backup_root_title)
    val couldNotLoad = stringResource(R.string.kit_could_not_load)
    val kitTry = stringResource(R.string.kit_try_again)
    val noBackups = stringResource(R.string.backup_no_backups_title)
    val noBackupsText = stringResource(R.string.backup_no_backups_text)
    val readOnlyWords = stringResource(R.string.backup_read_only)
    val shareFolderWords = stringResource(R.string.backup_share_folder)
    val errorDelete = stringResource(R.string.backup_error_delete)
    val errorOffline = stringResource(R.string.backup_error_offline)
    val moved = stringResource(R.string.actions_moved_trash)
    val restored = stringResource(R.string.actions_restored)
    val couldNotRestore = stringResource(R.string.actions_could_not_restore)
    val offlineWords = stringResource(R.string.actions_offline)
    val removeOfflineWords = stringResource(R.string.actions_remove_offline)
    val trashWords = stringResource(R.string.backup_trash)
    val selectAllWords = stringResource(R.string.backup_select_all)
    val deleteTitle = stringResource(R.string.backup_delete_title)
    val deleteButton = stringResource(R.string.backup_delete_button)

    var devices by remember { mutableStateOf<List<BackupDevice>>(emptyList()) }
    var mail by remember { mutableStateOf<MailBackup?>(null) }
    var folderNames by remember { mutableStateOf<Map<FileID, List<String>>>(emptyMap()) }
    var loading by remember { mutableStateOf(true) }
    var failed by remember { mutableStateOf(false) }
    var attempt by remember { mutableIntStateOf(0) }
    var revision by remember { mutableIntStateOf(0) }

    var openDevice by remember { mutableStateOf<BackupDevice?>(null) }
    var openMail by remember { mutableStateOf(false) }

    var selected by remember { mutableStateOf(setOf<FileID>()) }
    val selecting = selected.isNotEmpty()
    var sheet by remember { mutableStateOf<RootEntry?>(null) }
    var protected by remember { mutableStateOf(false) }
    var codeFor by remember { mutableStateOf<List<RootEntry>?>(null) }
    var busy by remember { mutableStateOf(false) }
    var wrong by remember { mutableStateOf(false) }
    var dialogError by remember { mutableStateOf<String?>(null) }

    val entries: List<RootEntry> = buildList {
        devices.forEach { add(RootEntry.Device(it)) }
        mail?.let { add(RootEntry.Mail(it, mailName)) }
    }

    LaunchedEffect(attempt, revision) {
        if (devices.isEmpty()) loading = true
        failed = false
        try {
            val list = services.backup.devices()
            devices = list
            val names = buildMap {
                for (d in list.filter { it.kind == BackupDevice.Kind.Computer }) {
                    try {
                        put(d.id, computerFolderNames(services, d.id))
                    } catch (c: CancellationException) {
                        throw c
                    } catch (_: Throwable) {
                        put(d.id, emptyList())
                    }
                }
            }
            folderNames = names
        } catch (c: CancellationException) {
            throw c
        } catch (_: Throwable) {
            failed = true
        }
        try {
            mail = services.backup.mailBackup()
        } catch (c: CancellationException) {
            throw c
        } catch (_: Throwable) {
            // Keep what was shown before when only mail backup fails, as the iPhone app does.
        }
        loading = false
    }
    LaunchedEffect(Unit) {
        services.files.changes.collectLatest {
            delay(1000)
            revision++
        }
    }

    fun reload() {
        revision++
    }

    fun trashEntries(targets: List<RootEntry>) {
        val ids = targets.map { it.key }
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
    }

    fun toggleOffline(targets: List<RootEntry>) {
        scope.launch {
            try {
                for (entry in targets) services.files.setOffline(entry.key, true)
                selected = emptySet()
                reload()
            } catch (c: CancellationException) {
                throw c
            } catch (e: Throwable) {
                router.toast(e.words ?: errorOffline)
            }
        }
    }

    fun askDelete(targets: List<RootEntry>) {
        if (targets.any { it is RootEntry.Mail }) {
            sheet = null
            protected = true
        } else if (targets.size == 1) {
            sheet = null
            wrong = false
            dialogError = null
            codeFor = targets
        } else if (targets.isNotEmpty()) {
            wrong = false
            dialogError = null
            codeFor = targets
        }
    }

    val openDeviceNow = openDevice
    if (openDeviceNow != null) {
        BackupFolderScreen(
            folder = openDeviceNow.id,
            title = openDeviceNow.name,
            mail = false,
            device = openDeviceNow,
            services = services,
            router = router,
            account = account,
            onOpenSettings = {},
            onExit = {
                openDevice = null
                reload()
            },
        )
        return
    }
    val mailNow = mail
    if (openMail && mailNow?.folder != null) {
        BackupFolderScreen(
            folder = mailNow.folder,
            title = stringResource(R.string.backup_mail_name),
            mail = true,
            device = null,
            services = services,
            router = router,
            account = account,
            onOpenSettings = {
                openMail = false
                router.push(Route.MailBackup)
            },
            onExit = {
                openMail = false
                reload()
            },
        )
        return
    }

    AScreen(
        bar = {
            if (selecting) {
                ASelBar(
                    count = selected.size,
                    onClose = { selected = emptySet() },
                    actions = listOf(
                        ABarAction(
                            icon = AkIcon.DownloadCircle,
                            label = offlineWords,
                            onClick = { toggleOffline(entries.filter { it.key in selected }) },
                        ),
                        ABarAction(
                            icon = AkIcon.Trash,
                            label = trashWords,
                            onClick = { askDelete(entries.filter { it.key in selected }) },
                        ),
                    ),
                    menu = listOf(
                        AMenuItem(
                            label = selectAllWords,
                            icon = AkIcon.Select,
                            onClick = { selected = entries.map { it.key }.toSet() },
                        ),
                    ),
                )
            } else {
                ABar(
                    title = rootTitle,
                    onBack = { router.dismiss() },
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
            loading && entries.isEmpty() -> ASkeleton(rows = 5, modifier = Modifier.padding(top = 16.dp))
            failed && entries.isEmpty() -> StatePage(
                icon = AkIcon.Warn,
                title = couldNotLoad,
                modifier = Modifier.fillMaxSize(),
                actions = {
                    StateButton(title = kitTry, style = StateButtonStyle.Amber, onClick = { attempt++ })
                },
            )
            entries.isEmpty() -> StatePage(
                icon = AkIcon.Storage,
                title = noBackups,
                modifier = Modifier.fillMaxSize(),
                text = noBackupsText,
            )
            else -> LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(bottom = LocalAScreenEnd.current),
            ) {
                items(entries, key = { it.key }) { entry ->
                    val sub = when (entry) {
                        is RootEntry.Device -> deviceRootSub(entry.device, folderNames[entry.key].orEmpty())
                        is RootEntry.Mail -> joinedDot(
                            stringResource(R.string.backup_managed_by),
                            entry.mail.bytes.takeIf { it > 0 }?.let { formatSize(it) },
                        )
                    }
                    val icon = when (entry) {
                        is RootEntry.Device -> deviceIcon(entry.device.kind)
                        is RootEntry.Mail -> AkIcon.Mail
                    }
                    ARow(
                        title = entry.name,
                        lead = ALead.Tile(icon, tone = AkTone.Neutral),
                        sub = sub,
                        wrap = true,
                        selected = entry.key in selected,
                        selecting = selecting,
                        onLongClick = {
                            selected = if (entry.key in selected) selected - entry.key else selected + entry.key
                        },
                        onMore = { sheet = entry },
                        onClick = {
                            if (selecting) {
                                selected = if (entry.key in selected) selected - entry.key else selected + entry.key
                            } else when (entry) {
                                is RootEntry.Device -> openDevice = entry.device
                                is RootEntry.Mail -> if (entry.mail.folder != null) openMail = true else router.push(Route.MailBackup)
                            }
                        },
                    )
                }
            }
        }
    }

    sheet?.let { entry ->
        val icon = when (entry) {
            is RootEntry.Device -> deviceIcon(entry.device.kind)
            is RootEntry.Mail -> AkIcon.Mail
        }
        ASheet(
            onDismiss = { sheet = null },
            title = entry.name,
            lead = ALead.Tile(icon, tone = AkTone.Neutral),
        ) {
            BackupSheetAction(
                label = stringResource(R.string.actions_open),
                icon = AkIcon.Folder,
                first = true,
                onClick = {
                    sheet = null
                    when (entry) {
                        is RootEntry.Device -> openDevice = entry.device
                        is RootEntry.Mail -> if (entry.mail.folder != null) openMail = true else router.push(Route.MailBackup)
                    }
                },
            )
            if (entry is RootEntry.Mail) {
                BackupSheetAction(
                    label = stringResource(R.string.backup_mail_settings),
                    icon = AkIcon.Gear,
                    onClick = {
                        sheet = null
                        router.push(Route.MailBackup)
                    },
                )
            }
            BackupSheetAction(
                label = stringResource(R.string.actions_share),
                icon = AkIcon.Share,
                onClick = {
                    sheet = null
                    router.toast(shareFolderWords)
                },
            )
            BackupSheetAction(
                label = stringResource(R.string.actions_rename),
                icon = AkIcon.Edit,
                onClick = {
                    if (entry is RootEntry.Mail) {
                        sheet = null
                        protected = true
                    } else {
                        sheet = null
                        router.toast(readOnlyWords)
                    }
                },
            )
            BackupSheetAction(
                label = stringResource(R.string.actions_move),
                icon = AkIcon.Move,
                onClick = {
                    if (entry is RootEntry.Mail) {
                        sheet = null
                        protected = true
                    } else {
                        sheet = null
                        router.toast(readOnlyWords)
                    }
                },
            )
            BackupSheetAction(
                label = stringResource(R.string.actions_duplicate),
                icon = AkIcon.Copy,
                onClick = {
                    if (entry is RootEntry.Mail) {
                        sheet = null
                        protected = true
                    } else {
                        sheet = null
                        router.toast(readOnlyWords)
                    }
                },
            )
            BackupSheetAction(
                label = stringResource(R.string.backup_move_to_trash),
                icon = AkIcon.Trash,
                danger = true,
                onClick = { askDelete(listOf(entry)) },
            )
        }
    }

    if (protected) {
        ProtectedMailDialog(
            onDismiss = { protected = false },
            onOpenSettings = {
                protected = false
                router.push(Route.MailBackup)
            },
        )
    }

    codeFor?.let { targets ->
        val words = when {
            targets.size == 1 && targets[0] is RootEntry.Device ->
                deviceDeleteWords((targets[0] as RootEntry.Device).device)
            else -> selectionDeleteWords(targets.size)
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
                val ids = targets.map { it.key }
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
