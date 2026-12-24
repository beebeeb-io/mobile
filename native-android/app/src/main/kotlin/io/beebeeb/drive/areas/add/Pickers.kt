package io.beebeeb.drive.areas.add

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.core.content.FileProvider
import io.beebeeb.drive.R
import io.beebeeb.drive.core.AddChoice
import io.beebeeb.drive.core.FileID
import io.beebeeb.drive.core.Permission
import io.beebeeb.drive.core.PermissionState
import io.beebeeb.drive.core.Router
import io.beebeeb.drive.core.Services
import io.beebeeb.drive.core.UploadSource
import io.beebeeb.drive.kit.words
import io.beebeeb.kit.ADialog
import io.beebeeb.kit.ADialogAction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Route.Add for the rows that open a picker or the camera: Upload photos (DA-0416), Upload files (DA-0415),
 * Upload a folder (DA-0480) and Take a photo (DA-0418). Android draws the pickers and the camera app.
 */
@Composable
fun PickerScreen(folder: FileID?, choice: AddChoice, services: Services, router: Router) {
    val presented = rememberPresentedId(router)
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var denied by remember { mutableStateOf(false) }
    val failAdd = stringResource(R.string.add_could_not_add)
    val failRead = stringResource(R.string.add_could_not_read_folder)
    val close = { closePresented(router, presented) }
    val report: (Throwable, String) -> Unit = { e, fallback ->
        router.toast(e.words ?: fallback)
        close()
    }
    val addAndClose: (List<UploadSource>) -> Unit = { sources ->
        scope.launch {
            try {
                services.transfers.add(sources, folder)
                close()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                report(e, failAdd)
            }
        }
    }

    val files = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isEmpty()) {
            close()
        } else {
            scope.launch {
                try {
                    addAndClose(documents(context, uris))
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    report(e, failAdd)
                }
            }
        }
    }
    val photos = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(50)) { uris ->
        if (uris.isEmpty()) close() else addAndClose(uris.map { UploadSource.File(it) })
    }
    val tree = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri == null) {
            close()
        } else {
            scope.launch {
                try {
                    Staging.keep(context, uri)
                    FolderImport.run(context, uri, folder, services)
                    close()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    report(e, failRead)
                }
            }
        }
    }
    val stamp = remember { SimpleDateFormat("yyyy-MM-dd HH.mm.ss", Locale.US).format(Date()) }
    val cameraFile = remember { File(Staging.cameraDir(context), "Photo $stamp.jpg") }
    val camera = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        if (!ok) {
            cameraFile.delete()
            close()
        } else {
            addAndClose(listOf(UploadSource.Picked(cameraFile.name) { cameraFile }))
        }
    }

    LaunchedEffect(choice) {
        when (choice) {
            AddChoice.UploadPhotos -> photos.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo))
            AddChoice.UploadFiles -> files.launch(arrayOf("*/*"))
            AddChoice.UploadFolder -> tree.launch(null)
            AddChoice.TakePhoto -> {
                val known = services.system.permission(Permission.Camera)
                val now = if (known == PermissionState.NotAsked) services.system.ask(Permission.Camera) else known
                if (now.allows) {
                    val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", cameraFile)
                    camera.launch(uri)
                } else if (now == PermissionState.Denied) {
                    denied = true
                } else {
                    close()
                }
            }
            else -> close()
        }
    }

    BackHandler { close() }

    // Android's picker or camera app stands over this screen; only the camera question shows here.
    Box(Modifier.fillMaxSize())

    if (denied) {
        val cancel = stringResource(R.string.add_cancel)
        val settings = stringResource(R.string.add_open_settings)
        ADialog(
            title = stringResource(R.string.add_camera_title),
            text = stringResource(R.string.add_camera_text),
            onDismiss = { denied = false; close() },
            actions = listOf(
                ADialogAction(label = cancel, onClick = { denied = false; close() }),
                ADialogAction(label = settings, onClick = {
                    denied = false
                    services.system.openSettings()
                    close()
                }),
            ),
        )
    }
}

/** DA-0415: reads each chosen file from its own place, keeping Android's permission until the upload is done; copies only when that fails. */
private suspend fun documents(context: android.content.Context, uris: List<android.net.Uri>): List<UploadSource> =
    uris.map { uri ->
        if (Staging.keep(context, uri)) {
            UploadSource.File(uri)
        } else {
            val name = uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() } ?: "File"
            val copy = Staging.copy(context, uri, name)
                ?: throw IllegalStateException(context.getString(R.string.add_could_not_read_one, name))
            UploadSource.Picked(name) { copy }
        }
    }
