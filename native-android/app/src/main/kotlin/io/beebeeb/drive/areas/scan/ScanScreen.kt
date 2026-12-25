package io.beebeeb.drive.areas.scan

import android.net.Uri
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import io.beebeeb.drive.R
import io.beebeeb.drive.areas.add.closePresented
import io.beebeeb.drive.areas.add.rememberPresentedId
import io.beebeeb.drive.core.FileID
import io.beebeeb.drive.core.Route
import io.beebeeb.drive.core.Router
import io.beebeeb.drive.core.Services
import io.beebeeb.drive.core.UploadSource
import io.beebeeb.drive.areas.add.Staging
import io.beebeeb.drive.kit.dayText
import io.beebeeb.drive.kit.words
import io.beebeeb.kit.ADialog
import io.beebeeb.kit.ADialogAction
import io.beebeeb.kit.AField
import io.beebeeb.kit.BeebeebTheme
import java.io.File
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private sealed interface ScanStep {
    data object Camera : ScanStep
    data object Viewer : ScanStep
}

/**
 * DA-0419 to DA-0419c: scan a document. The camera page takes pages; every page opens the check page where
 * pages can be retaken, added and saved as one PDF into the folder the person was in.
 *
 * The pages stand in memory only until Save: nothing is written to the phone before that, so nothing is left when
 * the scan is cancelled, the app closes or the app starts again. Save writes one PDF to the app's own cache for a
 * moment, makes it off the main thread, then hands it to [Services.transfers] and deletes it.
 */
@Composable
fun ScanScreen(folder: FileID?, services: Services, router: Router) {
    var pages by remember { mutableStateOf<List<ScanPage>>(emptyList()) }
    var selected by remember { mutableStateOf(0) }
    var step by remember { mutableStateOf<ScanStep>(ScanStep.Camera) }
    var retakeIndex by remember { mutableStateOf<Int?>(null) }
    var askDiscard by remember { mutableStateOf(false) }
    var askName by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var saveError by remember { mutableStateOf<String?>(null) }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val addFail = stringResource(R.string.add_could_not_add)
    val presented = rememberPresentedId(router)

    fun close() {
        closePresented(router, presented)
    }

    fun discard() {
        askDiscard = false
        pages = emptyList()
        retakeIndex = null
        close()
    }

    fun takePage(page: ScanPage) {
        val at = retakeIndex
        pages = if (at != null && at in pages.indices) {
            // The new page takes the place of the old one; the old one goes only now.
            pages.toMutableList().also { it[at] = page }
        } else {
            pages + page
        }
        selected = if (at != null && at in pages.indices) at else pages.lastIndex
        retakeIndex = null
        step = ScanStep.Viewer
    }

    fun save(name: String) {
        if (saving) return
        saving = true
        saveError = null
        val toSave = pages
        scope.launch {
            try {
                val file = File(Staging.cameraDir(context), name.replace('/', '-'))
                val before = services.transfers.conflicts.value.map { it.id }.toSet()
                try {
                    withContext(Dispatchers.Default) { ScanPdf.build(toSave.map { it.bitmap }, file) }
                    services.transfers.add(listOf(UploadSource.File(Uri.fromFile(file))), folder)
                } finally {
                    file.delete()
                }
                askName = false
                // The readable pages and the PDF are gone as soon as the encrypted copy is ready.
                pages = emptyList()
                close()
                services.transfers.conflicts.value.firstOrNull { it.id !in before }?.let { router.present(Route.Conflict(it.id)) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                saveError = e.words ?: addFail
            } finally {
                saving = false
            }
        }
    }

    when (step) {
        ScanStep.Camera -> {
            ScanCameraPage(
                services = services,
                onPage = { takePage(it) },
                onCancel = {
                    if (pages.isEmpty()) {
                        retakeIndex = null
                        close()
                    } else {
                        // Cancel after Retake keeps the old page; after Add another page the pages stand as they were.
                        retakeIndex = null
                        step = ScanStep.Viewer
                    }
                },
            )
        }
        ScanStep.Viewer -> {
            if (pages.isEmpty()) {
                LaunchedEffect(Unit) { close() }
            } else {
                ScanViewer(
                    pages = pages,
                    selected = selected,
                    saved = saving,
                    onSelect = { selected = it },
                    onRetake = {
                        retakeIndex = selected
                        step = ScanStep.Camera
                    },
                    onAddAnother = {
                        retakeIndex = null
                        step = ScanStep.Camera
                    },
                    onSave = {
                        saveError = null
                        askName = true
                    },
                    onDiscard = { askDiscard = true },
                )
                if (askDiscard) {
                    val cancel = stringResource(R.string.scan_cancel)
                    val discardLabel = stringResource(R.string.scan_discard)
                    BeebeebTheme(dark = true) {
                        ADialog(
                            title = stringResource(R.string.scan_discard_title),
                            onDismiss = { askDiscard = false },
                            actions = listOf(
                                ADialogAction(label = cancel, onClick = { askDiscard = false }),
                                ADialogAction(label = discardLabel, danger = true, onClick = { discard() }),
                            ),
                        )
                    }
                }
                if (askName) {
                    ScanNameDialog(
                        folder = folder,
                        services = services,
                        saving = saving,
                        error = saveError,
                        onDismiss = { if (!saving) { askName = false; saveError = null } },
                        onSave = { save(it) },
                    )
                }
            }
        }
    }
}

/**
 * DA-0419c: Name your scan. The dialog of Rename (DA-0410) in the dark theme, the field focused on opening,
 * the name given as "Scan 12 Oct.pdf" and the enter key the same as Save.
 */
@Composable
private fun ScanNameDialog(
    folder: FileID?,
    services: Services,
    saving: Boolean,
    error: String?,
    onDismiss: () -> Unit,
    onSave: (String) -> Unit,
) {
    val context = LocalContext.current
    val title = stringResource(R.string.scan_name_title)
    val label = stringResource(R.string.actions_name)
    val cancel = stringResource(R.string.scan_cancel)
    val saveLabel = stringResource(R.string.scan_save)
    val emptyText = stringResource(R.string.actions_name_empty)
    val slashText = stringResource(R.string.actions_name_slash)
    val longText = stringResource(R.string.actions_name_long)
    val focus = remember { FocusRequester() }

    var ready by remember { mutableStateOf(false) }
    var value by remember { mutableStateOf("") }
    var takenName by remember { mutableStateOf<String?>(null) }
    var checked by remember { mutableStateOf(true) }

    LaunchedEffect(Unit) {
        val day = Instant.now().dayText()
        val wanted = context.getString(R.string.scan_default_name, day)
        val free = try {
            services.transfers.freeName("$wanted.pdf", folder)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            "$wanted.pdf"
        }
        value = free
        ready = true
        delay(120)
        focus.requestFocus()
    }

    val trimmed = value.trim()
    val problem: String? = when {
        trimmed.isEmpty() -> emptyText
        trimmed.contains('/') -> slashText
        trimmed.length > 255 -> longText
        else -> null
    }
    val clean = if (trimmed.endsWith(".pdf", ignoreCase = true)) trimmed else "$trimmed.pdf"
    val canSave = ready && problem == null && checked && takenName == null && !saving

    // The line for a name that is taken, as Rename (DA-0410b): looked at a moment after typing stops.
    LaunchedEffect(value, ready) {
        if (!ready || problem != null || trimmed.isEmpty()) {
            checked = true
            takenName = null
            return@LaunchedEffect
        }
        checked = false
        delay(250)
        try {
            val free = services.transfers.freeName(clean, folder)
            takenName = if (free != clean) clean else null
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            takenName = null
        }
        checked = true
    }

    val errorLine = when {
        problem != null -> problem
        takenName != null -> context.getString(R.string.actions_name_taken_file, takenName ?: "")
        error != null -> error
        else -> null
    }
    val submit: () -> Unit = { if (canSave) onSave(clean) }

    BeebeebTheme(dark = true) {
        ADialog(
            title = title,
            onDismiss = { if (!saving) onDismiss() },
            actions = listOf(
                ADialogAction(label = cancel, enabled = !saving, onClick = { if (!saving) onDismiss() }),
                ADialogAction(
                    label = saveLabel,
                    enabled = canSave,
                    busy = saving,
                    onClick = submit,
                ),
            ),
        ) {
            AField(
                value = value,
                onValueChange = { if (!saving) { value = it; takenName = null } },
                label = label,
                error = errorLine,
                enabled = !saving,
                singleLine = true,
                imeAction = ImeAction.Done,
                onImeAction = submit,
                focusRequester = focus,
                selectAll = true,
                selectTo = value.lastIndexOf('.').takeIf { it > 0 },
            )
        }
    }
}
