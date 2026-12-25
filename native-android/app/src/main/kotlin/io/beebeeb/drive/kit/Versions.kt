package io.beebeeb.drive.kit

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.beebeeb.drive.R
import io.beebeeb.drive.core.FileDetails
import io.beebeeb.drive.core.FileItem
import io.beebeeb.drive.core.FileVersion
import io.beebeeb.drive.core.FilesService
import io.beebeeb.drive.core.Router
import io.beebeeb.drive.core.Services
import io.beebeeb.kit.ABtn
import io.beebeeb.kit.ABtnKind
import io.beebeeb.kit.ACut
import io.beebeeb.kit.ABtnSize
import io.beebeeb.kit.AList
import io.beebeeb.kit.ALead
import io.beebeeb.kit.ANote
import io.beebeeb.kit.ARow
import io.beebeeb.kit.ASheet
import io.beebeeb.kit.Ak
import io.beebeeb.kit.AkIcon
import io.beebeeb.kit.AkSize
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** "Today, 16:42", "Yesterday, 11:05" or "28 Oct, 14:20", as DA-0413 draws the when of a version. */
@Composable
internal fun versionWhen(date: Instant, now: Instant = Instant.now(), zone: ZoneId = ZoneId.systemDefault()): String {
    val day = date.atZone(zone).toLocalDate()
    val today = now.atZone(zone).toLocalDate()
    if (ChronoUnit.DAYS.between(day, today) <= 1) return date.detailText(now, zone)
    return "${date.dayText(now, zone)}, ${date.clockTime(zone)}"
}

/** DA-0413: the list of versions, Restore on every one that is not current, the footer and the Restored message. */
@Composable
fun VersionsBody(
    details: FileDetails,
    files: FilesService,
    router: Router,
    onOpenVersion: (File) -> Unit,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    var current by remember(details.item.id) { mutableStateOf(details) }
    var busy by remember { mutableStateOf<String?>(null) }
    var restored by remember { mutableStateOf(false) }
    var opening by remember { mutableStateOf(false) }
    val restoredText = stringResource(R.string.actions_restored)
    val couldNotRestore = stringResource(R.string.actions_could_not_restore)
    val couldNotOpen = stringResource(R.string.actions_could_not_open)
    val restore = stringResource(R.string.actions_restore)
    val currentLabel = stringResource(R.string.actions_current_version)

    LaunchedEffect(restored) {
        if (restored) {
            delay(4_000)
            restored = false
        }
    }

    androidx.compose.foundation.layout.Column(modifier.fillMaxWidth()) {
        if (current.versions.isEmpty()) {
            ANote(text = stringResource(R.string.actions_no_versions), icon = AkIcon.History)
        } else {
            AList {
                current.versions.forEach { version ->
                    item {
                        val whenText = versionWhen(version.date)
                        VersionRow(
                            version = version,
                            whenText = whenText,
                            currentLabel = currentLabel,
                            restoreLabel = restore,
                            restoreOf = stringResource(R.string.actions_restore_version, whenText),
                            busy = busy == version.id,
                            onClick = {
                                if (!opening) {
                                opening = true
                                scope.launch {
                                    try {
                                        val copy = files.unlocking(current.item.id) {
                                            files.exportVersion(current.item.id, version.id)
                                        }
                                        opening = false
                                        onOpenVersion(copy)
                                    } catch (c: CancellationException) {
                                        throw c
                                    } catch (e: Exception) {
                                        opening = false
                                        router.toast(e.words ?: couldNotOpen)
                                    }
                                }
                                }
                            },
                            onRestore = {
                                if (busy == null) {
                                    busy = version.id
                                    scope.launch {
                                        try {
                                            files.unlocking(current.item.id) {
                                                files.restoreVersion(current.item.id, version.id)
                                            }
                                            current = files.unlocking(current.item.id) { files.details(current.item.id) }
                                            restored = true
                                        } catch (c: CancellationException) {
                                            throw c
                                        } catch (e: Exception) {
                                            router.toast(e.words ?: couldNotRestore)
                                        } finally {
                                            busy = null
                                        }
                                    }
                                }
                            },
                        )
                    }
                }
            }
            ANote(text = stringResource(R.string.actions_versions_note), icon = AkIcon.Info)
        }
        if (restored) {
            // The sheet has no host of its own: the message stands at its bottom for 4 seconds.
            Text(
                text = restoredText,
                modifier = Modifier
                    .padding(horizontal = AkSize.gutter, vertical = 8.dp)
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                style = Ak.type.sub,
                color = Ak.colors.ink,
            )
        }
    }
}

@Composable
private fun VersionRow(
    version: FileVersion,
    whenText: String,
    currentLabel: String,
    restoreLabel: String,
    restoreOf: String,
    busy: Boolean,
    onClick: () -> Unit,
    onRestore: () -> Unit,
) {
    val line = buildList {
        add(formatSize(version.size))
        version.device?.takeIf { it.isNotBlank() }?.let { add(it) }
        if (version.current) add(currentLabel)
    }.joinToString(" · ")
    ARow(
        title = whenText,
        lead = ALead.Tile(AkIcon.Doc),
        sub = line,
        cut = ACut.End,
        onClick = onClick,
        trailing = if (version.current) {
            null
        } else {
            {
                ABtn(
                    label = restoreLabel,
                    onClick = onRestore,
                    kind = ABtnKind.Outline,
                    size = ABtnSize.Small,
                    busy = busy,
                    enabled = !busy,
                    modifier = Modifier.semantics { contentDescription = restoreOf },
                )
            }
        },
    )
}

/** The version history of one file as its own sheet, when a caller has no Details sheet to show it in. */
@Composable
fun VersionsSheet(
    item: FileItem,
    services: Services,
    router: Router,
    onDismiss: () -> Unit,
    onOpenVersion: (File) -> Unit = {},
) {
    LoadView(online = services.system.online, rows = 5, load = {
        services.files.unlocking(item.id) { services.files.details(item.id) }
    }) { details ->
        val count = details.versions.size
        ASheet(
            onDismiss = onDismiss,
            title = stringResource(R.string.actions_versions_title),
            sub = stringResource(
                R.string.actions_version_sub,
                details.item.name,
                pluralStringResource(R.plurals.actions_versions_count, count, count),
            ),
        ) {
            VersionsBody(details = details, files = services.files, router = router, onOpenVersion = onOpenVersion)
        }
    }
}
