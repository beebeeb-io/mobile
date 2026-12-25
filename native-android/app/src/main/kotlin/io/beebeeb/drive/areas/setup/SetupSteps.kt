package io.beebeeb.drive.areas.setup

import android.content.Context
import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.beebeeb.drive.R
import io.beebeeb.drive.core.FileItem
import io.beebeeb.drive.core.Permission
import io.beebeeb.drive.core.PermissionState
import io.beebeeb.drive.core.PreviewSettings
import io.beebeeb.drive.core.PreviewUsage
import io.beebeeb.drive.core.Route
import io.beebeeb.drive.core.Router
import io.beebeeb.drive.core.Services
import io.beebeeb.kit.ABtn
import io.beebeeb.kit.ABtnKind
import io.beebeeb.kit.ABtnSize
import io.beebeeb.kit.AGroup
import io.beebeeb.kit.ANumbered
import io.beebeeb.kit.ANumberedItem
import io.beebeeb.kit.ASlider
import io.beebeeb.kit.ASwitchRow
import io.beebeeb.kit.AThumb
import io.beebeeb.kit.Ak
import io.beebeeb.kit.AkIcon
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** DA-0203: Back up your photos. */
@Composable
internal fun PhotosStep(
    services: Services,
    onNext: () -> Unit,
    onPhotoAccessOff: () -> Unit,
    onSkip: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var choice by remember { mutableStateOf(SetupMemory.photosChoice(context)) }
    var mobileData by remember { mutableStateOf(SetupMemory.mobileData(context)) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val failed = stringResource(R.string.setup_photos_failed)
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia()) { uris ->
        if (uris.isNotEmpty()) {
            scope.launch {
                busy = true
                error = null
                try {
                    turnOnPhotos(context, services, mobileData, uris)
                    onNext()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    error = e.setupMessage(failed)
                } finally {
                    busy = false
                }
            }
        }
    }

    fun askSelected() {
        if (Build.VERSION.SDK_INT < 34) {
            // Android 13 and older ask nothing for selected photos: the picker is the question.
            picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo))
            return
        }
        scope.launch {
            busy = true
            error = null
            try {
                when (services.system.ask(Permission.Photos)) {
                    PermissionState.Granted ->
                        picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo))
                    PermissionState.Limited -> {
                        turnOnPhotos(context, services, mobileData, null)
                        onNext()
                    }
                    PermissionState.Denied, PermissionState.NotAsked -> onPhotoAccessOff()
                }
            } catch (e: Exception) {
                error = e.setupMessage(failed)
            } finally {
                busy = false
            }
        }
    }

    fun askAll() {
        scope.launch {
            busy = true
            error = null
            try {
                when (services.system.ask(Permission.Photos)) {
                    PermissionState.Granted, PermissionState.Limited -> {
                        turnOnPhotos(context, services, mobileData, null)
                        onNext()
                    }
                    PermissionState.Denied, PermissionState.NotAsked -> onPhotoAccessOff()
                }
            } catch (e: Exception) {
                error = e.setupMessage(failed)
            } finally {
                busy = false
            }
        }
    }

    SetupScaffold(
        step = 3,
        icon = AkIcon.Photo,
        title = stringResource(R.string.setup_photos_title),
        text = stringResource(R.string.setup_photos_text),
        main = stringResource(R.string.setup_photos_turn_on),
        onMain = { if (choice == 0) askAll() else askSelected() },
        mainBusy = busy,
        onNotNow = onNext,
        onSkip = onSkip,
        error = error,
    ) {
        SetupPhotoChoiceGroup(
            choice = choice,
            onChoice = {
                choice = it
                SetupMemory.saveDraft(context, choice, mobileData)
            },
        )
        AGroup {
            item {
                ASwitchRow(
                    title = stringResource(R.string.setup_photos_mobile),
                    checked = mobileData,
                    onCheckedChange = {
                        mobileData = it
                        SetupMemory.saveDraft(context, choice, mobileData)
                    },
                    sub = stringResource(R.string.setup_photos_mobile_sub),
                )
            }
        }
        Spacer(Modifier.height(8.dp))
        SmallNote(stringResource(R.string.setup_photos_note))
    }
}

/** Turns photo backup on with the choice made, after Android said yes. [uris] null means all photos. */
private suspend fun turnOnPhotos(
    context: Context,
    services: Services,
    mobileData: Boolean,
    uris: List<Uri>?,
) {
    if (uris != null) keepUriAccess(context, uris)
    val current = services.backup.settings.value
    services.backup.update(
        current.copy(
            photos = true,
            wifiOnly = !mobileData,
            albums = uris?.map { it.toString() },
        ),
    )
}
