package io.beebeeb.drive.areas.files

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.systemGestureExclusion
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.beebeeb.drive.R
import io.beebeeb.drive.core.FileItem
import io.beebeeb.drive.core.FilesService
import io.beebeeb.drive.core.OfflineState
import io.beebeeb.drive.core.ThumbSize
import io.beebeeb.drive.core.TrashSummary
import io.beebeeb.drive.core.UploadItem
import io.beebeeb.drive.kit.FileRow
import io.beebeeb.drive.kit.FileThumbnail
import io.beebeeb.drive.kit.formatSize
import io.beebeeb.drive.kit.isPicture
import io.beebeeb.kit.ABarAction
import io.beebeeb.kit.ABtn
import io.beebeeb.kit.ABtnKind
import io.beebeeb.kit.AEmpty
import io.beebeeb.kit.AIcon
import io.beebeeb.kit.AMenuItem
import io.beebeeb.kit.ARowLine
import io.beebeeb.kit.ASelBar
import io.beebeeb.kit.Ak
import io.beebeeb.kit.AkIcon
import io.beebeeb.kit.AkSize
import io.beebeeb.kit.LocalAScreenEnd
import io.beebeeb.drive.kit.PlaceRow
import io.beebeeb.drive.kit.StateButton
import io.beebeeb.drive.kit.StateButtonStyle
import io.beebeeb.drive.kit.StatePage
import java.text.NumberFormat
import java.util.Locale

internal fun formatCount(value: Int): String = NumberFormat.getIntegerInstance(Locale.getDefault()).format(value)

@Composable
internal fun countedItems(count: Int): String = pluralStringResource(R.plurals.kit_items, count, formatCount(count))

/** DA-0403: the bar while rows are chosen: X, the count, Share, Offline, Trash and the dots. */
@Composable
internal fun FilesSelectBar(
    count: Int,
    single: FileItem?,
    canShare: Boolean,
    scrolled: Boolean,
    onClose: () -> Unit,
    onShare: () -> Unit,
    onOffline: () -> Unit,
    onTrash: () -> Unit,
    onMove: () -> Unit,
    onSelectAll: () -> Unit,
    onDetails: () -> Unit,
    onRename: () -> Unit,
    onDuplicate: () -> Unit,
) {
    val menu = buildList {
        add(AMenuItem(label = stringResource(R.string.files_move), icon = AkIcon.Move, onClick = onMove))
        add(AMenuItem(label = stringResource(R.string.files_select_all), icon = AkIcon.Select, onClick = onSelectAll))
        if (single != null) {
            add(AMenuItem(label = stringResource(R.string.files_details), icon = AkIcon.Info, line = true, onClick = onDetails))
            add(AMenuItem(label = stringResource(R.string.files_rename), icon = AkIcon.Edit, onClick = onRename))
            add(AMenuItem(label = stringResource(R.string.files_duplicate), icon = AkIcon.Copy, onClick = onDuplicate))
        }
    }
    ASelBar(
        count = count,
        onClose = onClose,
        scrolled = scrolled,
        actions = listOf(
            ABarAction(AkIcon.Share, stringResource(R.string.files_share), enabled = canShare, onClick = onShare),
            ABarAction(AkIcon.DownloadCircle, stringResource(R.string.files_offline), onClick = onOffline),
            ABarAction(AkIcon.Trash, stringResource(R.string.files_trash), onClick = onTrash),
        ),
        menu = menu,
    )
}

/** One row of the Files list: DA-0401, selecting DA-0403, a folder's rows DA-0420. */
@Composable
internal fun FilesListRow(
    item: FileItem,
    files: FilesService,
    online: Boolean,
    selecting: Boolean,
    chosen: Boolean,
    canSelect: Boolean,
    backupsSubtitle: String?,
    uploads: List<UploadItem>,
    onOpen: () -> Unit,
    onStartSelect: () -> Unit,
    onMore: () -> Unit,
    onConflict: (String) -> Unit = {},
) {
    val selectLabel = stringResource(R.string.files_select_action)
    val moreLabel = stringResource(R.string.files_more_action)
    val dim = selecting && !canSelect
    val reachable = online || item.isFolder || item.offline is OfflineState.Ready
    val actions = buildList {
        if (canSelect) {
            add(CustomAccessibilityAction(selectLabel) {
                if (selecting) onOpen() else onStartSelect()
                true
            })
        }
        if (!selecting) {
            add(CustomAccessibilityAction(moreLabel) {
                onMore()
                true
            })
        }
    }
    FileRow(
        item = item,
        files = files,
        modifier = Modifier
            .alpha(if (dim) 0.5f else 1f)
            .semantics(mergeDescendants = true) {
                if (selecting && canSelect) role = Role.Checkbox
                if (actions.isNotEmpty()) customActions = actions
            },
        subtitle = backupsSubtitle,
        uploads = uploads,
        selected = chosen,
        selecting = selecting && canSelect,
        onClick = if (selecting && !canSelect) null else onOpen,
        onLongClick = if (canSelect && !selecting) onStartSelect else null,
        onMore = if (selecting) null else onMore,
        onConflict = onConflict,
        reachable = reachable,
    )
}

/** DA-0421: one tile of the grid; a picture without its name. TalkBack offers Select and More. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun FileGridTile(
    item: FileItem,
    files: FilesService,
    selecting: Boolean,
    chosen: Boolean,
    canSelect: Boolean,
    onOpen: () -> Unit,
    onStartSelect: () -> Unit,
    onMore: () -> Unit,
) {
    val c = Ak.colors
    val selectLabel = stringResource(R.string.files_select_action)
    val moreLabel = stringResource(R.string.files_more_action)
    val dim = selecting && !canSelect
    val picture = item.isPicture && !item.locked
    val actions = buildList {
        if (canSelect) {
            add(CustomAccessibilityAction(selectLabel) {
                if (selecting) onOpen() else onStartSelect()
                true
            })
        }
        if (!selecting) {
            add(CustomAccessibilityAction(moreLabel) {
                onMore()
                true
            })
        }
    }
    val interaction = Modifier
        .alpha(if (dim) 0.5f else 1f)
        .combinedClickable(
            enabled = !(selecting && !canSelect),
            role = if (selecting && canSelect) Role.Checkbox else Role.Button,
            onClick = onOpen,
            onLongClick = if (canSelect && !selecting) onStartSelect else null,
        )
        .semantics(mergeDescendants = true) {
            if (picture) contentDescription = item.name
            if (selecting && canSelect) selected = chosen
            if (actions.isNotEmpty()) customActions = actions
        }
    if (picture) {
        Box(interaction.fillMaxWidth().aspectRatio(1f), contentAlignment = Alignment.Center) {
            if (selecting && canSelect) {
                Box(Modifier.fillMaxSize().background(c.sel), contentAlignment = Alignment.Center) { SelectionDot(chosen) }
            } else {
                FileThumbnail(item = item, size = ThumbSize.Tile, files = files, modifier = Modifier.fillMaxWidth())
            }
        }
    } else {
        Column(
            modifier = interaction.fillMaxWidth().padding(bottom = 6.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Box(Modifier.fillMaxWidth().aspectRatio(1f), contentAlignment = Alignment.Center) {
                if (selecting && canSelect) {
                    Box(Modifier.fillMaxSize().background(c.sel), contentAlignment = Alignment.Center) { SelectionDot(chosen) }
                } else {
                    FileThumbnail(item = item, size = ThumbSize.Tile, files = files, modifier = Modifier.fillMaxWidth())
                }
            }
            Text(
                text = item.name,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
                style = Ak.type.sub,
                color = c.sub,
                maxLines = 1,
                softWrap = false,
                overflow = if (item.isFolder) TextOverflow.Ellipsis else TextOverflow.MiddleEllipsis,
                textAlign = TextAlign.Center,
            )
        }
    }
}

@Composable
private fun SelectionDot(chosen: Boolean) {
    val c = Ak.colors
    Box(
        Modifier
            .size(22.dp)
            .clip(CircleShape)
            .background(if (chosen) c.ink else Color.Transparent)
            .border(2.dp, if (chosen) c.ink else c.ink3, CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        if (chosen) AIcon(AkIcon.Check, size = 14.dp, tint = c.onInk)
    }
}

/** DA-0114 and DA-1106: nothing here yet, between the Backups row above and the Trash row below where they hold something. */
@Composable
internal fun FilesEmpty(
    readOnly: Boolean,
    backups: (@Composable () -> Unit)?,
    banner: (@Composable () -> Unit)? = null,
    trash: (@Composable () -> Unit)?,
    onAdd: () -> Unit,
) {
    Column(Modifier.fillMaxSize()) {
        banner?.invoke()
        backups?.invoke()
        Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
            val add: (@Composable () -> Unit)? = if (readOnly) {
                null
            } else {
                { ABtn(label = stringResource(R.string.files_add_files), onClick = onAdd, kind = ABtnKind.Main) }
            }
            AEmpty(
                icon = AkIcon.Folder,
                title = stringResource(R.string.files_nothing_here),
                text = if (readOnly) null else stringResource(R.string.files_empty_text),
                action = add,
            )
        }
        trash?.invoke()
        Spacer(Modifier.height(LocalAScreenEnd.current))
    }
}

/** A folder that could not be read: locked asks for the unlock, any other failure offers Try again. */
@Composable
internal fun FilesFailure(locked: Boolean, message: String?, onUnlock: () -> Unit, onRetry: () -> Unit) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        if (locked) {
            StatePage(
                icon = AkIcon.Lock,
                title = stringResource(R.string.kit_locked),
                text = stringResource(R.string.files_locked_text),
                actions = {
                    StateButton(
                        title = stringResource(R.string.files_unlock),
                        style = StateButtonStyle.Amber,
                        onClick = onUnlock,
                    )
                },
            )
        } else {
            StatePage(
                icon = AkIcon.Warn,
                title = stringResource(R.string.kit_could_not_load),
                text = message.orEmpty(),
                actions = {
                    StateButton(
                        title = stringResource(R.string.kit_try_again),
                        style = StateButtonStyle.Glass,
                        onClick = onRetry,
                    )
                },
            )
        }
    }
}

/** The Trash row, last in the Files list: how much is in it, opening the Trash screen. */
@Composable
internal fun FilesTrashRow(summary: TrashSummary, line: Boolean, onClick: () -> Unit) {
    val count = countedItems(summary.count)
    val sub = stringResource(R.string.kit_meta_dot, count, formatSize(summary.bytes))
    ARowLine(line = line, edge = AkSize.textEdge) {
        PlaceRow(
            title = stringResource(R.string.files_trash),
            icon = AkIcon.Trash,
            subtitle = sub,
            onClick = onClick,
        )
    }
}

/** The count after the last row of a folder, or "N of M selected" while selecting. It scrolls with the list. */
@Composable
internal fun FilesCountFooter(text: String) {
    Text(
        text = text,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 24.dp),
        color = Ak.colors.sub,
        style = Ak.type.sub,
        textAlign = TextAlign.Center,
    )
}

/**
 * DA-0420b: our own fast-scroll handle at the right edge, while the list moves and one second after. It only shows on a
 * long list; its touch area is 48 wide at the handle's height, and it stays out of Android's back gesture.
 */
@Composable
internal fun FastScrollHandle(
    visible: Boolean,
    fraction: Float,
    onFraction: (Float) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (!visible) return
    val latestFraction by rememberUpdatedState(fraction)
    val latestCall by rememberUpdatedState(onFraction)
    val dragAt = remember { floatArrayOf(0f) }
    BoxWithConstraints(modifier.fillMaxHeight().width(48.dp)) {
        val travel = (maxHeight - 48.dp).coerceAtLeast(0.dp)
        val trackPx = with(LocalDensity.current) { travel.toPx() }
        Box(
            Modifier
                .align(Alignment.TopEnd)
                .offset(y = travel * fraction.coerceIn(0f, 1f))
                .size(48.dp)
                .systemGestureExclusion()
                .pointerInput(trackPx) {
                    detectVerticalDragGestures(
                        onDragStart = { dragAt[0] = latestFraction },
                        onVerticalDrag = { change, amount ->
                            change.consume()
                            if (trackPx > 0f) {
                                dragAt[0] = (dragAt[0] + amount / trackPx).coerceIn(0f, 1f)
                                latestCall(dragAt[0])
                            }
                        },
                    )
                },
            contentAlignment = Alignment.CenterEnd,
        ) {
            Box(
                Modifier
                    .padding(end = 7.dp)
                    .width(4.dp)
                    .height(36.dp)
                    .background(Ak.colors.ink3, RoundedCornerShape(2.dp)),
            )
        }
    }
}
