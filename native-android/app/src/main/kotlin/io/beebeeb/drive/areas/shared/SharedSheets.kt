package io.beebeeb.drive.areas.shared

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import io.beebeeb.drive.R
import io.beebeeb.drive.core.FolderRole
import io.beebeeb.drive.core.ShareLink
import io.beebeeb.drive.core.SharedWithMe
import io.beebeeb.drive.kit.symbol
import io.beebeeb.kit.AIcon
import io.beebeeb.kit.ALead
import io.beebeeb.kit.ASheet
import io.beebeeb.kit.Ak
import io.beebeeb.kit.AkIcon
import io.beebeeb.kit.AkSize
import java.time.Instant
import java.time.ZoneId
import io.beebeeb.drive.core.OfflineState

/** DA-0505: the sheet behind the three dots of a share someone sent me. */
@Composable
internal fun ItemSheet(
    shared: SharedWithMe,
    state: SharedController,
    now: Instant,
    zone: ZoneId,
) {
    val item = shared.item
    val res = LocalContext.current.resources
    val busy = state.busy.isNotEmpty()
    ASheet(
        onDismiss = { state.itemSheet = null },
        title = item.name,
        sub = lineWithMe(shared, res, now, zone),
        lead = ALead.Tile(icon = item.symbol),
    ) {
        Column(Modifier.padding(bottom = 8.dp)) {
            SheetAction(
                icon = if (item.isFolder) AkIcon.Folder else AkIcon.File,
                label = stringResource(R.string.shared_open),
                enabled = !busy,
                onClick = { state.open(shared) },
            )
            if (item.offline is OfflineState.Ready) {
                SheetAction(
                    icon = AkIcon.OfflineDone,
                    label = stringResource(R.string.shared_kept_offline),
                    enabled = false,
                    onClick = {},
                )
            } else {
                SheetAction(
                    icon = AkIcon.DownloadCircle,
                    label = stringResource(R.string.shared_offline),
                    enabled = !busy,
                    onClick = { state.keepOffline(item) },
                )
            }
            SheetAction(
                icon = AkIcon.Info,
                label = stringResource(R.string.shared_details),
                enabled = !busy,
                onClick = { state.details(item) },
            )
            if (shared.role == FolderRole.Edit) {
                SheetAction(
                    icon = AkIcon.Edit,
                    label = stringResource(R.string.shared_rename),
                    enabled = !busy,
                    onClick = { state.startRename(item) },
                )
                SheetAction(
                    icon = AkIcon.Move,
                    label = stringResource(R.string.shared_move),
                    enabled = !busy,
                    onClick = { state.move(item) },
                )
            }
            SheetDivider()
            SheetAction(
                icon = AkIcon.Trash,
                label = stringResource(R.string.shared_leave),
                danger = true,
                enabled = !busy,
                onClick = { state.leave(shared) },
            )
        }
    }
}

/** DA-0506: the sheet of a link I shared. A link to a folder also offers its expiry; a password row is not drawn. */
@Composable
internal fun LinkSheet(
    link: ShareLink,
    state: SharedController,
    now: Instant,
    zone: ZoneId,
) {
    val context = LocalContext.current
    val res = context.resources
    val busy = state.busy.isNotEmpty()
    val expired = linkExpired(link)
    val folder = linkIsFolder(link)
    ASheet(
        onDismiss = { state.linkSheet = null },
        title = linkName(link, res),
        sub = lineLink(link, res, now, zone),
        lead = ALead.Tile(icon = linkIcon(link)),
    ) {
        Column(Modifier.padding(bottom = 8.dp)) {
            SheetAction(
                icon = AkIcon.Link,
                label = stringResource(R.string.shared_copy_link),
                enabled = link.url != null && !expired && !busy,
                onClick = { state.copyLink(link) },
            )
            if (folder) {
                SheetAction(
                    icon = AkIcon.Calendar,
                    label = stringResource(R.string.shared_change_expiry),
                    enabled = !expired && !busy,
                    onClick = { state.startExpiry(link) },
                )
                SheetAction(
                    icon = if (link.paused) AkIcon.Play else AkIcon.Pause,
                    label = stringResource(if (link.paused) R.string.shared_resume else R.string.shared_pause),
                    enabled = !expired && !busy,
                    onClick = { state.togglePause(link) },
                )
            }
            if (link.url != null && !expired) {
                SheetAction(
                    icon = AkIcon.Send,
                    label = stringResource(R.string.shared_share_link),
                    enabled = !busy,
                    onClick = { state.shareLink(link, context) },
                )
            }
            SheetAction(
                icon = if (folder) AkIcon.Folder else AkIcon.File,
                label = stringResource(R.string.shared_open),
                enabled = link.item != null && !busy,
                onClick = { state.openLink(link) },
            )
            SheetDivider()
            SheetAction(
                icon = AkIcon.People,
                label = stringResource(R.string.shared_people),
                enabled = link.item != null && !busy,
                onClick = { state.openPeople(link) },
            )
            SheetAction(
                icon = AkIcon.Trash,
                label = stringResource(R.string.shared_stop_sharing),
                danger = true,
                enabled = !busy,
                onClick = {
                    state.linkSheet = null
                    state.stoppingLink = link
                },
            )
        }
    }
}

/** DA-0502: the sheet behind the three dots of a share done with people: only People and Stop sharing. */
@Composable
internal fun GroupSheet(group: SharedGroup, state: SharedController) {
    ASheet(
        onDismiss = { state.groupSheet = null },
        title = group.name,
        sub = group.people.joinToString(", "),
        lead = ALead.Tile(icon = if (group.isFolder) AkIcon.Folder else AkIcon.File),
    ) {
        Column(Modifier.padding(bottom = 8.dp)) {
            SheetAction(
                icon = AkIcon.People,
                label = stringResource(R.string.shared_people),
                enabled = group.itemID != null && state.busy.isEmpty(),
                onClick = { state.openGroupPeople(group) },
            )
            SheetAction(
                icon = AkIcon.Trash,
                label = stringResource(R.string.shared_stop_sharing),
                danger = true,
                enabled = state.busy.isEmpty(),
                onClick = {
                    state.groupSheet = null
                    state.stoppingGroup = group
                },
            )
        }
    }
}

@Composable
internal fun SheetAction(
    icon: AkIcon,
    label: String,
    danger: Boolean = false,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val tint = when {
        !enabled -> Ak.colors.ink3
        danger -> Ak.colors.red
        else -> Ak.colors.ink2
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .heightIn(min = AkSize.touch)
            .padding(horizontal = AkSize.gutter, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        AIcon(icon, tint = tint)
        Text(
            text = label,
            color = if (enabled && danger) Ak.colors.red else if (enabled) Ak.colors.ink else Ak.colors.ink3,
            style = Ak.type.body,
        )
    }
}

@Composable
private fun SheetDivider() {
    Box(
        modifier = Modifier
            .padding(vertical = 8.dp)
            .fillMaxWidth()
            .height(AkSize.line)
            .background(Ak.colors.line),
    )
}
