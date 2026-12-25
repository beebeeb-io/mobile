package io.beebeeb.drive.areas.viewer

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.beebeeb.drive.R
import io.beebeeb.drive.core.AppTab
import io.beebeeb.drive.core.FileDetails
import io.beebeeb.drive.core.FileItem
import io.beebeeb.drive.core.FileKind
import io.beebeeb.drive.core.MediaInfo
import io.beebeeb.drive.core.Route
import io.beebeeb.drive.core.Router
import io.beebeeb.drive.core.Services
import io.beebeeb.drive.kit.LoadView
import io.beebeeb.drive.kit.VersionsBody
import io.beebeeb.drive.kit.clockTime
import io.beebeeb.drive.kit.dayText
import io.beebeeb.drive.kit.formatSize
import io.beebeeb.drive.kit.label
import io.beebeeb.kit.AList
import io.beebeeb.kit.ARow
import io.beebeeb.kit.ASheet
import io.beebeeb.drive.kit.unlocking

@Composable
fun MediaDetailsSheet(
    item: FileItem,
    info: MediaInfo?,
    raw: RawFound?,
    services: Services,
    router: Router,
    onDismiss: () -> Unit,
    onOpenVersion: (java.io.File) -> Unit,
) {
    LoadView(
        online = services.system.online,
        rows = 8,
        load = { services.files.unlocking(item.id) { services.files.details(item.id) } },
    ) { details ->
        var versions by remember { mutableStateOf(false) }
        ASheet(
            onDismiss = onDismiss,
            title = if (versions) stringResource(R.string.viewer_version_history) else stringResource(R.string.viewer_details),
            sub = if (versions) item.name else item.kind.label(),
        ) {
            if (versions) {
                Column(
                    modifier = Modifier.padding(bottom = 8.dp),
                    verticalArrangement = Arrangement.Top,
                ) {
                    VersionsBody(
                        details = details,
                        files = services.files,
                        router = router,
                        onOpenVersion = onOpenVersion,
                    )
                }
            } else {
                MediaDetailsRows(
                    item = item,
                    info = info,
                    raw = raw,
                    details = details,
                    router = router,
                    onVersions = { versions = true },
                )
            }
        }
    }
}

@Composable
private fun MediaDetailsRows(
    item: FileItem,
    info: MediaInfo?,
    raw: RawFound?,
    details: FileDetails,
    router: Router,
    onVersions: () -> Unit,
) {
    val at = info?.taken ?: item.modified
    val taken = if (at != null) at.dayText() + ", " + at.clockTime() else null
    val size = formatSize(item.size)
    val width = info?.width
    val height = info?.height
    val sizeValue = if (width != null && height != null) {
        stringResource(R.string.viewer_size_value, width, height, size)
    } else {
        size
    }
    val preview = info?.preview?.takeIf { it.isNotBlank() }
    val previewBytes = info?.previewBytes
    val previewValue: String? = when {
        item.kind == FileKind.Raw && raw != null && raw.width > 0 && raw.height > 0 ->
            stringResource(R.string.viewer_camera_own, raw.width, raw.height)
        preview != null && previewBytes != null ->
            stringResource(R.string.viewer_preview_value, preview, formatSize(previewBytes))
        preview != null -> preview
        else -> null
    }
    val wherePath = details.path
    val whereValue = if (wherePath.isNotEmpty()) {
        stringResource(R.string.viewer_files) + " / " + wherePath.joinToString(" / ") { it.name }
    } else {
        stringResource(R.string.viewer_files)
    }
    val versionCount = details.versions.size
    AList {
        if (taken != null) {
            item {
                ARow(title = stringResource(R.string.viewer_taken), value = taken, wrap = true)
            }
        }
        info?.from?.let { from ->
            item {
                ARow(title = stringResource(R.string.viewer_from), value = from, wrap = true)
            }
        }
        info?.camera?.let { camera ->
            item {
                ARow(title = stringResource(R.string.viewer_camera), value = camera, wrap = true)
            }
        }
        if (item.kind == FileKind.Raw) {
            info?.lens?.let { lens ->
                item {
                    ARow(title = stringResource(R.string.viewer_lens), value = lens, wrap = true)
                }
            }
            info?.exposure?.let { exposure ->
                item {
                    ARow(title = stringResource(R.string.viewer_exposure), value = exposure, wrap = true)
                }
            }
            info?.focalLength?.let { focal ->
                item {
                    ARow(title = stringResource(R.string.viewer_focal_length), value = focal, wrap = true)
                }
            }
        }
        item {
            ARow(title = stringResource(R.string.viewer_size), value = sizeValue, wrap = true)
        }
        if (previewValue != null) {
            item {
                ARow(title = stringResource(R.string.viewer_preview), value = previewValue, wrap = true)
            }
        }
        item {
            ARow(
                title = stringResource(R.string.viewer_where),
                value = whereValue,
                wrap = true,
                onClick = {
                    router.clearPresented()
                    router.setPath(AppTab.Files, details.path.map { Route.Folder(it.id) })
                    router.setTab(AppTab.Files)
                },
            )
        }
        item {
            ARow(
                title = stringResource(R.string.viewer_version_history),
                value = pluralStringResource(R.plurals.viewer_versions_count, versionCount, versionCount),
                onClick = onVersions,
            )
        }
    }
}
