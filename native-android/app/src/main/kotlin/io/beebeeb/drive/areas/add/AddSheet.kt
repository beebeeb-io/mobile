package io.beebeeb.drive.areas.add

import android.content.pm.PackageManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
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
import io.beebeeb.drive.core.AddChoice
import io.beebeeb.drive.core.FileID
import io.beebeeb.drive.core.Route
import io.beebeeb.drive.core.Router
import io.beebeeb.drive.core.Services
import io.beebeeb.drive.kit.words
import io.beebeeb.kit.ADialog
import io.beebeeb.kit.ADialogAction
import io.beebeeb.kit.AField
import io.beebeeb.kit.ALead
import io.beebeeb.kit.AList
import io.beebeeb.kit.ANote
import io.beebeeb.kit.ARow
import io.beebeeb.kit.ASheet
import io.beebeeb.kit.AkIcon
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import androidx.compose.ui.Modifier

/** The id of the sheet, dialog or screen this route draws, so it can close itself after a wait. */
@Composable
fun rememberPresentedId(router: Router): String? = remember { router.presented.value.lastOrNull()?.id }

/** Closes this screen only, even when something else opened on top of it. */
fun closePresented(router: Router, id: String?) {
    if (id == null) router.dismiss() else router.removePresented { it.id == id }
}

/** The rows of the add sheet (DA-0414, DA-1520). */
@Composable
fun AddRows(
    modifier: Modifier = Modifier,
    blocked: Boolean = false,
    offline: Boolean = false,
    blockedReason: String? = null,
    hasCamera: Boolean = true,
    onChoose: (AddChoice) -> Unit,
) {
    val off = blocked || offline
    val why = when {
        blocked -> blockedReason
        offline -> stringResource(R.string.add_needs_connection)
        else -> null
    }
    AList(modifier) {
        item {
            ARow(
                title = stringResource(R.string.add_new_folder),
                lead = ALead.Tile(AkIcon.FolderPlus),
                onClick = { onChoose(AddChoice.NewFolder) },
            )
        }
        item {
            ARow(
                title = stringResource(R.string.add_new_file),
                lead = ALead.Tile(AkIcon.Doc),
                sub = why,
                enabled = !off,
                onClick = if (off) null else { { onChoose(AddChoice.NewFile) } },
            )
        }
        item {
            ARow(
                title = stringResource(R.string.add_upload_photos),
                lead = ALead.Tile(AkIcon.Photo),
                sub = why,
                enabled = !off,
                onClick = if (off) null else { { onChoose(AddChoice.UploadPhotos) } },
            )
        }
        item {
            ARow(
                title = stringResource(R.string.add_upload_files),
                lead = ALead.Tile(AkIcon.File),
                sub = why,
                enabled = !off,
                onClick = if (off) null else { { onChoose(AddChoice.UploadFiles) } },
            )
        }
        item {
            ARow(
                title = stringResource(R.string.add_upload_folder),
                lead = ALead.Tile(AkIcon.Folder),
                sub = why,
                enabled = !off,
                onClick = if (off) null else { { onChoose(AddChoice.UploadFolder) } },
            )
        }
        if (hasCamera) {
            item {
                ARow(
                    title = stringResource(R.string.add_scan_document),
                    lead = ALead.Tile(AkIcon.Scan),
                    sub = why,
                    enabled = !off,
                    onClick = if (off) null else { { onChoose(AddChoice.ScanDocument) } },
                )
            }
            item {
                ARow(
                    title = stringResource(R.string.add_take_photo),
                    lead = ALead.Tile(AkIcon.Camera),
                    sub = why,
                    enabled = !off,
                    onClick = if (off) null else { { onChoose(AddChoice.TakePhoto) } },
                )
            }
        }
    }
}

/** The add sheet: no Cancel; a swipe down, back or a tap outside closes it (DA-0414). */
@Composable
fun AddSheet(
    onDismiss: () -> Unit,
    blocked: Boolean = false,
    offline: Boolean = false,
    blockedReason: String? = null,
    hasCamera: Boolean = true,
    onChoose: (AddChoice) -> Unit,
) {
    ASheet(onDismiss = onDismiss, title = stringResource(R.string.add_title)) {
        AddRows(blocked = blocked, offline = offline, blockedReason = blockedReason, hasCamera = hasCamera, onChoose = onChoose)
    }
}

/** Route.AddMenu: the sheet from the add button. Choosing a row closes it first, then opens that row's card. */
@Composable
fun AddMenuScreen(folder: FileID?, services: Services, router: Router) {
    val id = rememberPresentedId(router)
    val plan by services.plan.collectAsState()
    val online by services.system.online.collectAsState()
    val blocked = plan?.mayUpload == false
    val blockedReason = if (blocked) {
        plan?.notice?.takeIf { it.isNotBlank() } ?: stringResource(
            if (plan?.readOnly == true) R.string.storage_plan_read_only else R.string.storage_plan_full,
        )
    } else null
    val context = LocalContext.current
    val hasCamera = remember(context) { context.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY) }
    AddSheet(
        onDismiss = { closePresented(router, id) },
        blocked = blocked,
        offline = !online,
        blockedReason = blockedReason,
        hasCamera = hasCamera,
        onChoose = { choice ->
            closePresented(router, id)
            when (choice) {
                AddChoice.NewFile -> router.present(Route.NewFile(folder))
                AddChoice.ScanDocument -> router.cover(Route.Scan(folder))
                else -> router.present(Route.Add(folder, choice))
            }
        },
    )
}

/** Route.Add: one row of the add sheet opened directly: the New folder card or the picker of that row. */
@Composable
fun AddDirectScreen(folder: FileID?, choice: AddChoice, services: Services, router: Router) {
    when (choice) {
        AddChoice.NewFolder -> NewFolderDialog(folder, services, router)
        AddChoice.NewFile -> {
            val id = rememberPresentedId(router)
            LaunchedEffect(Unit) {
                closePresented(router, id)
                router.present(Route.NewFile(folder))
            }
        }
        AddChoice.ScanDocument -> {
            val id = rememberPresentedId(router)
            LaunchedEffect(Unit) {
                closePresented(router, id)
                router.cover(Route.Scan(folder))
            }
        }
        AddChoice.UploadPhotos, AddChoice.UploadFiles, AddChoice.UploadFolder, AddChoice.TakePhoto ->
            PickerScreen(folder, choice, services, router)
    }
}

/** The New folder dialog (DA-0417): the name rules and words of Rename (DA-0410b). */
@Composable
fun NewFolderDialog(folder: FileID?, services: Services, router: Router) {
    val id = rememberPresentedId(router)
    val scope = rememberCoroutineScope()
    val online by services.system.online.collectAsState()
    val initial = stringResource(R.string.add_untitled_folder)
    var name by remember { mutableStateOf(initial) }
    var place by remember { mutableStateOf<String?>(null) }
    var taken by remember { mutableStateOf<String?>(null) }
    var failed by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val focus = remember { FocusRequester() }
    val failText = stringResource(R.string.add_could_not_create)
    val close = { closePresented(router, id) }

    LaunchedEffect(folder) {
        place = folder?.let { runCatching { services.files.item(it).name }.getOrNull() }
    }
    LaunchedEffect(Unit) {
        val free = runCatching { services.transfers.freeName(initial, folder) }.getOrNull()
        if (!free.isNullOrBlank() && free != initial) name = free
        delay(80)
        runCatching { focus.requestFocus() }
    }

    val trimmed = name.trim()
    val syntax = when {
        trimmed.isEmpty() -> stringResource(R.string.add_name_empty)
        trimmed.contains('/') -> stringResource(R.string.add_name_slash)
        trimmed.length > 255 -> stringResource(R.string.add_name_long)
        else -> null
    }
    val takenText = taken?.let { stringResource(R.string.add_name_taken_folder, it) }
    val error = syntax ?: takenText ?: failed
    val canCreate = trimmed.isNotEmpty() && syntax == null && taken != trimmed && online && !busy
    val placeText = when {
        folder == null -> stringResource(R.string.add_place_files)
        place == null -> stringResource(R.string.add_place_here)
        else -> place.orEmpty()
    }
    val hint = stringResource(R.string.add_goes_into, placeText)

    LaunchedEffect(trimmed) {
        failed = null
        if (syntax != null) {
            taken = null
            return@LaunchedEffect
        }
        delay(250)
        val free = runCatching { services.transfers.freeName(trimmed, folder) }.getOrNull()
        taken = if (free != null && free != trimmed) trimmed else null
    }

    val submit: () -> Unit = {
        if (canCreate) {
            failed = null
            busy = true
            scope.launch {
                try {
                    val made = services.files.newFolder(trimmed, folder)
                    close()
                    router.push(Route.Folder(made.id))
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    failed = e.words ?: failText
                } finally {
                    busy = false
                }
            }
        }
    }

    ADialog(
        title = stringResource(R.string.add_new_folder),
        onDismiss = close,
        actions = listOf(
            ADialogAction(label = stringResource(R.string.add_cancel), onClick = close),
            ADialogAction(
                label = stringResource(R.string.add_create),
                enabled = canCreate,
                busy = busy,
                onClick = submit,
            ),
        ),
    ) {
        AField(
            value = name,
            onValueChange = { name = it },
            label = stringResource(R.string.add_name),
            hint = hint,
            error = error,
            focusRequester = focus,
            imeAction = ImeAction.Done,
            onImeAction = submit,
            selectAll = true,
        )
        if (!online) ANote(stringResource(R.string.add_needs_connection), follows = true)
    }
}
