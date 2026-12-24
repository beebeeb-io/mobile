package io.beebeeb.drive.areas.text

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import io.beebeeb.drive.R
import io.beebeeb.drive.core.ConflictChoice
import io.beebeeb.drive.core.DriveError
import io.beebeeb.drive.core.FileItem
import io.beebeeb.drive.core.FileKind
import io.beebeeb.drive.core.FileVersion
import io.beebeeb.drive.core.PreviewContent
import io.beebeeb.drive.core.Router
import io.beebeeb.drive.core.Services
import io.beebeeb.drive.core.TextDocument
import io.beebeeb.drive.core.UploadSource
import io.beebeeb.drive.kit.words
import io.beebeeb.drive.live.backup.BackupFolder
import io.beebeeb.kit.ABar
import io.beebeeb.kit.AScreen
import io.beebeeb.kit.ATextAction
import io.beebeeb.kit.Ak
import io.beebeeb.kit.AkSize
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/** A pause in typing, in milliseconds: after it the draft is kept encrypted on this phone (P21). */
private const val DRAFT_PAUSE_MS = 600L

/** The longest file name mainstream filesystems take, in UTF-8 bytes. */
private const val MAX_NAME_BYTES = 255

/** The longest device name in a copy's name, in UTF-8 bytes. */
private const val DEVICE_MAX_BYTES = 64

/** The longest prefix of [text] that fits in [max] UTF-8 bytes, cut at a character boundary. */
private fun cutBytes(text: String, max: Int): String {
    var out = text
    while (out.isNotEmpty() && out.toByteArray().size > max) out = out.dropLast(1)
    return out
}

/** DA-1526: the name of the copy Keep both saves next to the file: "Shoot checklist (Anna's phone).md". */
private fun copyName(name: String, device: String): String {
    val clean = device.map { ch -> if (ch == '/' || ch == '\\' || ch.code < 32) ' ' else ch }
        .joinToString("").trim().ifEmpty { "device" }
    val suffix = " (${cutBytes(clean, DEVICE_MAX_BYTES)})"
    val dot = name.lastIndexOf('.')
    val stem = if (dot > 0) name.substring(0, dot) else name
    val ext = if (dot > 0) name.substring(dot) else ""
    val first = stem.firstOrNull()?.let { it.toString().toByteArray().size } ?: 0
    val tail = if (ext.toByteArray().size + suffix.toByteArray().size + first <= MAX_NAME_BYTES) ext else ""
    val room = MAX_NAME_BYTES - suffix.toByteArray().size - tail.toByteArray().size
    return cutBytes(stem, room) + suffix + tail
}

/** The version that got there first, as far as it could be read. */
private data class Conflict(val version: FileVersion?)

/**
 * DA-1523, DA-1524, DA-1525 and DA-1526: editing a text or code file.
 *
 * [onDone] is called with the document to show in the reader when the editor is left: after a save, after a
 * discard, or when there was nothing to save. The caller (the document screen) shows it in [TextScreen].
 */
@Composable
fun EditorScreen(
    item: FileItem,
    document: TextDocument,
    services: Services,
    router: Router,
    onDone: (TextDocument) -> Unit = { _ -> router.dismiss() },
) {
    val c = Ak.colors
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val keyboard = LocalSoftwareKeyboardController.current
    val ext = item.name.substringAfterLast('.', "").lowercase()
    val markdown = document.kind == FileKind.Markdown || ext == "md" || ext == "markdown"
    val code = document.kind == FileKind.Code

    // Only UTF-8 text up to 2 MB can be edited (DA-1523, DA-1527): anything else is read in the reader.
    if (!document.editable || item.readOnly || document.totalLines != null || document.readOnlyReason != null) {
        TextScreen(
            item = item,
            document = document,
            services = services,
            router = router,
            onBack = { onDone(document) },
        )
        return
    }

    // A draft kept from before is put back, as the editor opens with it the next time (DA-1523).
    val restored = remember(item.id) { services.preview.draft(item.id) }
    val keptDraft = restored?.takeIf { it.text != document.text }
    var doc by remember(item.id) { mutableStateOf(document) }
    var draftBase by remember(item.id) { mutableStateOf(keptDraft?.baseVersion) }
    var field by remember(item.id) {
        val start = keptDraft?.text ?: document.text
        mutableStateOf(TextFieldValue(start, TextRange(start.length)))
    }
    val finished = remember(item.id) { AtomicBoolean(false) }
    var saving by remember(item.id) { mutableStateOf(false) }
    var discarding by remember(item.id) { mutableStateOf(false) }
    var conflict by remember(item.id) { mutableStateOf<Conflict?>(null) }
    var failure by remember(item.id) { mutableStateOf<String?>(null) }
    var failureTitle by remember(item.id) { mutableStateOf(context.getString(R.string.text_editor_save_failed)) }
    var asNew by remember(item.id) { mutableStateOf(false) }
    val focusRequester = remember { FocusRequester() }
    var refocus by remember(item.id) { mutableStateOf(0) }

    val latestOnDone by rememberUpdatedState(onDone)
    val dirty = field.text != doc.text
    val version = doc.versionNumber
    val status: String? = when {
        dirty && version != null -> stringResource(R.string.text_editor_unsaved_version, version)
        dirty -> stringResource(R.string.text_editor_unsaved)
        version != null -> stringResource(R.string.text_editor_version, version)
        else -> null
    }
    val doneLabel = stringResource(R.string.text_editor_done)
    val fieldLabel = stringResource(R.string.text_editor_field, item.name)
    val saveFailed = stringResource(R.string.text_editor_save_failed)
    val couldNotShowOther = stringResource(R.string.text_editor_could_not_show_other)
    val newerNotText = stringResource(R.string.text_editor_newer_not_text)
    val marks = remember(c.sub) { MarkdownMarks(c.sub) }
    val mono = Ak.type.mono.copy(color = c.ink, fontFeatureSettings = "liga 0, calt 0")
    val keyboardOptions = remember(code) {
        if (code) {
            KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false)
        } else {
            KeyboardOptions.Default
        }
    }

    /** The draft outlives the screen and the app, kept encrypted on this phone. */
    val writeDraft: () -> Unit = {
        if (!finished.get()) {
            val typed = field.text
            if (typed != doc.text) {
                services.preview.keepDraft(
                    TextDocument(
                        id = item.id,
                        text = typed,
                        baseVersion = draftBase ?: doc.baseVersion,
                        kind = doc.kind,
                        editable = true,
                    ),
                    item.id,
                )
            } else {
                services.preview.keepDraft(null, item.id)
            }
        }
    }
    val writeDraftNow by rememberUpdatedState(writeDraft)

    suspend fun loadCurrent(): TextDocument {
        services.preview.close(item.id)
        val opened = services.preview.open(item.id)
        if (opened is PreviewContent.Text) return opened.document
        throw DriveError(DriveError.Kind.Other, newerNotText)
    }

    suspend fun writeSaved(next: TextDocument) {
        val saved = services.preview.saveText(next)
        doc = saved
        draftBase = null
        services.preview.keepDraft(null, item.id)
        val message = saved.versionNumber?.let { context.getString(R.string.text_editor_saved_version, it) }
            ?: context.getString(R.string.text_editor_saved_offline)
        router.toast(message)
        if (field.text == saved.text) {
            finished.set(true)
            latestOnDone(saved)
        } else {
            // Typed while the save ran: still unsaved, so the editor stays open and the draft comes back after the pause.
            writeDraftNow()
        }
    }

    fun finish(result: TextDocument) {
        finished.set(true)
        latestOnDone(result)
    }

    fun runSaving(failing: String? = null, work: suspend () -> Unit) {
        if (saving) return
        saving = true
        failureTitle = failing ?: saveFailed
        scope.launch {
            try {
                work()
            } catch (e: CancellationException) {
                throw e
            } catch (e: DriveError) {
                if (e.kind == DriveError.Kind.Conflict) {
                    val cameFirst: FileVersion? = try {
                        services.files.details(item.id).versions.firstOrNull { it.current }
                    } catch (x: CancellationException) {
                        throw x
                    } catch (_: Exception) {
                        null
                    }
                    keyboard?.hide()
                    conflict = Conflict(cameFirst)
                } else {
                    asNew = failing == null && when (e.kind) {
                        DriveError.Kind.Refused,
                        DriveError.Kind.NotFound,
                        DriveError.Kind.Unreadable,
                        DriveError.Kind.Other -> true
                        else -> false
                    }
                    failure = e.words ?: saveFailed
                }
            } catch (e: Exception) {
                asNew = failing == null
                failure = e.words ?: saveFailed
            } finally {
                saving = false
            }
        }
    }

    fun closeClean() {
        services.preview.keepDraft(null, item.id)
        finish(doc)
    }

    fun askLeave() {
        if (saving) return
        if (dirty) {
            // The keyboard closes before the dialog comes (DA-1525).
            keyboard?.hide()
            discarding = true
        } else {
            closeClean()
        }
    }

    fun save() {
        if (saving || !dirty) return
        val next = doc.copy(text = field.text, baseVersion = draftBase ?: doc.baseVersion)
        runSaving { writeSaved(next) }
    }

    /** Chosen in the conflict: write on top of the newer version, which stays in the history. */
    fun saveOverNewer() {
        val text = field.text
        runSaving {
            val now = loadCurrent()
            writeSaved(now.copy(text = text))
        }
    }

    /** Chosen in the conflict: the edit goes next to the file as a new one. */
    fun keepBoth() {
        val text = field.text
        runSaving {
            // A folder in Trash takes nothing in. Without an answer the upload waits for the folder it was in.
            var folder = item.parent
            try {
                folder = services.transfers.usable(folder)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            }
            val name = services.transfers.freeName(copyName(item.name, BackupFolder.deviceName(context)), folder)
            services.transfers.add(listOf(UploadSource.Data(text.encodeToByteArray(), name)), to = folder)
            router.toast(context.getString(R.string.text_created, name))
            // Anything typed since stays in the editor on the old base, so the next save asks again.
            if (field.text != text) return@runSaving
            draftBase = null
            services.preview.keepDraft(null, item.id)
            val now = try {
                loadCurrent()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            if (now != null) {
                doc = now
                finish(now)
            } else {
                finish(doc)
            }
        }
    }

    /** Chosen in the conflict: the edit is dropped and the other version is shown (DA-1513). */
    fun discardForNewer() {
        runSaving(failing = couldNotShowOther) {
            val now = loadCurrent()
            doc = now
            draftBase = null
            services.preview.keepDraft(null, item.id)
            finish(now)
        }
    }

    fun discardChanges() {
        discarding = false
        draftBase = null
        services.preview.keepDraft(null, item.id)
        finish(doc)
    }

    LaunchedEffect(item.id) {
        if (restored != null && keptDraft == null) services.preview.keepDraft(null, item.id)
    }
    LaunchedEffect(item.id) {
        runCatching { focusRequester.requestFocus() }
        keyboard?.show()
    }
    // Back in the editor after a dialog: the caret stays where it was.
    LaunchedEffect(refocus) {
        if (refocus > 0 && !finished.get()) {
            runCatching { focusRequester.requestFocus() }
            keyboard?.show()
        }
    }
    // A draft after every pause in typing (P21).
    LaunchedEffect(item.id) {
        snapshotFlow { field.text }.collectLatest { typed ->
            delay(DRAFT_PAUSE_MS)
            if (!finished.get()) {
                if (typed != doc.text) {
                    services.preview.keepDraft(
                        TextDocument(
                            id = item.id,
                            text = typed,
                            baseVersion = draftBase ?: doc.baseVersion,
                            kind = doc.kind,
                            editable = true,
                        ),
                        item.id,
                    )
                } else {
                    services.preview.keepDraft(null, item.id)
                }
            }
        }
    }
    // The draft is written in onStop, so it also survives when Android ends the app (DA-1523).
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, item.id) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) writeDraftNow()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            writeDraftNow()
        }
    }
    // Back closes the keyboard first; then asks, while there are changes. Without changes back works as usual.
    val imeVisible = WindowInsets.ime.getBottom(LocalDensity.current) > 0
    BackHandler(enabled = dirty && !discarding && conflict == null) {
        when {
            imeVisible -> keyboard?.hide()
            saving -> {}
            else -> askLeave()
        }
    }

    AScreen(
        bar = {
            ABar(
                title = item.name,
                onClose = { askLeave() },
                textAction = ATextAction(
                    label = doneLabel,
                    enabled = !saving,
                    main = true,
                    onClick = {
                        if (!saving) {
                            if (dirty) save() else closeClean()
                        }
                    },
                ),
            )
        },
        scroll = null,
    ) {
        Column(Modifier.fillMaxSize().navigationBarsPadding()) {
            if (status != null) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = AkSize.gutter)
                        .padding(top = 8.dp, bottom = 4.dp)
                        .semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (dirty) {
                        Box(Modifier.size(8.dp).background(c.amber, CircleShape).clearAndSetSemantics {})
                        Spacer(Modifier.width(8.dp))
                    }
                    Text(status, style = Ak.type.sub, color = c.sub)
                }
            }
            BasicTextField(
                value = field,
                onValueChange = { field = it },
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .focusRequester(focusRequester)
                    .semantics { contentDescription = fieldLabel }
                    .padding(start = AkSize.gutter, end = AkSize.gutter, top = 8.dp, bottom = 8.dp),
                textStyle = mono,
                cursorBrush = SolidColor(c.amberDeep),
                keyboardOptions = keyboardOptions,
                visualTransformation = if (markdown) marks else VisualTransformation.None,
            )
        }
    }

    if (discarding) {
        EditorUnsavedDialog(
            onSave = {
                discarding = false
                save()
            },
            onDiscard = { discardChanges() },
            onKeepEditing = {
                discarding = false
                refocus++
            },
        )
    }
    val shownConflict = conflict
    if (shownConflict != null) {
        EditorConflictSheet(
            name = item.name,
            mineText = field.text,
            theirsText = doc.text,
            version = shownConflict.version,
            onDismiss = {
                conflict = null
                refocus++
            },
            choose = { choice ->
                conflict = null
                when (choice) {
                    ConflictChoice.KeepBoth -> keepBoth()
                    ConflictChoice.Overwrite -> saveOverNewer()
                    ConflictChoice.Skip -> discardForNewer()
                }
            },
        )
    }
    val shownFailure = failure
    if (shownFailure != null) {
        EditorFailureDialog(
            title = failureTitle,
            text = shownFailure,
            asNew = asNew,
            onDismiss = {
                failure = null
                asNew = false
                refocus++
            },
            onAsNew = {
                failure = null
                asNew = false
                keepBoth()
            },
        )
    }
}
