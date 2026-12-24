package io.beebeeb.drive.areas.viewer

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.beebeeb.drive.R
import io.beebeeb.drive.core.FileID
import io.beebeeb.drive.core.FileItem
import io.beebeeb.drive.core.MediaInfo
import io.beebeeb.drive.core.Router
import io.beebeeb.drive.core.Services
import io.beebeeb.drive.kit.FolderPickerSheet
import io.beebeeb.drive.kit.NameDialog
import io.beebeeb.kit.ADialog
import io.beebeeb.kit.ADialogAction
import io.beebeeb.kit.AMenu
import io.beebeeb.kit.AMenuItem
import io.beebeeb.kit.AkIcon

@Composable
fun ViewerOverlays(
    entries: List<FileItem>,
    infos: Map<FileID, MediaInfo>,
    raw: Map<FileID, RawFound>,
    services: Services,
    router: Router,
    detailsFor: FileID?,
    renameFor: FileID?,
    moveFor: FileID?,
    protectedFor: FileItem?,
    phoneMenuFor: FileID?,
    protectedText: String,
    onDetailsDismiss: () -> Unit,
    onOpenVersion: (java.io.File) -> Unit,
    onRenameDismiss: () -> Unit,
    onRenamed: (FileID) -> Unit,
    onMoveDismiss: () -> Unit,
    onMove: (FileID, FileID?, String) -> Unit,
    onProtectedSettings: () -> Unit,
    onProtectedDismiss: () -> Unit,
    onPhoneMenuDismiss: () -> Unit,
    onRemovePhone: (FileItem) -> Unit,
) {
    detailsFor?.let { id ->
        val item = entries.firstOrNull { it.id == id }
        if (item != null) {
            MediaDetailsSheet(
                item = item,
                info = infos[id],
                raw = raw[id],
                services = services,
                router = router,
                onDismiss = onDetailsDismiss,
                onOpenVersion = onOpenVersion,
            )
        }
    }
    renameFor?.let { id ->
        val item = entries.firstOrNull { it.id == id }
        if (item != null) {
            NameDialog(
                title = stringResource(R.string.viewer_rename_title),
                action = stringResource(R.string.viewer_rename_title),
                initial = item.name,
                folder = item.parent,
                isFolder = false,
                transfers = services.transfers,
                onDismiss = onRenameDismiss,
                onDone = { onRenamed(id) },
                original = item.name,
                contextItem = item,
                protectedMessage = protectedText,
                onSave = { name -> services.files.rename(item.id, name) },
            )
        }
    }
    moveFor?.let { id ->
        val item = entries.firstOrNull { it.id == id }
        if (item != null) {
            FolderPickerSheet(
                title = stringResource(R.string.viewer_move_title),
                verb = stringResource(R.string.viewer_move_verb),
                moving = listOf(item),
                from = item,
                services = services,
                onDismiss = onMoveDismiss,
                onPick = { pick, name ->
                    onMoveDismiss()
                    onMove(item.id, pick.id, name)
                },
            )
        }
    }
    protectedFor?.let {
        ADialog(
            title = stringResource(R.string.actions_protected_title),
            text = protectedText,
            icon = AkIcon.Lock,
            onDismiss = onProtectedDismiss,
            actions = listOf(
                ADialogAction(label = stringResource(R.string.actions_open_settings), onClick = onProtectedSettings),
                ADialogAction(label = stringResource(R.string.actions_ok), onClick = onProtectedDismiss),
            ),
        )
    }
    if (phoneMenuFor != null) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
            AMenu(
                expanded = true,
                onDismiss = onPhoneMenuDismiss,
                items = listOf(
                    AMenuItem(
                        label = stringResource(R.string.viewer_remove_phone),
                        icon = AkIcon.CloudOff,
                        onClick = {
                            val item = entries.firstOrNull { it.id == phoneMenuFor }
                            onPhoneMenuDismiss()
                            if (item != null) onRemovePhone(item)
                        },
                    ),
                ),
                modifier = Modifier.padding(bottom = 96.dp),
            )
        }
    }
}
