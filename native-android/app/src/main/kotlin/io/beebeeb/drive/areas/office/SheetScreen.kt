package io.beebeeb.drive.areas.office

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.webkit.MimeTypeMap
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import io.beebeeb.drive.R
import io.beebeeb.drive.areas.text.NewerVersionBanner
import io.beebeeb.drive.areas.text.OfficeReadOnlyDialog
import io.beebeeb.drive.areas.text.OpenElsewhereDialog
import io.beebeeb.drive.core.DriveError
import io.beebeeb.drive.core.FileItem
import io.beebeeb.drive.core.FileVersion
import io.beebeeb.drive.core.OfflineState
import io.beebeeb.drive.core.PreviewContent
import io.beebeeb.drive.core.Route
import io.beebeeb.drive.core.Router
import io.beebeeb.drive.core.Services
import io.beebeeb.drive.kit.FileActionsSheet
import io.beebeeb.drive.kit.StateButton
import io.beebeeb.drive.kit.StateButtonStyle
import io.beebeeb.drive.kit.StatePage
import io.beebeeb.drive.kit.formatSize
import io.beebeeb.drive.kit.unlocking
import io.beebeeb.drive.kit.words
import io.beebeeb.kit.ABar
import io.beebeeb.kit.ABarAction
import io.beebeeb.kit.AEmpty
import io.beebeeb.kit.AMenuItem
import io.beebeeb.kit.AScreen
import io.beebeeb.kit.ASeg
import io.beebeeb.kit.ASkeleton
import io.beebeeb.kit.Ak
import androidx.compose.foundation.layout.Arrangement
import io.beebeeb.kit.AkIcon
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private sealed interface SheetState {
    data object Loading : SheetState
    class Ready(val sheets: List<SheetGrid>) : SheetState
    data object OldFormat : SheetState
    data object TooLarge : SheetState
    data object Unreadable : SheetState
    class Failed(val words: String) : SheetState
}

/** Writes an exported copy and hands it to another app. False when nothing could take it. */
private suspend fun openCopy(context: Context, services: Services, item: FileItem): Boolean {
    val copies = runCatching {
        services.files.unlocking(item.id) { services.files.exportCopy(listOf(item.id), zip = false) }
    }.getOrNull().orEmpty()
    val file = copies.firstOrNull() ?: return false
    val ext = item.name.substringAfterLast('.', "").lowercase()
    val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
    return try {
        val uri = FileProvider.getUriForFile(context, context.packageName + ".fileprovider", file)
        val intent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, mime)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        context.startActivity(intent)
        true
    } catch (_: Exception) {
        false
    }
}

/**
 * Excel, to read (DA-1508, DA-1508b): the workbook's sheets as a grid, a tapped cell outlined with its whole value in
 * a line above the letters, the sheets in our segments above the gesture bar, and "View only on your phone". The file
 * is read with java.util.zip and XmlPullParser, saved results only; old .xls files show the page of DA-1517 with Open
 * in another app, and a file that unpacks to more than 200 MB is refused.
 */
@Composable
fun SheetScreen(
    item: FileItem,
    services: Services,
    router: Router,
    modifier: Modifier = Modifier,
    newer: FileVersion? = null,
    onShowNewer: () -> Unit = {},
    onBack: () -> Unit = { router.dismiss() },
) {
    val c = Ak.colors
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var state by remember(item.id) { mutableStateOf<SheetState>(SheetState.Loading) }
    var attempt by remember(item.id) { mutableIntStateOf(0) }
    var showEdit by remember(item.id) { mutableStateOf(false) }
    var confirmOpen by remember(item.id) { mutableStateOf(false) }
    var sheetIndex by remember(item.id) { mutableIntStateOf(0) }
    var actions by remember(item.id) { mutableStateOf(false) }

    LaunchedEffect(item.id, attempt) {
        state = SheetState.Loading
        state = try {
            val content = services.files.unlocking(item.id) { services.preview.open(item.id) }
            val file = (content as? PreviewContent.File)?.file
            if (file == null) {
                SheetState.Unreadable
            } else {
                withContext(Dispatchers.Default) {
                    when (val read = SheetReader.read(file, item.name)) {
                        is SheetRead.Ready -> SheetState.Ready(read.sheets)
                        SheetRead.OldFormat -> SheetState.OldFormat
                        SheetRead.TooLarge -> SheetState.TooLarge
                        SheetRead.Unreadable -> SheetState.Unreadable
                    }
                }
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Throwable) {
            val words = error.words
            if (error is DriveError && words == null) SheetState.Unreadable else SheetState.Failed(words ?: "")
        }
    }
    DisposableEffect(item.id) {
        onDispose { runCatching { services.preview.close(item.id) } }
    }

    val openOther = stringResource(R.string.text_open_another_app)
    val noApp = stringResource(R.string.text_no_app)
    val keeping = stringResource(R.string.text_keeping_on_phone)
    val copied = stringResource(R.string.text_file_name_copied)
    val offlineLabel = stringResource(
        if (item.offline == OfflineState.No) R.string.text_make_available_offline else R.string.text_remove_offline
    )
    val menu = listOf(
        AMenuItem(
            label = stringResource(R.string.text_more_actions),
            icon = AkIcon.MoreH,
            onClick = { actions = true },
        ),
        AMenuItem(
            label = offlineLabel,
            icon = AkIcon.DownloadCircle,
            onClick = {
                val keep = item.offline == OfflineState.No
                scope.launch {
                    if (runCatching { services.files.setOffline(item.id, keep) }.isSuccess) {
                        router.toast(if (keep) keeping else context.getString(R.string.actions_removed_phone))
                    }
                }
            },
        ),
        AMenuItem(label = stringResource(R.string.text_details), icon = AkIcon.Info, onClick = { router.present(Route.Details(item.id)) }),
        AMenuItem(
            label = stringResource(R.string.text_copy_name),
            icon = AkIcon.Copy,
            onClick = {
                context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText(null, item.name))
                router.toast(copied)
            },
        ),
    )

    AScreen(
        modifier = modifier,
        bar = {
            ABar(
                title = item.name,
                onBack = onBack,
                actions = listOf(
                    ABarAction(icon = AkIcon.Edit, label = stringResource(R.string.text_edit)) { showEdit = true },
                    ABarAction(icon = AkIcon.Share, label = stringResource(R.string.text_share)) { router.present(Route.Share(item.id)) },
                ),
                menu = menu,
            )
        },
        bottom = {
            val current = state as? SheetState.Ready
            if (current != null && current.sheets.isNotEmpty()) {
                SheetSegments(current.sheets, sheetIndex.coerceIn(0, current.sheets.lastIndex)) { sheetIndex = it }
            }
        },
        scroll = null,
    ) {
        Column(Modifier.fillMaxSize()) {
            NewerVersionBanner(version = newer, onShow = onShowNewer)
            when (val current = state) {
                SheetState.Loading -> Box(Modifier.fillMaxSize().padding(16.dp)) {
                    ASkeleton(rows = 8, modifier = Modifier.fillMaxSize())
                }
                is SheetState.Ready -> {
                    if (current.sheets.isEmpty()) {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            AEmpty(
                                icon = AkIcon.Sheet,
                                title = stringResource(R.string.sheet_empty_title),
                                text = stringResource(R.string.sheet_empty_book_text),
                            )
                        }
                    } else {
                        val grid = current.sheets.getOrElse(sheetIndex.coerceIn(0, current.sheets.lastIndex)) { current.sheets.first() }
                        Box(Modifier.fillMaxSize().background(c.surface)) {
                            SheetGridView(grid)
                        }
                    }
                }
                SheetState.OldFormat -> StatePage(
                    icon = AkIcon.Doc,
                    title = stringResource(R.string.sheet_older_title),
                    text = stringResource(
                        R.string.sheet_older_body,
                        item.name,
                        formatSize(item.size),
                        stringResource(R.string.sheet_older_kind),
                    ),
                    actions = {
                        StateButton(
                            title = openOther,
                            style = StateButtonStyle.Amber,
                            onClick = { confirmOpen = true },
                        )
                        if (item.offline == OfflineState.No) {
                            StateButton(
                                title = offlineLabel,
                                style = StateButtonStyle.Glass,
                                onClick = {
                                    scope.launch {
                                        if (runCatching { services.files.setOffline(item.id, true) }.isSuccess) router.toast(keeping)
                                    }
                                },
                            )
                        }
                    },
                    modifier = Modifier.fillMaxSize(),
                )
                SheetState.TooLarge -> StatePage(
                    icon = AkIcon.Doc,
                    title = stringResource(R.string.sheet_too_large_title),
                    text = stringResource(R.string.sheet_too_large_text, item.name),
                    actions = {
                        StateButton(
                            title = openOther,
                            style = StateButtonStyle.Amber,
                            onClick = { confirmOpen = true },
                        )
                    },
                    modifier = Modifier.fillMaxSize(),
                )
                SheetState.Unreadable -> StatePage(
                    icon = AkIcon.Warn,
                    title = stringResource(R.string.sheet_unreadable_title),
                    text = stringResource(R.string.sheet_unreadable_text),
                    actions = {
                        StateButton(
                            title = openOther,
                            style = StateButtonStyle.Amber,
                            onClick = { confirmOpen = true },
                        )
                        StateButton(
                            title = stringResource(R.string.kit_try_again),
                            style = StateButtonStyle.Glass,
                            onClick = { attempt += 1 },
                        )
                    },
                    modifier = Modifier.fillMaxSize(),
                )
                is SheetState.Failed -> StatePage(
                    icon = AkIcon.Warn,
                    title = stringResource(R.string.kit_could_not_load),
                    text = current.words,
                    actions = {
                        StateButton(
                            title = stringResource(R.string.kit_try_again),
                            style = StateButtonStyle.Amber,
                            onClick = { attempt += 1 },
                        )
                    },
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
    }

    if (showEdit) {
        OfficeReadOnlyDialog(
            onDismiss = { showEdit = false },
            onOpenElsewhere = {
                showEdit = false
                confirmOpen = true
            },
        )
    }
    if (confirmOpen) {
        OpenElsewhereDialog(
            onDismiss = { confirmOpen = false },
            onOpen = {
                confirmOpen = false
                scope.launch {
                    if (!openCopy(context, services, item)) router.toast(noApp)
                }
            },
        )
    }
    if (actions) {
        FileActionsSheet(
            item = item,
            services = services,
            router = router,
            onDismiss = { actions = false },
            scope = scope,
            onOpen = {},
        )
    }
}

/** The sheet names in our segments above the gesture bar, with "View only on your phone" that scrolls away when they don't fit. */
@Composable
private fun SheetSegments(sheets: List<SheetGrid>, index: Int, onSelect: (Int) -> Unit) {
    val c = Ak.colors
    val scroll = rememberScrollState()
    BoxWithConstraints(Modifier.fillMaxWidth().background(c.surface)) {
        val least = maxWidth - 32.dp
        Row(Modifier.fillMaxWidth().horizontalScroll(scroll)) {
            Row(
                Modifier
                    .widthIn(min = least)
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ASeg(
                    items = sheets.map { it.name },
                    selected = index,
                    onSelect = onSelect,
                )
                Spacer(Modifier.width(12.dp))
                Text(
                    text = stringResource(R.string.sheet_view_only),
                    style = Ak.type.cap,
                    color = c.sub,
                    maxLines = 1,
                )
            }
        }
    }
}
