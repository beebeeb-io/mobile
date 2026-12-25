package io.beebeeb.drive.areas.shared

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import io.beebeeb.drive.R
import io.beebeeb.kit.AIcon
import io.beebeeb.kit.Ak
import io.beebeeb.kit.AkIcon
import io.beebeeb.kit.AkSize

/**
 * DA-0404 for the Shared lists: the sort menu under the sort button on the side of the screen, its right edge where
 * the sort button's ends. A choice sorts at once and the menu stays open: only a tap outside it or back closes it.
 */
@Composable
internal fun SharedSortAnchor(
    open: Boolean,
    sort: SharedSort,
    order: SortOrder,
    foldersFirst: Boolean,
    onPick: (SharedSort, SortOrder, Boolean) -> Unit,
    onDismiss: () -> Unit,
    onFolderActivity: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    Box(modifier) {
        if (open) {
            val density = LocalDensity.current
            val place = remember(density) { SharedSortPlace(density, 60.dp) }
            Popup(
                popupPositionProvider = place,
                onDismissRequest = onDismiss,
                properties = PopupProperties(focusable = true),
            ) {
                SharedSortCard(
                    sort = sort,
                    order = order,
                    foldersFirst = foldersFirst,
                    onPick = onPick,
                    onFolderActivity = onFolderActivity,
                )
            }
        }
    }
}

/** Under the anchor, its right edge 64 from the anchor's right edge (the sort button sits 16 + 48 from there). */
private class SharedSortPlace(private val density: Density, private val rightEdge: Dp) : PopupPositionProvider {
    override fun calculatePosition(
        anchorBounds: IntRect,
        windowSize: IntSize,
        layoutDirection: LayoutDirection,
        popupContentSize: IntSize,
    ): IntOffset {
        return with(density) {
            val x = (anchorBounds.right - rightEdge.roundToPx() - popupContentSize.width).coerceAtLeast(0)
            val y = anchorBounds.bottom + 4.dp.roundToPx()
            IntOffset(x, y)
        }
    }
}

@Composable
private fun SharedSortCard(
    sort: SharedSort,
    order: SortOrder,
    foldersFirst: Boolean,
    onPick: (SharedSort, SortOrder, Boolean) -> Unit,
    onFolderActivity: (() -> Unit)?,
) {
    val c = Ak.colors
    val shape = RoundedCornerShape(AkSize.cornerSheet)
    Box {
        Column(
            Modifier
                .width(216.dp)
                .shadow(10.dp, shape)
                .background(c.raise, shape)
                .border(AkSize.line, c.line, shape)
                .padding(vertical = 8.dp),
        ) {
            SharedSortHead(stringResource(R.string.shared_sort_by))
            Column(Modifier.selectableGroup()) {
                SharedSortOption(stringResource(R.string.shared_date_changed), sort == SharedSort.Modified) {
                    onPick(SharedSort.Modified, defaultOrder(SharedSort.Modified), foldersFirst)
                }
                SharedSortOption(stringResource(R.string.shared_name), sort == SharedSort.Name) {
                    onPick(SharedSort.Name, defaultOrder(SharedSort.Name), foldersFirst)
                }
                SharedSortOption(stringResource(R.string.shared_size), sort == SharedSort.Size) {
                    onPick(SharedSort.Size, defaultOrder(SharedSort.Size), foldersFirst)
                }
                SharedSortOption(stringResource(R.string.shared_type), sort == SharedSort.Kind) {
                    onPick(SharedSort.Kind, defaultOrder(SharedSort.Kind), foldersFirst)
                }
            }
            SharedSortLine()
            SharedSortHead(stringResource(R.string.shared_order))
            Column(Modifier.selectableGroup()) {
                SharedSortOption(stringResource(orderLabelRes(sort, SortOrder.Normal)), order == SortOrder.Normal) {
                    onPick(sort, SortOrder.Normal, foldersFirst)
                }
                SharedSortOption(stringResource(orderLabelRes(sort, SortOrder.Reverse)), order == SortOrder.Reverse) {
                    onPick(sort, SortOrder.Reverse, foldersFirst)
                }
            }
            SharedSortLine()
            SharedFoldersFirst(foldersFirst) { onPick(sort, order, it) }
            if (onFolderActivity != null) {
                SharedSortLine()
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(role = Role.Button, onClick = onFolderActivity)
                        .heightIn(min = AkSize.touch)
                        .padding(horizontal = 16.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(stringResource(R.string.shared_folder_activity), color = Ak.colors.ink, style = Ak.type.body)
                }
            }
        }
    }
}

@Composable
private fun SharedSortHead(label: String) {
    Text(
        text = label,
        modifier = Modifier
            .padding(start = 16.dp, top = 8.dp, end = 16.dp, bottom = 4.dp)
            .semantics { heading() },
        color = Ak.colors.sub,
        style = Ak.type.cap.copy(fontWeight = FontWeight.SemiBold),
    )
}

@Composable
private fun SharedSortLine() {
    Box(
        Modifier
            .padding(vertical = 8.dp)
            .fillMaxWidth()
            .height(AkSize.line)
            .background(Ak.colors.line),
    )
}

@Composable
private fun SharedSortOption(label: String, chosen: Boolean, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .selectable(selected = chosen, role = Role.RadioButton, onClick = onClick)
            .heightIn(min = AkSize.touch)
            .padding(horizontal = 16.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (chosen) {
            AIcon(AkIcon.Check, tint = Ak.colors.ink)
        } else {
            Spacer(Modifier.size(24.dp))
        }
        Text(label, color = Ak.colors.ink, style = Ak.type.body)
    }
}

@Composable
private fun SharedFoldersFirst(chosen: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .toggleable(value = chosen, role = Role.Checkbox, onValueChange = onChange)
            .heightIn(min = AkSize.touch)
            .padding(horizontal = 16.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (chosen) {
            AIcon(AkIcon.Check, tint = Ak.colors.ink)
        } else {
            Spacer(Modifier.size(24.dp))
        }
        Text(stringResource(R.string.shared_folders_first), color = Ak.colors.ink, style = Ak.type.body)
    }
}
