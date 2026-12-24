package io.beebeeb.drive.areas.office

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.webkit.MimeTypeMap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.core.content.FileProvider
import io.beebeeb.drive.R
import io.beebeeb.drive.areas.text.OfficeReadOnlyDialog
import io.beebeeb.drive.areas.text.OpenElsewhereDialog
import io.beebeeb.drive.core.FileItem
import io.beebeeb.drive.core.FileKind
import io.beebeeb.drive.core.Router
import io.beebeeb.drive.core.Services
import io.beebeeb.drive.kit.StatePage
import io.beebeeb.drive.kit.unlocking
import io.beebeeb.kit.ABar
import io.beebeeb.kit.ABarAction
import io.beebeeb.kit.ASkeleton
import io.beebeeb.kit.Ak
import io.beebeeb.kit.AkIcon
import io.beebeeb.kit.AkSize
import io.beebeeb.kit.AMenuItem
import kotlinx.coroutines.launch
import java.util.Locale

/** What this phone can show of an office file: Word, slides, the older formats, or nothing. */
internal enum class OfficeView { Docx, Pptx, OldOffice, Unsupported }

internal fun officeViewOf(item: FileItem): OfficeView {
    val ext = item.name.substringAfterLast('.', "").lowercase()
    return when (ext) {
        "docx" -> OfficeView.Docx
        "pptx" -> OfficeView.Pptx
        "doc", "ppt", "xls" -> OfficeView.OldOffice
        else -> when (item.kind) {
            FileKind.Word -> OfficeView.Docx
            FileKind.Powerpoint -> OfficeView.Pptx
            else -> OfficeView.Unsupported
        }
    }
}

/** The paper and ink of a document page: white with the same dark ink in both themes, as the design's sheet. */
internal val PaperInk = Color(0xFF1C1917)
internal val PaperInk2 = Color(0xFF57534E)
internal val PaperLine = Color(0xFFE7E5E4)

internal fun paperHex(color: Color): String = String.format(Locale.ROOT, "#%06X", 0xFFFFFF and color.toArgb())

/** Back, name, Edit (pencil), Share and the three dots that open Details. */
@Composable
internal fun OfficeBar(
    title: String,
    onBack: () -> Unit,
    onEdit: () -> Unit,
    onShare: () -> Unit,
    onDetails: () -> Unit,
) {
    ABar(
        title = title,
        onBack = onBack,
        actions = listOf(
            ABarAction(AkIcon.Edit, label = stringResource(R.string.text_edit), onClick = onEdit),
            ABarAction(AkIcon.Share, label = stringResource(R.string.text_share), onClick = onShare),
        ),
        menu = listOf(
            AMenuItem(
                label = stringResource(R.string.text_details),
                icon = AkIcon.Info,
                onClick = onDetails,
            ),
        ),
    )
}

/** Edit asks where to edit (DA-1510); "Open in another app" confirms, then hands a copy to the system. */
@Composable
internal fun OfficeReadDialogs(
    item: FileItem,
    services: Services,
    router: Router,
    askEdit: Boolean,
    askOpen: Boolean,
    onAskEdit: (Boolean) -> Unit,
    onAskOpen: (Boolean) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    if (askEdit) {
        OfficeReadOnlyDialog(
            onDismiss = { onAskEdit(false) },
            onOpenElsewhere = {
                onAskEdit(false)
                onAskOpen(true)
            },
        )
    }
    if (askOpen) {
        OpenElsewhereDialog(
            onDismiss = { onAskOpen(false) },
            onOpen = {
                onAskOpen(false)
                scope.launch { openOfficeCopy(context, services, item, router) }
            },
        )
    }
}

/** A message in the middle of the screen, with its own buttons. */
@Composable
internal fun OfficeMessage(
    icon: AkIcon,
    title: String,
    text: String,
    modifier: Modifier = Modifier,
    actions: (@Composable ColumnScope.() -> Unit)? = null,
) {
    StatePage(
        icon = icon,
        title = title,
        modifier = modifier.fillMaxSize(),
        text = text,
        actions = actions,
    )
}

@Composable
internal fun OfficeSkeleton(modifier: Modifier = Modifier) {
    val c = Ak.colors
    Box(modifier.fillMaxSize().background(c.tile).padding(AkSize.gutter)) {
        ASkeleton(rows = 6, modifier = Modifier.fillMaxWidth())
    }
}

/** Gives the system an exported copy of the file, mounted for reading only, and lets an app open it. */
internal suspend fun openOfficeCopy(context: Context, services: Services, item: FileItem, router: Router) {
    val noApp = context.getString(R.string.text_no_app)
    val copies = runCatching {
        services.files.unlocking(item.id) { services.files.exportCopy(listOf(item.id), zip = false) }
    }.getOrNull().orEmpty()
    val file = copies.firstOrNull()
    if (file == null) {
        router.toast(noApp)
        return
    }
    val ext = item.name.substringAfterLast('.', "").lowercase()
    try {
        val uri = FileProvider.getUriForFile(context, context.packageName + ".fileprovider", file)
        val intent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, officeMime(ext))
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
    } catch (_: ActivityNotFoundException) {
        router.toast(noApp)
    } catch (_: Exception) {
        router.toast(noApp)
    }
}

private fun officeMime(ext: String): String = when (ext) {
    "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
    "pptx" -> "application/vnd.openxmlformats-officedocument.presentationml.presentation"
    "doc" -> "application/msword"
    "ppt" -> "application/vnd.ms-powerpoint"
    else -> MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
}
