package io.beebeeb.drive.areas.backup

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.beebeeb.drive.R
import io.beebeeb.drive.core.BackupDevice
import io.beebeeb.drive.core.BackupInsights
import io.beebeeb.drive.core.BackupSettings
import io.beebeeb.drive.core.BackupStatus
import io.beebeeb.drive.core.BackupSummary
import io.beebeeb.drive.core.MailBackup
import io.beebeeb.drive.core.Permission
import io.beebeeb.drive.core.PermissionState
import io.beebeeb.drive.core.Route
import io.beebeeb.drive.core.Router
import io.beebeeb.drive.core.Services
import io.beebeeb.drive.kit.words
import io.beebeeb.kit.ABtn
import io.beebeeb.kit.ABtnKind
import io.beebeeb.kit.AGroup
import io.beebeeb.kit.AProgress
import io.beebeeb.kit.ARow
import io.beebeeb.kit.AScreen
import io.beebeeb.kit.ASkeleton
import io.beebeeb.kit.ASwitchRow
import io.beebeeb.kit.Ak
import io.beebeeb.kit.AkIcon
import io.beebeeb.kit.AkTone
import io.beebeeb.kit.ALead
import io.beebeeb.kit.LocalAScreenEnd
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import io.beebeeb.kit.ABar

/** DA-0737 and DA-0737b: Settings, Backups. */
@Composable
fun BackupsSettingsScreen(services: Services, router: Router) {
    val scope = rememberCoroutineScope()
    val status by services.backup.status.collectAsState()
    val settings by services.backup.settings.collectAsState()
    val online by services.system.online.collectAsState()

    var devices by remember { mutableStateOf<List<BackupDevice>>(emptyList()) }
    var folderNames by remember { mutableStateOf<Map<String, List<String>>>(emptyMap()) }
    var insights by remember { mutableStateOf<BackupInsights?>(null) }
    var mail by remember { mutableStateOf<MailBackup?>(null) }
    var loaded by remember { mutableStateOf(false) }
    var attempt by remember { mutableIntStateOf(0) }
    var showWhat by remember { mutableStateOf(false) }
    var showAccess by remember { mutableStateOf(false) }

    val failure = services.backup.summary
    val paused = status.phase == BackupStatus.Phase.Paused
    val left = (status.total - status.done).coerceAtLeast(0)

    LaunchedEffect(attempt) {
        try {
            devices = services.backup.devices()
            insights = try { services.backup.insights() } catch (c: CancellationException) { throw c } catch (_: Throwable) { insights }
            mail = try { services.backup.mailBackup() } catch (c: CancellationException) { throw c } catch (_: Throwable) { mail }
            val names = buildMap {
                for (d in devices.filter { it.kind == BackupDevice.Kind.Computer }) {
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
            // Keep the settings rows; the server state is only extra.
        } finally {
            loaded = true
        }
    }
    LaunchedEffect(Unit) {
        while (true) {
            delay(15_000)
            attempt++
        }
    }

    if (showWhat) {
        WhatToBackUpPage(
            services = services,
            router = router,
            settings = settings,
            onBack = {
                showWhat = false
                attempt++
            },
        )
        return
    }

    val errSave = stringResource(R.string.backup_error_save)

    fun save(next: BackupSettings) {
        scope.launch {
            try {
                services.backup.update(next)
            } catch (c: CancellationException) {
                throw c
            } catch (e: Throwable) {
                router.toast(e.words ?: errSave)
            }
        }
    }

    fun fixCategory(kind: BackupStatus.Kind, fix: BackupStatus.Fix?) {
        if (fix == BackupStatus.Fix.OpenSettings) { services.system.openSettings(); return }
        scope.launch {
            try {
                if (fix == BackupStatus.Fix.Anyway) services.backup.replaceRefused(kind) else services.backup.runNow(false)
            } catch (c: CancellationException) {
                throw c
            } catch (e: Throwable) {
                router.toast(e.words ?: errSave)
            }
        }
    }

    fun togglePermission(perm: Permission, next: BackupSettings) {
        scope.launch {
            val state = services.system.permission(perm)
            if (state.allows) {
                save(next)
                return@launch
            }
            val result = services.system.ask(perm)
            if (result.allows) {
                save(next)
            } else if (result == PermissionState.Denied) {
                showAccess = true
            }
        }
    }

    val title: String = when {
        paused -> stringResource(R.string.backup_paused)
        !online -> stringResource(R.string.backup_no_connection)
        else -> when (failure) {
            is BackupSummary.Uploading -> pluralStringResource(R.plurals.backup_backing_up, failure.left, failure.left)
            BackupSummary.WaitingForWifi -> stringResource(R.string.backup_waiting_wifi)
            BackupSummary.Scanning -> stringResource(R.string.backup_checking)
            BackupSummary.Failed -> if (status.failed > 0) {
                pluralStringResource(R.plurals.backup_banner_title, status.failed, status.failed)
            } else {
                stringResource(R.string.backup_failed_title)
            }
            BackupSummary.Waiting -> stringResource(R.string.backup_waiting_title)
            BackupSummary.Done -> stringResource(R.string.backup_all_backed_up)
            BackupSummary.Blocked -> stringResource(R.string.backup_blocked_title)
            BackupSummary.NoAccess -> stringResource(R.string.backup_no_access_title)
            BackupSummary.Off -> stringResource(R.string.backup_off_title)
            BackupSummary.Paused -> stringResource(R.string.backup_paused)
        }
    }
    val sub: String? = when {
        paused -> pluralStringResource(R.plurals.backup_left, left, left)
        !online -> null
        failure is BackupSummary.Uploading -> if (settings.wifiOnly) stringResource(R.string.backup_wifi) else stringResource(R.string.backup_mobile_data)
        failure is BackupSummary.Blocked -> status.blocked
        else -> null
    }
    val lastChecked = backupClockText(insights?.lastScan)

    AScreen(
        bar = { ABar(title = stringResource(R.string.backup_root_title), onBack = { router.dismiss() }) },
        scroll = null,
    ) {
        if (!loaded && devices.isEmpty()) {
            ASkeleton(rows = 6, modifier = Modifier.padding(top = 16.dp))
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(bottom = LocalAScreenEnd.current),
            ) {
                item(key = "status") {
                    val blockLabel = if (paused) {
                        stringResource(
                            R.string.backup_paused_a11y,
                            title,
                            sub ?: "",
                            stringResource(R.string.backup_backed_up_of, countText(status.done), countText(status.total)),
                        )
                    } else {
                        null
                    }
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 16.dp)
                            .then(
                                if (blockLabel != null) {
                                    Modifier.semantics(mergeDescendants = true) { contentDescription = blockLabel }
                                } else {
                                    Modifier
                                },
                            ),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(text = title, style = Ak.type.body, color = Ak.colors.ink)
                            if (sub != null) {
                                Text(text = sub, style = Ak.type.sub, color = Ak.colors.sub)
                            }
                        }
                        if (status.total > 0) {
                            AProgress(value = status.done.toFloat() / status.total)
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            if (status.total > 0) {
                                Text(
                                    text = stringResource(R.string.backup_backed_up_of, countText(status.done), countText(status.total)),
                                    style = Ak.type.cap,
                                    color = Ak.colors.sub,
                                )
                            }
                            if (lastChecked != null) {
                                Text(
                                    text = stringResource(R.string.backup_last_checked, lastChecked),
                                    style = Ak.type.cap,
                                    color = Ak.colors.sub,
                                )
                            }
                        }
                        if (settings.photos) {
                            ABtn(
                                label = stringResource(if (paused) R.string.backup_resume else R.string.backup_pause),
                                onClick = {
                                    scope.launch {
                                        try {
                                            services.backup.setPaused(!paused)
                                        } catch (c: CancellationException) {
                                            throw c
                                        } catch (e: Throwable) {
                                            router.toast(e.words ?: errSave)
                                        }
                                    }
                                },
                                kind = ABtnKind.Outline,
                            )
                        }
                    }
                }
                if (status.phase == BackupStatus.Phase.Blocked && !status.noAccess) {
                    item(key = "again") {
                        AGroup {
                            item {
                                ARow(title = stringResource(R.string.backup_again), onClick = {
                                    scope.launch {
                                        try { services.backup.backUpAgain() }
                                        catch (c: CancellationException) { throw c }
                                        catch (e: Throwable) { router.toast(e.words ?: errSave) }
                                    }
                                })
                            }
                        }
                    }
                }
                if (status.failed > 0) {
                    item(key = "failures") {
                        AGroup(first = true) {
                            item {
                                ARow(
                                    title = stringResource(R.string.backup_couldnt_back_up),
                                    lead = ALead.Tile(AkIcon.Warn, tone = AkTone.Amber),
                                    sub = itemsCount(status.failed),
                                    onClick = { router.push(Route.BackupFailures) },
                                )
                            }
                        }
                    }
                }
                item(key = "phone") {
                    AGroup(
                        title = stringResource(R.string.backup_this_phone),
                        footer = stringResource(R.string.backup_phone_footer),
                        first = status.failed == 0,
                    ) {
                        item {
                            ASwitchRow(
                                title = stringResource(R.string.backup_photos_and_videos),
                                checked = settings.photos,
                                sub = if (paused) {
                                    stringResource(R.string.backup_paused)
                                } else {
                                    stringResource(R.string.backup_photos_videos_sub)
                                },
                                onCheckedChange = { on ->
                                    if (on) togglePermission(Permission.Photos, settings.copy(photos = true))
                                    else save(settings.copy(photos = false))
                                },
                            )
                        }
                        item {
                            ARow(
                                title = stringResource(R.string.backup_what_title),
                                sub = if (settings.albums == null) {
                                    stringResource(R.string.backup_all_photos)
                                } else {
                                    stringResource(R.string.backup_selected_photos)
                                },
                                enabled = settings.photos,
                                onClick = { showWhat = true },
                            )
                        }
                        item {
                            ASwitchRow(
                                title = stringResource(R.string.backup_include_videos),
                                checked = settings.videos,
                                sub = stringResource(R.string.backup_videos_sub),
                                enabled = settings.photos,
                                onCheckedChange = { on -> save(settings.copy(videos = on)) },
                            )
                        }
                        item {
                            ASwitchRow(
                                title = stringResource(R.string.backup_use_mobile_data),
                                checked = !settings.wifiOnly,
                                sub = stringResource(R.string.backup_mobile_data_sub),
                                onCheckedChange = { on -> save(settings.copy(wifiOnly = !on)) },
                            )
                        }
                        item {
                            ASwitchRow(
                                title = stringResource(R.string.backup_contacts),
                                checked = settings.contacts,
                                sub = stringResource(R.string.backup_encrypted_copy),
                                onCheckedChange = { on ->
                                    if (on) togglePermission(Permission.Contacts, settings.copy(contacts = true))
                                    else save(settings.copy(contacts = false))
                                },
                            )
                        }
                        val contactsState = status.contacts
                        val contactsProblem = contactsState?.problem
                        if (settings.contacts && contactsState != null && contactsProblem != null) item {
                            ARow(
                                title = contactsProblem,
                                wrap = true,
                                lead = ALead.Tile(AkIcon.Warn, tone = AkTone.Amber),
                                sub = if (contactsState.nothing) null else stringResource(
                                    when (contactsState.fix) {
                                        BackupStatus.Fix.Anyway -> R.string.backup_anyway
                                        BackupStatus.Fix.OpenSettings -> R.string.backup_access_open
                                        else -> R.string.backup_try_again
                                    },
                                ),
                                onClick = if (contactsState.nothing) null else ({ fixCategory(BackupStatus.Kind.Contacts, contactsState.fix) }),
                            )
                        }
                        item {
                            ASwitchRow(
                                title = stringResource(R.string.backup_calendar),
                                checked = settings.calendar,
                                sub = stringResource(R.string.backup_encrypted_copy),
                                onCheckedChange = { on ->
                                    if (on) togglePermission(Permission.Calendar, settings.copy(calendar = true))
                                    else save(settings.copy(calendar = false))
                                },
                            )
                        }
                        val calendarState = status.calendar
                        val calendarProblem = calendarState?.problem
                        if (settings.calendar && calendarState != null && calendarProblem != null) item {
                            ARow(
                                title = calendarProblem,
                                wrap = true,
                                lead = ALead.Tile(AkIcon.Warn, tone = AkTone.Amber),
                                sub = if (calendarState.nothing) null else stringResource(
                                    when (calendarState.fix) {
                                        BackupStatus.Fix.Anyway -> R.string.backup_anyway
                                        BackupStatus.Fix.OpenSettings -> R.string.backup_access_open
                                        else -> R.string.backup_try_again
                                    },
                                ),
                                onClick = if (calendarState.nothing) null else ({ fixCategory(BackupStatus.Kind.Calendar, calendarState.fix) }),
                            )
                        }
                    }
                }
                val others = devices.filter { !it.thisDevice }.sortedBy {
                    when (it.kind) {
                        BackupDevice.Kind.Computer -> 0
                        BackupDevice.Kind.Tablet -> 1
                        BackupDevice.Kind.Phone -> 2
                        BackupDevice.Kind.Other -> 3
                    }
                }
                if (others.isNotEmpty()) {
                    item(key = "others") {
                        AGroup(title = stringResource(R.string.backup_other_devices)) {
                            for (device in others) {
                                item {
                                    ARow(
                                        title = device.name,
                                        lead = ALead.Tile(deviceIcon(device.kind), tone = AkTone.Neutral),
                                        sub = deviceSettingsSub(device, folderNames[device.id].orEmpty()),
                                        wrap = true,
                                        onClick = { router.push(Route.BackupDevice(device.id)) },
                                    )
                                }
                            }
                        }
                    }
                }
                item(key = "services") {
                    AGroup(
                        title = stringResource(R.string.backup_services),
                        footer = stringResource(R.string.backup_services_footer),
                    ) {
                        item {
                            ARow(
                                title = stringResource(R.string.backup_mail_title),
                                lead = ALead.Tile(AkIcon.Mail, tone = AkTone.Neutral),
                                sub = if (mail?.on == true) {
                                    stringResource(R.string.backup_on)
                                } else {
                                    stringResource(R.string.backup_off)
                                },
                                onClick = { router.push(Route.MailBackup) },
                            )
                        }
                    }
                }
            }
        }
    }

    if (showAccess) {
        AccessNeededDialog(
            onDismiss = { showAccess = false },
            onOpen = {
                showAccess = false
                services.system.openSettings()
            },
        )
    }
}
