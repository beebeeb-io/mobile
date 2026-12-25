package io.beebeeb.drive.areas.text

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.webkit.MimeTypeMap
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import io.beebeeb.drive.R
import io.beebeeb.drive.core.FileID
import io.beebeeb.drive.core.FileItem
import io.beebeeb.drive.core.FileKind
import io.beebeeb.drive.core.FileVersion
import io.beebeeb.drive.core.OfflineState
import io.beebeeb.drive.core.Route
import io.beebeeb.drive.core.Router
import io.beebeeb.drive.core.Services
import io.beebeeb.drive.core.TextDocument
import io.beebeeb.drive.kit.FileActionsSheet
import io.beebeeb.drive.kit.formatSize
import io.beebeeb.drive.kit.opening
import io.beebeeb.drive.kit.unlocking
import io.beebeeb.kit.ABanner
import io.beebeeb.kit.ABar
import io.beebeeb.kit.ABarAction
import io.beebeeb.kit.ADialog
import io.beebeeb.kit.ADialogAction
import io.beebeeb.kit.AEmpty
import io.beebeeb.kit.AMenuItem
import io.beebeeb.kit.AScreen
import io.beebeeb.kit.ASeg
import io.beebeeb.kit.ASkeleton
import io.beebeeb.kit.ATextAction
import io.beebeeb.kit.Ak
import io.beebeeb.kit.AkIcon
import io.beebeeb.kit.AkTone
import io.beebeeb.drive.kit.StateButton
import io.beebeeb.drive.kit.StateButtonStyle
import io.beebeeb.drive.kit.words
import java.text.NumberFormat
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private class SourcePiece(val line: Int, val first: Boolean, val text: AnnotatedString)
private class SourceState(val pieces: List<SourcePiece>, val more: Boolean, val shown: Int, val total: Int, val lines: Int)

private fun buildSource(text: String, ext: String, colors: SyntaxColors, totalLines: Int?): SourceState {
    val trimmed = if (text.endsWith("\n")) text.dropLast(1) else text
    val all = if (trimmed.isEmpty()) listOf("") else trimmed.split('\n')
    val lines = all.size
    val kept = all.take(500)
    val syntax = Syntax(ext, colors)
    val pieces = ArrayList<SourcePiece>(kept.size)
    kept.forEachIndexed { idx, line ->
        if (line.length <= 4000) {
            pieces.add(SourcePiece(idx + 1, true, syntax.colour(line)))
        } else {
            var start = 0
            var first = true
            while (start < line.length) {
                val end = minOf(line.length, start + 4000)
                pieces.add(SourcePiece(idx + 1, first, syntax.colour(line.substring(start, end))))
                first = false
                start = end
            }
        }
    }
    val total = totalLines ?: lines
    val shown = minOf(500, lines)
    return SourceState(pieces, total > shown, shown, total, lines)
}

private fun countLines(text: String): Int {
    if (text.isEmpty()) return 1
    var count = 1
    for (ch in text) if (ch == '\n') count++
    return if (text.endsWith("\n")) count - 1 else count
}

@Composable
private fun syntaxColors(): SyntaxColors {
    val c = Ak.colors
    return remember(c) {
        fun pick(n: Int): Color = c.vault.getOrElse((n - 1).coerceIn(0, c.vault.lastIndex)) { c.ink }
        SyntaxColors(keyword = pick(8), named = pick(2), string = pick(6), number = pick(1), comment = c.sub)
    }
}

private fun versionTime(date: Instant): String {
    val zone = ZoneId.systemDefault()
    val at = date.atZone(zone)
    val pattern = if (at.toLocalDate() == LocalDate.now(zone)) "HH:mm" else "d MMM, HH:mm"
    return DateTimeFormatter.ofPattern(pattern, Locale.getDefault()).format(at)
}

/** The banner that says a newer version is on the server: it stays above the text and its time updates when another arrives. */
@Composable
fun NewerVersionBanner(version: FileVersion?, onShow: () -> Unit, modifier: Modifier = Modifier) {
    if (version != null) {
        val named = !version.device.isNullOrBlank()
        val device = if (named) version.device!! else stringResource(R.string.text_another_device)
        val time = versionTime(version.date)
        val words = if (named) stringResource(R.string.text_newer_from, device, time) else stringResource(R.string.text_newer_from_only, time)
        ABanner(
            title = stringResource(R.string.text_newer_title),
            modifier = modifier,
            text = words,
            tone = AkTone.Amber,
            icon = AkIcon.Refresh,
            action = ATextAction(stringResource(R.string.text_show_it)) { onShow() },
            announce = true,
        )
    }
}

/** DA-1510: what a Word, Excel or PowerPoint file says on a phone where it opens to be read only. */
@Composable
fun OfficeReadOnlyDialog(onDismiss: () -> Unit, onOpenElsewhere: () -> Unit) {
    ADialog(
        title = stringResource(R.string.text_edit_elsewhere_title),
        onDismiss = onDismiss,
        icon = AkIcon.Edit,
        text = stringResource(R.string.text_edit_elsewhere_text),
        actions = listOf(
            ADialogAction(stringResource(R.string.text_open_another_app)) { onOpenElsewhere() },
            ADialogAction(stringResource(R.string.text_ok)) { onDismiss() },
        ),
    )
}

/** DA-0408b: the warning before a copy leaves Beebeeb's encryption to open in another app. */
@Composable
fun OpenElsewhereDialog(onDismiss: () -> Unit, onOpen: () -> Unit) {
    ADialog(
        title = stringResource(R.string.text_open_another_title),
        onDismiss = onDismiss,
        text = stringResource(R.string.text_open_another_text),
        actions = listOf(
            ADialogAction(stringResource(R.string.text_cancel)) { onDismiss() },
            ADialogAction(stringResource(R.string.text_open)) { onOpen() },
        ),
    )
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

/** The three-dots menu of a text file: Share, offline, details, and the name. The full file sheet is the shared one. */
@Composable
private fun textMenu(
    item: FileItem,
    editable: Boolean,
    onEdit: (() -> Unit)?,
    onShare: () -> Unit,
    onActions: () -> Unit,
    services: Services,
    router: Router,
): List<AMenuItem> {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val shareLabel = stringResource(R.string.text_share)
    val offlineLabel = stringResource(R.string.text_make_available_offline)
    val detailsLabel = stringResource(R.string.text_details)
    val moreLabel = stringResource(R.string.text_more_actions)
    val copyLabel = stringResource(R.string.text_copy_name)
    val copiedLabel = stringResource(R.string.text_file_name_copied)
    val keepingLabel = stringResource(R.string.text_keeping_on_phone)
    val editLabel = stringResource(R.string.text_edit)
    return buildList {
        add(AMenuItem(label = shareLabel, icon = AkIcon.Share, onClick = onShare))
        if (editable && onEdit != null) add(AMenuItem(label = editLabel, icon = AkIcon.Edit, onClick = onEdit))
        if (item.offline == OfflineState.No) {
            add(
                AMenuItem(label = offlineLabel, onClick = {
                    scope.launch {
                        if (runCatching { services.files.setOffline(item.id, true) }.isSuccess) router.toast(keepingLabel)
                    }
                })
            )
        }
        add(AMenuItem(label = detailsLabel, icon = AkIcon.Info, onClick = { router.push(Route.Details(item.id)) }))
        add(AMenuItem(label = moreLabel, icon = AkIcon.MoreH, onClick = onActions))
        add(
            AMenuItem(label = copyLabel, icon = AkIcon.Copy, onClick = {
                context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText(null, item.name))
                router.toast(copiedLabel)
            })
        )
    }
}

/**
 * Reading a text or code file (DA-1512), Markdown (DA-1513) or a table (DA-1514), with the read-only banner (DA-1527).
 * The first 500 lines are shown, then the row at the bottom. Loading, unlocking and switching to the editor are the caller's.
 */
@Composable
fun TextScreen(
    item: FileItem,
    document: TextDocument,
    services: Services,
    router: Router,
    onEdit: (() -> Unit)? = null,
    onShare: (() -> Unit)? = null,
    newer: FileVersion? = null,
    onShowNewer: () -> Unit = {},
    onBack: () -> Unit = { router.dismiss() },
) {
    val c = Ak.colors
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val ext = item.name.substringAfterLast('.', "").lowercase()
    val isTable = ext == "csv" || ext == "tsv"
    val isMarkdown = document.kind == FileKind.Markdown || ext == "md" || ext == "markdown"
    val reason = document.readOnlyReason?.toString()
    val total = document.totalLines
    val notText = reason == "Binary" || reason == "NotUTF8"
    val isSource = !isTable && !isMarkdown && !notText
    val editable = document.editable && !item.readOnly && document.totalLines == null && reason == null
    val prefs = remember { context.getSharedPreferences("text_wrap", Context.MODE_PRIVATE) }
    var wrap by remember(ext) { mutableStateOf(prefs.getBoolean("wrap.$ext", false)) }
    var segment by remember(item.id) { mutableStateOf(0) }
    var linkUrl by remember { mutableStateOf<String?>(null) }
    var confirmOpen by remember { mutableStateOf(false) }
    var actions by remember(item.id) { mutableStateOf(false) }

    val colors = syntaxColors()
    val source by produceState<SourceState?>(null, document.text, ext, colors, document.totalLines) {
        value = withContext(Dispatchers.Default) {
            if (isSource) buildSource(document.text, ext, colors, document.totalLines) else null
        }
    }
    val computedLines = remember(document.text) { countLines(document.text) }
    val lineCount = total ?: computedLines
    val table by produceState<CsvTable?>(null, document.text, ext, isTable) {
        value = if (!isTable) null else withContext(Dispatchers.Default) { parseCsv(document.text, tabs = ext == "tsv") }
    }

    val shareLabel = stringResource(R.string.text_share)
    val editLabel = stringResource(R.string.text_edit)
    val openOther = stringResource(R.string.text_open_another_app)
    val wrapOn = stringResource(R.string.text_wrap_on)
    val wrapOff = stringResource(R.string.text_wrap_off)
    val wrapA11y = stringResource(if (wrap) R.string.text_wrap_a11y_on else R.string.text_wrap_a11y_off)
    val renderedLabel = stringResource(R.string.text_rendered)
    val sourceLabel = stringResource(R.string.text_source)
    val noApp = stringResource(R.string.text_no_app)
    val copiedLabel = stringResource(R.string.text_link_copied)
    val onlyStart = stringResource(R.string.text_only_start)

    val doShare: () -> Unit = { if (onShare != null) onShare() else router.present(Route.Share(item.id)) }
    val barActions = buildList {
        if (editable && onEdit != null) add(ABarAction(icon = AkIcon.Edit, label = editLabel, onClick = { onEdit() }))
        if (isTable) add(ABarAction(icon = AkIcon.Share, label = shareLabel, onClick = doShare))
        if (isSource) {
            add(
                ABarAction(
                    icon = AkIcon.ArrowTurn,
                    label = wrapA11y,
                    on = wrap,
                    onClick = {
                        wrap = !wrap
                        prefs.edit().putBoolean("wrap.$ext", wrap).apply()
                    },
                )
            )
        }
    }
    val menu = textMenu(
        item = item,
        editable = editable,
        onEdit = onEdit,
        onShare = doShare,
        onActions = { actions = true },
        services = services,
        router = router,
    )

    val renderedScroll = rememberScrollState()
    val mdSourceScroll = rememberScrollState()
    val codeList = rememberLazyListState()
    val hScroll = rememberScrollState()
    val numberFormat = remember { NumberFormat.getIntegerInstance() }

    val banner: (@Composable () -> Unit)? = when {
        notText -> {
            {
                ABanner(
                    title = stringResource(if (reason == "NotUTF8") R.string.text_readonly_not_utf8 else R.string.text_readonly_binary),
                    tone = AkTone.Amber,
                    icon = AkIcon.Lock,
                    action = ATextAction(openOther) { confirmOpen = true },
                )
            }
        }
        reason == "TooLarge" -> {
            val text = stringResource(R.string.text_readonly_too_large_text) +
                if (total != null && !(isSource && total > 500)) " $onlyStart" else ""
            {
                ABanner(
                    title = stringResource(R.string.text_readonly_too_large),
                    text = text,
                    tone = AkTone.Amber,
                    icon = AkIcon.Lock,
                    action = ATextAction(openOther) { confirmOpen = true },
                )
            }
        }
        !document.editable && !item.readOnly -> {
            {
                val text = if (total != null && !(isSource && total > 500)) onlyStart else null
                ABanner(
                    title = stringResource(R.string.text_readonly_generic),
                    text = text,
                    tone = AkTone.Amber,
                    icon = AkIcon.Lock,
                )
            }
        }
        item.readOnly && !document.editable -> {
            {
                val service = item.managedBy != null
                val serviceText = stringResource(R.string.text_readonly_service_text)
                val text = buildString {
                    if (service) append(serviceText)
                    if (total != null && !(isSource && total > 500)) {
                        if (isNotEmpty()) append(' ')
                        append(onlyStart)
                    }
                }.ifEmpty { null }
                ABanner(
                    title = stringResource(if (service) R.string.text_readonly_service else R.string.text_readonly_generic),
                    text = text,
                    tone = AkTone.Amber,
                    icon = AkIcon.Lock,
                )
            }
        }
        else -> null
    }

    AScreen(
        bar = {
            ABar(title = item.name, onBack = onBack, actions = barActions, menu = menu)
        },
        scroll = null,
    ) {
        Column(Modifier.fillMaxSize().navigationBarsPadding()) {
            NewerVersionBanner(version = newer, onShow = onShowNewer)
            if (isMarkdown) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
                    ASeg(items = listOf(renderedLabel, sourceLabel), selected = segment, onSelect = { segment = it }, modifier = Modifier.fillMaxWidth())
                }
            }
            if (notText) {
                Box(Modifier.fillMaxWidth().padding(top = 8.dp)) { banner?.invoke() }
            } else if (!isSource) {
                if (banner != null) Box(Modifier.fillMaxWidth().padding(top = 8.dp)) { banner() }
                if (!isMarkdown && !isTable) {
                    val language = Syntax.name(ext)
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 32.dp).padding(horizontal = 16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(stringResource(R.string.text_info, language, lineCount), style = Ak.type.sub, color = c.sub)
                    }
                }
            } else {
                val language = Syntax.name(ext)
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 32.dp).padding(horizontal = 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(stringResource(R.string.text_info, language, lineCount), style = Ak.type.sub, color = c.sub, modifier = Modifier.weight(1f))
                    Text(if (wrap) wrapOn else wrapOff, style = Ak.type.sub, color = c.sub)
                }
            }

            if (!notText) {
                if (isMarkdown) {
                    Box(Modifier.weight(1f).fillMaxWidth()) {
                        if (segment == 0) {
                            MarkdownView(
                                text = document.text,
                                scroll = renderedScroll,
                                onLink = { linkUrl = it },
                                modifier = Modifier.fillMaxSize(),
                                totalLines = document.totalLines,
                            )
                        } else {
                            MarkdownSourceView(
                                text = document.text,
                                scroll = mdSourceScroll,
                                modifier = Modifier.fillMaxSize(),
                                totalLines = document.totalLines,
                            )
                        }
                    }
                } else if (isTable) {
                    val loaded = table
                    if (loaded == null) {
                        ASkeleton(rows = 6, modifier = Modifier.padding(16.dp))
                    } else {
                        CsvTableView(table = loaded, partial = total != null, modifier = Modifier.weight(1f).fillMaxWidth())
                    }
                } else if (isSource) {
                    val state = source
                    if (state == null) {
                        ASkeleton(rows = 6, modifier = Modifier.padding(16.dp))
                    } else {
                        val mono = Ak.type.mono.copy(lineHeight = 22.sp, fontFeatureSettings = "liga 0, calt 0")
                        val digits = maxOf(1, state.lines.toString().length)
                        val gutter = (digits * 8 + 14).dp
                        SelectionContainer(Modifier.weight(1f).fillMaxWidth()) {
                            LazyColumn(state = codeList, modifier = Modifier.fillMaxSize()) {
                                if (banner != null) item(key = "banner") { Box(Modifier.fillMaxWidth().padding(vertical = 8.dp)) { banner() } }
                                itemsIndexed(state.pieces) { _, piece ->
                                    Row(Modifier.fillMaxWidth()) {
                                        Box(Modifier.width(gutter).clearAndSetSemantics {}, contentAlignment = Alignment.TopEnd) {
                                            if (piece.first) {
                                                DisableSelection {
                                                    Text("${piece.line}", style = mono, color = c.sub, textAlign = TextAlign.End, modifier = Modifier.padding(end = 10.dp))
                                                }
                                            }
                                        }
                                        if (wrap) {
                                            Text(piece.text, Modifier.weight(1f).padding(end = 12.dp), style = mono, color = c.ink)
                                        } else {
                                            Box(Modifier.weight(1f).horizontalScroll(hScroll)) {
                                                Text(piece.text, Modifier.padding(end = 12.dp), style = mono, color = c.ink, softWrap = false)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        if (state.more) {
                            Column(Modifier.fillMaxWidth().background(c.surface)) {
                                HorizontalDivider(color = c.line)
                                Text(
                                    text = stringResource(
                                        R.string.text_showing_lines,
                                        numberFormat.format(state.shown),
                                        numberFormat.format(state.total),
                                    ),
                                    modifier = Modifier.fillMaxWidth().padding(16.dp),
                                    style = Ak.type.sub,
                                    color = c.sub,
                                    textAlign = TextAlign.Center,
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    if (confirmOpen) {
        OpenElsewhereDialog(
            onDismiss = { confirmOpen = false },
            onOpen = {
                confirmOpen = false
                scope.launch {
                    val ok = openCopy(context, services, item)
                    if (!ok) router.toast(noApp)
                }
            },
        )
    }
    val pendingLink = linkUrl
    if (pendingLink != null) {
        LinkDialog(
            url = pendingLink,
            onDismiss = { linkUrl = null },
            onCopied = { if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) router.toast(copiedLabel) },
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

/** DA-1511: a Word or PowerPoint file from before 2007 has no preview; it opens in another app or stays on this phone. */
@Composable
fun OlderOfficeScreen(
    item: FileItem,
    services: Services,
    router: Router,
    onBack: () -> Unit = { router.dismiss() },
    onShare: () -> Unit = { router.present(Route.Share(item.id)) },
    onOpenElsewhere: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val ext = item.name.substringAfterLast('.', "").lowercase()
    val powerPoint = ext == "ppt"
    val title = stringResource(if (powerPoint) R.string.text_older_powerpoint else R.string.text_older_word)
    val kind = stringResource(if (powerPoint) R.string.text_older_powerpoint_kind else R.string.text_older_word_kind)
    val body = stringResource(R.string.text_older_body, item.name, formatSize(item.size), kind)
    val openOther = stringResource(R.string.text_open_another_app)
    val offlineLabel = stringResource(R.string.text_make_available_offline)
    val keeping = stringResource(R.string.text_keeping_on_phone)
    val noApp = stringResource(R.string.text_no_app)
    var confirm by remember { mutableStateOf(false) }
    var actions by remember(item.id) { mutableStateOf(false) }
    val menu = textMenu(
        item = item,
        editable = false,
        onEdit = null,
        onShare = onShare,
        onActions = { actions = true },
        services = services,
        router = router,
    )

    AScreen(
        bar = {
            ABar(
                title = item.name,
                onBack = onBack,
                actions = listOf(ABarAction(icon = AkIcon.Share, label = stringResource(R.string.text_share), onClick = onShare)),
                menu = menu,
            )
        },
        scroll = null,
    ) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            AEmpty(
                icon = AkIcon.Doc,
                title = title,
                text = body,
                action = {
                    StateButton(title = openOther, style = StateButtonStyle.Amber, onClick = { confirm = true })
                },
                second = if (item.offline == OfflineState.No) {
                    ATextAction(label = offlineLabel) {
                        scope.launch {
                            if (runCatching { services.files.setOffline(item.id, true) }.isSuccess) router.toast(keeping)
                        }
                    }
                } else {
                    null
                },
            )
        }
    }

    if (confirm) {
        OpenElsewhereDialog(
            onDismiss = { confirm = false },
            onOpen = {
                confirm = false
                if (onOpenElsewhere != null) {
                    onOpenElsewhere()
                } else {
                    scope.launch {
                        if (!openCopy(context, services, item)) router.toast(noApp)
                    }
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
