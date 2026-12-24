package io.beebeeb.drive.areas.photos

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import io.beebeeb.drive.R
import io.beebeeb.drive.core.FileID
import io.beebeeb.drive.core.PhotoSection
import io.beebeeb.drive.core.PhotoSource
import io.beebeeb.drive.core.PhotosService
import io.beebeeb.kit.ABarAction
import io.beebeeb.kit.AMenuItem
import io.beebeeb.kit.ASelBar
import io.beebeeb.kit.AkIcon

/** The bar while photos are selected: share, offline, trash, and a menu with move and select all. */
@Composable
internal fun PhotosSelectBar(
    count: Int,
    sub: String,
    canShare: Boolean,
    onClose: () -> Unit,
    onShare: () -> Unit,
    onOffline: () -> Unit,
    onTrash: () -> Unit,
    onMove: () -> Unit,
    onSelectAll: () -> Unit,
) {
    ASelBar(
        count = count,
        onClose = onClose,
        sub = sub,
        actions = listOf(
            ABarAction(AkIcon.Share, stringResource(R.string.photos_share), enabled = canShare, onClick = onShare),
            ABarAction(AkIcon.DownloadCircle, stringResource(R.string.photos_offline), onClick = onOffline),
            ABarAction(AkIcon.Trash, stringResource(R.string.photos_trash), onClick = onTrash),
        ),
        menu = listOf(
            AMenuItem(label = stringResource(R.string.photos_move_title), icon = AkIcon.Move, onClick = onMove),
            AMenuItem(label = stringResource(R.string.photos_select_all), icon = AkIcon.Select, onClick = onSelectAll),
        ),
    )
}

/** Every photo of the source, across all days, for Select all. */
internal suspend fun allPhotoIDs(photos: PhotosService, source: PhotoSource, sections: List<PhotoSection>): Set<FileID> {
    val ids = linkedSetOf<FileID>()
    for (section in sections) {
        var after: String? = null
        var guard = 0
        while (guard++ < 10_000) {
            val page = photos.photos(section, source, after)
            page.items.forEach { ids.add(it.id) }
            val next = page.next
            if (next == null || next == after) break
            after = next
        }
    }
    return ids
}
