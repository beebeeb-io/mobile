package io.beebeeb.drive.kit

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import io.beebeeb.drive.R
import io.beebeeb.drive.core.AppTab
import io.beebeeb.drive.core.FileDetails
import io.beebeeb.drive.core.FileItem
import io.beebeeb.drive.core.OfflineState
import io.beebeeb.drive.core.Route
import io.beebeeb.drive.core.Router
import io.beebeeb.drive.core.Services
import io.beebeeb.kit.AGroup
import io.beebeeb.kit.AList
import io.beebeeb.kit.ALead
import io.beebeeb.kit.ARow
import io.beebeeb.kit.ASheet
import java.io.File

/**
 * DA-0411: Details of a file or folder. Rows stand in a group, name on the left and value on the right. Where and
 * Version history are buttons; Version history takes the place of this sheet and closing it returns to the list.
 */
@Composable
fun FileDetailsSheet(
    item: FileItem,
    services: Services,
    router: Router,
    onDismiss: () -> Unit,
    onOpenVersion: (File) -> Unit,
) {
    val files = services.files
    LoadView(online = services.system.online, rows = 6, load = {
        files.unlocking(item.id) { files.details(item.id) }
    }) { details ->
        var showVersions by remember(details.item.id) { mutableStateOf(false) }
        val versionsTitle = stringResource(R.string.actions_versions_title)
        val title = if (showVersions) versionsTitle else stringResource(R.string.actions_details)
        val count = details.versions.size
        val sub = if (showVersions) {
            stringResource(
                R.string.actions_version_sub,
                details.item.name,
                pluralStringResource(R.plurals.actions_versions_count, count, count),
            )
        } else {
            null
        }
        ASheet(onDismiss = onDismiss, title = title, sub = sub) {
            if (showVersions) {
                VersionsBody(details = details, files = files, router = router, onOpenVersion = onOpenVersion)
            } else {
                DetailsBody(details = details, router = router, onOpenVersions = { showVersions = true })
            }
        }
    }
}

@Composable
private fun DetailsBody(
    details: FileDetails,
    router: Router,
    onOpenVersions: () -> Unit,
) {
    val item = details.item
    val size = stringResource(R.string.actions_size)
    val changed = stringResource(R.string.actions_changed)
    val added = stringResource(R.string.actions_added)
    val where = stringResource(R.string.actions_where)
    val onPhone = stringResource(R.string.actions_on_phone)
    val encrypted = stringResource(R.string.actions_encrypted)
    val versions = stringResource(R.string.actions_versions)
    val yes = stringResource(R.string.actions_yes)
    val no = stringResource(R.string.actions_no)
    val filesName = stringResource(R.string.actions_files)
    val place = if (details.path.isEmpty()) filesName else details.path.joinToString(" / ") { it.name }
    val count = details.versions.size

    AList {
        item {
            ARow(
                title = item.name,
                lead = ALead.Tile(item.symbol),
                sub = item.kind.label(),
                wrap = true,
            )
        }
    }
    AGroup {
        if (!item.isFolder) {
            item { ARow(title = size, value = formatSize(item.size)) }
        }
        item { ARow(title = changed, value = item.modified?.detailText() ?: stringResource(R.string.actions_no)) }
        item { ARow(title = added, value = item.created?.detailText() ?: stringResource(R.string.actions_no)) }
        item {
            ARow(
                title = where,
                value = place,
                wrap = true,
                onClick = {
                    router.clearPresented()
                    router.setPath(AppTab.Files, details.path.map { Route.Folder(it.id) })
                    router.setTab(AppTab.Files)
                },
            )
        }
        item { ARow(title = onPhone, value = if (item.offline is OfflineState.Ready) yes else no) }
        item { ARow(title = encrypted, value = stringResource(R.string.actions_encrypted_value)) }
        if (!item.isFolder) {
            item {
                ARow(
                    title = versions,
                    value = pluralStringResource(R.plurals.actions_versions_count, count, count),
                    onClick = onOpenVersions,
                )
            }
        }
    }
}
