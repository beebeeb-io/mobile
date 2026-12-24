package io.beebeeb.drive.areas.document

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.beebeeb.drive.R
import io.beebeeb.drive.areas.archive.ArchiveScreen
import io.beebeeb.drive.areas.office.DocxScreen
import io.beebeeb.drive.areas.office.PptxScreen
import io.beebeeb.drive.areas.office.SheetScreen
import io.beebeeb.drive.areas.pdf.PdfScreen
import io.beebeeb.drive.areas.text.EditorScreen
import io.beebeeb.drive.areas.text.OpenElsewhereDialog
import io.beebeeb.drive.areas.text.TextScreen
import io.beebeeb.drive.areas.viewer.mimeOf
import io.beebeeb.drive.areas.viewer.openWith
import io.beebeeb.drive.core.DriveError
import io.beebeeb.drive.core.FileID
import io.beebeeb.drive.core.FileItem
import io.beebeeb.drive.core.FileKind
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
import io.beebeeb.drive.kit.UnreadableState
import io.beebeeb.drive.kit.formatSize
import io.beebeeb.drive.kit.unlocking
import io.beebeeb.drive.kit.uploadParts
import io.beebeeb.drive.kit.words
import io.beebeeb.kit.ABar
import io.beebeeb.kit.ABarAction
import io.beebeeb.kit.AProgress
import io.beebeeb.kit.AScreen
import io.beebeeb.kit.ASkeleton
import io.beebeeb.kit.AkIcon
import io.beebeeb.kit.AkSize
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

/** The viewer a file of this kind opens in. */
internal enum class ViewerKind { Text, Archive, Pdf, Word, Powerpoint, Excel, None }

private sealed interface OpenState {
    data object Opening : OpenState
    data class Ready(val content: PreviewContent) : OpenState
    data class Failed(val error: Throwable) : OpenState
}

private enum class FailureKind { TooLarge, Offline, Locked, Unreadable }

/** One gigabyte is kept spare next to a decrypted copy (DA-1517). */
private const val SPARE_BYTES = 1L shl 30

private val TEXT_EXTS = setOf(
    "txt", "text", "md", "markdown", "csv", "tsv", "json", "log",
    "html", "htm", "xml", "yaml", "yml", "ini", "cfg", "conf",
)

/** The viewer for a kind of file, by its name first and its kind when the name says nothing. */
internal fun viewerOf(item: FileItem): ViewerKind {
    val ext = item.name.substringAfterLast('.', "").lowercase()
    return when (ext) {
        "pdf" -> ViewerKind.Pdf
        "doc", "docx" -> ViewerKind.Word
        "ppt", "pptx" -> ViewerKind.Powerpoint
        "xls", "xlsx" -> ViewerKind.Excel
        "csv", "tsv" -> ViewerKind.Text
        "zip", "7z", "rar", "tar", "gz", "tgz", "bz2", "xz" -> ViewerKind.Archive
        else -> when (item.kind) {
            FileKind.Pdf -> ViewerKind.Pdf
            FileKind.Word -> ViewerKind.Word
            FileKind.Powerpoint -> ViewerKind.Powerpoint
            FileKind.Excel -> ViewerKind.Excel
            FileKind.Zip, FileKind.Archive -> ViewerKind.Archive
            FileKind.Markdown, FileKind.Code, FileKind.Text, FileKind.Html -> ViewerKind.Text
            FileKind.Other -> if (ext in TEXT_EXTS) ViewerKind.Text else ViewerKind.None
            else -> ViewerKind.None
        }
    }
}

private fun failureOf(error: Throwable): FailureKind = when {
    error is DriveError && error.kind == DriveError.Kind.TooLarge -> FailureKind.TooLarge
    error is DriveError && (error.kind == DriveError.Kind.Offline || error.kind == DriveError.Kind.Unreachable) ->
        FailureKind.Offline
    error is DriveError && error.kind == DriveError.Kind.Locked -> FailureKind.Locked
    else -> FailureKind.Unreadable
}

/**
 * A file opened from the list (DA-1516 to DA-1518): the row is read first, then the room for a decrypted copy
 * is checked before anything downloads. While it downloads and decrypts the screen shows the progress and a
 * Cancel; when it is ready the viewer for its kind opens in the same place. A file that fails shows the kit's
 * unreadable state; a kind that has no viewer here is offered to another app.
 */
@Composable
fun DocumentScreen(
    id: FileID,
    edit: Boolean,
    services: Services,
    router: Router,
    onBack: () -> Unit = { router.dismiss() },
) {
    var item by remember(id) { mutableStateOf<FileItem?>(null) }
    var failure by remember(id) { mutableStateOf<Throwable?>(null) }
    var attempt by remember(id) { mutableIntStateOf(0) }
    val online by services.system.online.collectAsState()

    LaunchedEffect(id, attempt) {
        if (item != null) return@LaunchedEffect
        failure = null
        try {
            item = services.files.unlocking(id) { services.files.item(id) }
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            failure = t
        }
    }
    LaunchedEffect(online) {
        val f = failure
        if (online && f is DriveError &&
            (f.kind == DriveError.Kind.Offline || f.kind == DriveError.Kind.Unreachable)
        ) {
            failure = null
            attempt += 1
        }
    }

    val current = item
    val failed = failure
    when {
        current != null -> DocumentBody(current, edit, services, router, onBack)
        failed != null -> ItemFailure(failed, onRetry = {
            failure = null
            attempt += 1
        }, onBack = onBack, router = router, services = services)
        else -> DocumentSkeleton(onBack)
    }
}

@Composable
private fun DocumentBody(
    item: FileItem,
    edit: Boolean,
    services: Services,
    router: Router,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val viewer = remember(item.id, item.name, item.kind) { viewerOf(item) }
    val room by services.system.freeSpace.collectAsState()
    val online by services.system.online.collectAsState()
    var state by remember(item.id) { mutableStateOf<OpenState>(OpenState.Opening) }
    var attempt by remember(item.id) { mutableIntStateOf(0) }
    var askOpen by remember(item.id) { mutableStateOf(false) }
    var askCopy by remember(item.id) { mutableStateOf<(() -> Unit)?>(null) }
    var exporting by remember(item.id) { mutableStateOf(false) }
    var newer by remember(item.id) { mutableStateOf<FileVersion?>(null) }

    val tooLarge = remember(item.id, attempt, room == null) {
        val free = room
        viewer != ViewerKind.None && free != null && item.size > 0 && item.size + SPARE_BYTES > free
    }

    LaunchedEffect(item.id, attempt, tooLarge, viewer) {
        if (viewer == ViewerKind.None || tooLarge) return@LaunchedEffect
        if (state is OpenState.Ready) return@LaunchedEffect
        state = OpenState.Opening
        try {
            val content = services.files.unlocking(item.id) { services.preview.open(item.id) }
            state = OpenState.Ready(content)
        } catch (c: CancellationException) {
            runCatching { services.preview.close(item.id) }
            throw c
        } catch (t: Throwable) {
            runCatching { services.preview.close(item.id) }
            state = OpenState.Failed(t)
        }
    }

    LaunchedEffect(online) {
        val s = state
        if (online && s is OpenState.Failed && failureOf(s.error) == FailureKind.Offline) {
            state = OpenState.Opening
            attempt += 1
        }
    }

    DisposableEffect(item.id) {
        onDispose { runCatching { services.preview.close(item.id) } }
    }

    val retry: () -> Unit = {
        state = OpenState.Opening
        attempt += 1
    }

    // DA-1519: while the file is open, a change from another device either reloads it (our own save) or shows the banner.
    LaunchedEffect(item.id, attempt, online, state is OpenState.Ready) {
        if (state !is OpenState.Ready) return@LaunchedEffect
        val openedVersion = try {
            services.files.details(item.id).versions.firstOrNull { it.current }
        } catch (c: CancellationException) {
            throw c
        } catch (_: Throwable) {
            null
        } ?: return@LaunchedEffect
        services.files.changes.collect { folder ->
            if (folder == null || folder == item.parent) {
                val now = try {
                    services.files.details(item.id).versions.firstOrNull { it.current }
                } catch (c: CancellationException) {
                    throw c
                } catch (_: Throwable) {
                    null
                }
                if (now != null && now.id != openedVersion.id) {
                    if (services.preview.sentVersion(item.id) == now.number.toString()) retry() else newer = now
                }
            }
        }
    }

    val openElsewhere: () -> Unit = {
        if (!exporting) {
            exporting = true
            scope.launch {
                try {
                    openInAnotherApp(context, services, router, item)
                } finally {
                    exporting = false
                }
            }
        }
    }

    val current = state
    when {
        viewer == ViewerKind.None -> DocumentFrame(item, onBack, router, services) {
            LimitlessState(
                item = item,
                services = services,
                router = router,
                scope = scope,
                icon = AkIcon.Doc,
                title = stringResource(R.string.document_no_preview_title),
                text = stringResource(R.string.document_no_preview_text, item.name, formatSize(item.size)),
                action = stringResource(R.string.document_open_other),
                style = StateButtonStyle.Glass,
                busy = exporting,
                onAction = { askOpen = true },
            )
        }
        current is OpenState.Failed -> when (failureOf(current.error)) {
            FailureKind.TooLarge -> TooLargePage(item, room, onBack, router, services)
            FailureKind.Offline -> FailureFrame(
                item = item,
                icon = AkIcon.CloudOff,
                title = stringResource(R.string.kit_needs_connection),
                text = current.error.words ?: "",
                onRetry = retry,
                onBack = onBack,
                router = router,
                services = services,
            )
            FailureKind.Locked -> FailureFrame(
                item = item,
                icon = AkIcon.Lock,
                title = stringResource(R.string.kit_locked),
                text = current.error.words ?: "",
                onRetry = retry,
                onBack = onBack,
                router = router,
                services = services,
            )
            FailureKind.Unreadable -> DocumentFrame(item, onBack, router, services) {
                UnreadableState(
                    item = item,
                    files = services.files,
                    onRetry = retry,
                    onCopy = { services.system.copySecret(it) },
                    onToast = { router.toast(it) },
                    onOpenSupport = {
                        runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://beebeeb.io/support"))) }
                    },
                    onOpenCopy = { file ->
                        askCopy = {
                            if (!openWith(context, file, mimeOf(item.name))) {
                                router.toast(context.getString(R.string.document_no_app))
                            }
                        }
                    },
                )
            }
        }
        tooLarge -> TooLargePage(item, room, onBack, router, services)
        current is OpenState.Ready -> when (val content = current.content) {
            is PreviewContent.Text -> if (edit && content.document.editable) {
                EditorScreen(item = item, document = content.document, services = services, router = router)
            } else {
                TextScreen(
                    item = item,
                    document = content.document,
                    services = services,
                    router = router,
                    onEdit = if (content.document.editable) {
                        { router.push(Route.Document(item.id, edit = true)) }
                    } else {
                        null
                    },
                    newer = newer,
                    onShowNewer = {
                        newer = null
                        retry()
                    },
                    onBack = onBack,
                )
            }
            is PreviewContent.Archive -> ArchiveScreen(
                item = item,
                entries = content.entries,
                services = services,
                router = router,
                onBack = onBack,
            )
            is PreviewContent.File -> when (viewer) {
                ViewerKind.Pdf -> PdfScreen(item = item, services = services, router = router, newer = newer, onShowNewer = { newer = null; retry() }, onBack = onBack)
                ViewerKind.Word -> DocxScreen(item = item, services = services, router = router, newer = newer, onShowNewer = { newer = null; retry() }, onBack = onBack)
                ViewerKind.Powerpoint -> PptxScreen(item = item, services = services, router = router, newer = newer, onShowNewer = { newer = null; retry() }, onBack = onBack)
                ViewerKind.Excel -> SheetScreen(item = item, services = services, router = router, newer = newer, onShowNewer = { newer = null; retry() }, onBack = onBack)
                else -> DocumentFrame(item, onBack, router, services) {
                    LimitlessState(
                        item = item,
                        services = services,
                        router = router,
                        scope = scope,
                        icon = AkIcon.Doc,
                        title = stringResource(R.string.document_no_preview_title),
                        text = stringResource(R.string.document_no_preview_text, item.name, formatSize(item.size)),
                        action = stringResource(R.string.document_open_other),
                        style = StateButtonStyle.Glass,
                        busy = exporting,
                        onAction = { askOpen = true },
                    )
                }
            }
            is PreviewContent.Image, is PreviewContent.Stream, PreviewContent.Unsupported -> DocumentFrame(item, onBack, router, services) {
                LimitlessState(
                    item = item,
                    services = services,
                    router = router,
                    scope = scope,
                    icon = AkIcon.Doc,
                    title = stringResource(R.string.document_no_preview_title),
                    text = stringResource(R.string.document_no_preview_text, item.name, formatSize(item.size)),
                    action = stringResource(R.string.document_open_other),
                    style = StateButtonStyle.Glass,
                    busy = exporting,
                    onAction = { askOpen = true },
                )
            }
        }
        else -> DecryptingPage(item, services, onBack, router)
    }

    if (askOpen) {
        OpenElsewhereDialog(
            onDismiss = { askOpen = false },
            onOpen = {
                askOpen = false
                openElsewhere()
            },
        )
    }
    askCopy?.let { go ->
        OpenElsewhereDialog(
            onDismiss = { askCopy = null },
            onOpen = {
                askCopy = null
                go()
            },
        )
    }
}

@Composable
private fun DocumentBar(item: FileItem?, onBack: () -> Unit, router: Router, services: Services) {
    if (item == null) {
        ABar(onBack = onBack)
        return
    }
    val scope = rememberCoroutineScope()
    var actions by remember(item.id) { mutableStateOf(false) }
    ABar(
        title = item.name,
        onBack = onBack,
        actions = listOf(
            ABarAction(
                icon = AkIcon.Share,
                label = stringResource(R.string.document_share),
                onClick = { router.present(Route.Share(item.id)) },
            ),
            ABarAction(
                icon = AkIcon.More,
                label = stringResource(R.string.document_more),
                onClick = { actions = true },
            ),
        ),
    )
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

@Composable
private fun DocumentFrame(
    item: FileItem?,
    onBack: () -> Unit,
    router: Router,
    services: Services,
    content: @Composable () -> Unit,
) {
    AScreen(
        bar = { DocumentBar(item, onBack, router, services) },
        scroll = null,
    ) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            content()
        }
    }
}

@Composable
private fun DocumentSkeleton(onBack: () -> Unit) {
    AScreen(
        bar = { ABar(onBack = onBack) },
        scroll = null,
    ) {
        Box(Modifier.fillMaxSize().padding(AkSize.gutter)) {
            ASkeleton(rows = 6, modifier = Modifier.fillMaxSize())
        }
    }
}

@Composable
private fun ItemFailure(
    error: Throwable,
    onRetry: () -> Unit,
    onBack: () -> Unit,
    router: Router,
    services: Services,
) {
    val kind = (error as? DriveError)?.kind
    val icon = when (kind) {
        DriveError.Kind.Locked -> AkIcon.Lock
        DriveError.Kind.Offline, DriveError.Kind.Unreachable -> AkIcon.CloudOff
        else -> AkIcon.Warn
    }
    val title = stringResource(
        when (kind) {
            DriveError.Kind.Locked -> R.string.kit_locked
            DriveError.Kind.Offline, DriveError.Kind.Unreachable -> R.string.kit_needs_connection
            else -> R.string.kit_could_not_load
        },
    )
    FailureFrame(
        item = null,
        icon = icon,
        title = title,
        text = error.words ?: "",
        onRetry = onRetry,
        onBack = onBack,
        router = router,
        services = services,
    )
}

@Composable
private fun FailureFrame(
    item: FileItem?,
    icon: AkIcon,
    title: String,
    text: String,
    onRetry: () -> Unit,
    onBack: () -> Unit,
    router: Router,
    services: Services,
) {
    DocumentFrame(item, onBack, router, services) {
        StatePage(
            icon = icon,
            title = title,
            text = text,
            actions = {
                StateButton(
                    title = stringResource(R.string.kit_try_again),
                    style = StateButtonStyle.Amber,
                    onClick = onRetry,
                )
            },
        )
    }
}

@Composable
private fun TooLargePage(item: FileItem, room: Long?, onBack: () -> Unit, router: Router, services: Services) {
    DocumentFrame(item, onBack, router, services) {
        StatePage(
            icon = AkIcon.Doc,
            title = stringResource(R.string.document_too_large_title),
            text = stringResource(
                R.string.document_too_large_text,
                item.name,
                formatSize(item.size),
                formatSize(room ?: 0L),
            ),
            actions = {
                StateButton(
                    title = stringResource(R.string.document_storage),
                    style = StateButtonStyle.Amber,
                    onClick = { router.push(Route.Storage) },
                )
            },
        )
    }
}

@Composable
private fun LimitlessState(
    item: FileItem,
    services: Services,
    router: Router,
    scope: CoroutineScope,
    icon: AkIcon,
    title: String,
    text: String,
    action: String,
    style: StateButtonStyle,
    busy: Boolean,
    onAction: () -> Unit,
) {
    val keeping = stringResource(R.string.text_keeping_on_phone)
    val offline = stringResource(R.string.text_make_available_offline)
    StatePage(
        icon = icon,
        title = title,
        text = text,
        actions = {
            StateButton(
                title = action,
                style = style,
                enabled = !busy,
                busy = busy,
                onClick = onAction,
            )
            if (item.offline == OfflineState.No) {
                StateButton(
                    title = offline,
                    style = StateButtonStyle.Plain,
                    onClick = {
                        scope.launch {
                            runCatching { services.files.setOffline(item.id, true) }.onSuccess { router.toast(keeping) }
                        }
                    },
                )
            }
        },
    )
}

@Composable
private fun DecryptingPage(item: FileItem, services: Services, onBack: () -> Unit, router: Router) {
    val progress by services.preview.progress.collectAsState()
    val fraction = (progress[item.id] ?: 0.0).coerceIn(0.0, 1.0).toFloat()
    val (rawPart, all) = uploadParts(fraction.toDouble(), item.size)
    val part = if (rawPart == "0 bytes") "0" else rawPart
    val line = stringResource(R.string.document_progress_line, item.name, part, all)

    // TalkBack hears the line at most every few seconds, while the words and the line follow the same number.
    var spoken by remember(item.id) { mutableStateOf(line) }
    var lastAt by remember(item.id) { mutableLongStateOf(0L) }
    LaunchedEffect(line, fraction) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastAt >= 4000L || fraction >= 1f) {
            lastAt = now
            spoken = line
        }
    }

    DocumentFrame(item, onBack, router, services) {
        Box(
            Modifier
                .size(1.dp)
                .semantics {
                    liveRegion = LiveRegionMode.Polite
                    contentDescription = spoken
                },
        )
        StatePage(
            icon = AkIcon.Lock,
            title = stringResource(R.string.document_decrypting_title),
            text = line,
            actions = {
                Box(Modifier.width(232.dp)) {
                    AProgress(value = fraction)
                }
                StateButton(
                    title = stringResource(R.string.document_cancel),
                    style = StateButtonStyle.Plain,
                    onClick = onBack,
                )
            },
        )
    }
}

/** Decrypts a copy of the file and hands it to Android's chooser, read-only, through our FileProvider. */
private suspend fun openInAnotherApp(context: Context, services: Services, router: Router, item: FileItem) {
    val noApp = context.getString(R.string.document_no_app)
    val file = try {
        services.files.unlocking(item.id) { services.files.exportCopy(listOf(item.id), zip = false) }.firstOrNull()
    } catch (c: CancellationException) {
        throw c
    } catch (_: Throwable) {
        null
    }
    if (file == null || !openWith(context, file, mimeOf(item.name))) {
        router.toast(noApp)
    }
}
