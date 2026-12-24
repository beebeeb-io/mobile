package io.beebeeb.drive.areas.backup

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.selection.selectableGroup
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
import io.beebeeb.drive.R
import io.beebeeb.drive.areas.setup.SetupOptionCard
import io.beebeeb.drive.areas.setup.keepUriAccess
import io.beebeeb.drive.core.BackupSettings
import io.beebeeb.drive.core.Permission
import io.beebeeb.drive.core.PermissionState
import io.beebeeb.drive.core.Router
import io.beebeeb.drive.core.Services
import io.beebeeb.drive.kit.words
import io.beebeeb.kit.AGroup
import io.beebeeb.kit.ANote
import io.beebeeb.kit.ABar
import io.beebeeb.kit.ARow
import io.beebeeb.kit.AScreen
import io.beebeeb.kit.AkIcon
import io.beebeeb.kit.LocalAScreenEnd
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import androidx.compose.ui.unit.dp

/** DA-0738: the choice between all photos and selected photos, and Android's photo access. */
@Composable
internal fun WhatToBackUpPage(
    services: Services,
    router: Router,
    settings: BackupSettings,
    onBack: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    BackHandler(onBack = onBack)
    var access by remember { mutableStateOf(PermissionState.Granted) }
    var showAccess by remember { mutableStateOf(false) }
    val allPhotos = stringResource(R.string.backup_all_photos)
    val selectedPhotos = stringResource(R.string.backup_selected_photos)
    val accessNone = stringResource(R.string.backup_access_none)
    val errSave = stringResource(R.string.backup_error_save)
    val optionAll = stringResource(R.string.backup_option_all_sub)
    val optionSelected = stringResource(R.string.backup_option_selected_sub)
    val androidNote = stringResource(R.string.backup_android_note)
    val accessLabel = stringResource(R.string.backup_photo_access)

    LaunchedEffect(Unit) {
        while (true) {
            access = services.system.permission(Permission.Photos)
            delay(1000)
        }
    }

    fun save(next: BackupSettings) {
        scope.launch {
            try {
                services.backup.update(next)
            } catch (c: CancellationException) {
                throw c
            } catch (e: Throwable) {
                router.toast(e.words ?: errSave)
            }
        }
    }

    /** Gives back the kept read access of photos that leave the selection. */
    fun releaseLeft(next: List<String>?) {
        val kept = next.orEmpty().toSet()
        for (old in settings.albums.orEmpty()) {
            if (old in kept) continue
            runCatching {
                context.contentResolver.releasePersistableUriPermission(Uri.parse(old), Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }
    }

    fun chooseAll() {
        scope.launch {
            val state = services.system.permission(Permission.Photos)
            if (!state.allows) {
                val result = services.system.ask(Permission.Photos)
                access = result
                if (!result.allows) {
                    releaseLeft(null)
                    save(settings.copy(albums = null))
                    if (result == PermissionState.Denied) showAccess = true
                    return@launch
                }
                releaseLeft(null)
                save(settings.copy(albums = null, photos = true))
                return@launch
            }
            releaseLeft(null)
            save(settings.copy(albums = null))
        }
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia()) { uris ->
        if (uris.isNotEmpty()) {
            val next = uris.map { it.toString() }
            releaseLeft(next)
            keepUriAccess(context, uris)
            save(settings.copy(albums = next, photos = true))
        }
    }

    fun chooseSelected() {
        picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo))
    }

    AScreen(
        bar = { ABar(title = stringResource(R.string.backup_what_title), onBack = onBack) },
        scroll = null,
    ) {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(bottom = LocalAScreenEnd.current),
        ) {
            item(key = "choice") {
                Column(Modifier.fillMaxWidth().selectableGroup().padding(vertical = 8.dp)) {
                    SetupOptionCard(
                        title = allPhotos,
                        sub = optionAll,
                        selected = settings.albums == null,
                        onClick = { chooseAll() },
                    )
                    SetupOptionCard(
                        title = selectedPhotos,
                        sub = optionSelected,
                        selected = settings.albums != null,
                        onClick = { chooseSelected() },
                    )
                }
            }
            item(key = "note") {
                ANote(
                    text = androidNote,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                )
            }
            item(key = "access") {
                AGroup(first = true) {
                    item {
                        ARow(
                            title = accessLabel,
                            sub = when (access) {
                                PermissionState.Granted -> allPhotos
                                PermissionState.Limited -> selectedPhotos
                                else -> accessNone
                            },
                            external = true,
                            onClick = { services.system.openSettings() },
                        )
                    }
                }
            }
        }
    }

    if (showAccess) {
        AccessNeededDialog(
            onDismiss = { showAccess = false },
            onOpen = {
                showAccess = false
                services.system.openSettings()
            },
        )
    }
}
