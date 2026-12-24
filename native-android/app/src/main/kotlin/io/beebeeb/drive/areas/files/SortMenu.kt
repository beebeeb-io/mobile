package io.beebeeb.drive.areas.files

import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import io.beebeeb.drive.core.FileSort
import io.beebeeb.drive.core.FolderView
import io.beebeeb.kit.AIcon
import io.beebeeb.kit.Ak
import io.beebeeb.kit.AkIcon
import io.beebeeb.kit.AkSize

/**
 * DA-0404: the sort menu, under the sort button on the side of the screen, its right edge where the sort button's ends.
 * A choice sorts at once and the menu stays open: only a tap outside it or back closes it.
 */
@Composable
internal fun SortMenuAnchor(
    open: Boolean,
    view: FolderView,
    onPick: (FolderView) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(modifier) {
        if (open) {
            val density = LocalDensity.current
            val place = remember(density) { SortPlace(density, 60.dp) }
            Popup(
                popupPositionProvider = place,
                onDismissRequest = onDismiss,
                properties = PopupProperties(focusable = true),
            ) {
                SortMenuCard(view = view, onPick = onPick)
            }
        }
    }
}

/** Under the anchor, its right edge 64 from the anchor's right edge (the sort button sits 16 + 48 from there). */
private class SortPlace(private val density: Density, private val rightEdge: Dp) : PopupPositionProvider {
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
private fun SortMenuCard(view: FolderView, onPick: (FolderView) -> Unit) {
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
            SortHead(stringResource(R.string.files_sort_by))
            Column(Modifier.selectableGroup()) {
                SortOption(stringResource(R.string.files_sort_name), view.sort == FileSort.Name) {
                    onPick(view.copy(sort = FileSort.Name, reversed = false))
                }
                SortOption(stringResource(R.string.files_sort_date), view.sort == FileSort.Modified) {
                    onPick(view.copy(sort = FileSort.Modified, reversed = false))
                }
                SortOption(stringResource(R.string.files_sort_size), view.sort == FileSort.Size) {
                    onPick(view.copy(sort = FileSort.Size, reversed = false))
                }
                SortOption(stringResource(R.string.files_sort_type), view.sort == FileSort.Kind) {
                    onPick(view.copy(sort = FileSort.Kind, reversed = false))
                }
            }
            SortLine()
            SortHead(stringResource(R.string.files_order))
            Column(Modifier.selectableGroup()) {
                SortOption(stringResource(forwardLabel(view.sort)), !view.reversed) {
                    onPick(view.copy(reversed = false))
                }
                SortOption(stringResource(backwardLabel(view.sort)), view.reversed) {
                    onPick(view.copy(reversed = true))
                }
            }
            SortLine()
            FoldersFirst(view.foldersFirst) { onPick(view.copy(foldersFirst = it)) }
        }
    }
}

private fun forwardLabel(sort: FileSort): Int = when (sort) {
    FileSort.Modified -> R.string.files_order_newest
    FileSort.Size -> R.string.files_order_largest
    FileSort.Name, FileSort.Kind -> R.string.files_order_az
}

private fun backwardLabel(sort: FileSort): Int = when (sort) {
    FileSort.Modified -> R.string.files_order_oldest
    FileSort.Size -> R.string.files_order_smallest
    FileSort.Name, FileSort.Kind -> R.string.files_order_za
}

@Composable
private fun SortHead(label: String) {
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
private fun SortLine() {
    Box(
        Modifier
            .padding(vertical = 8.dp)
            .fillMaxWidth()
            .height(AkSize.line)
            .background(Ak.colors.line),
    )
}

@Composable
private fun SortOption(label: String, chosen: Boolean, onClick: () -> Unit) {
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
private fun FoldersFirst(chosen: Boolean, onChange: (Boolean) -> Unit) {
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
        Text(stringResource(R.string.files_folders_first), color = Ak.colors.ink, style = Ak.type.body)
    }
}
