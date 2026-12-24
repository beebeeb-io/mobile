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
import android.graphics.BitmapFactory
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

/** DA-0203b: Photo access is off. Goes on by itself as soon as Android says photos are allowed. */
@Composable
internal fun PhotoAccessOffStep(
    services: Services,
    onNext: () -> Unit,
    onNotNow: () -> Unit,
    onSkip: () -> Unit,
) {
    val context = LocalContext.current
    LaunchedEffect(Unit) {
        while (true) {
            val state = try {
                services.system.permission(Permission.Photos)
            } catch (_: Exception) {
                PermissionState.NotAsked
            }
            if (state.allows) {
                try {
                    val current = services.backup.settings.value
                    services.backup.update(current.copy(photos = true, wifiOnly = !SetupMemory.mobileData(context)))
                } catch (_: Exception) {
                    // The step goes on as the drawing says; the Backups page shows the setting as it stands.
                }
                onNext()
                break
            }
            delay(500)
        }
    }
    SetupScaffold(
        step = 3,
        icon = AkIcon.Photo,
        title = stringResource(R.string.setup_photo_off_title),
        text = stringResource(R.string.setup_photo_off_text),
        main = stringResource(R.string.setup_photo_off_open),
        onMain = { services.system.openSettings() },
        onNotNow = onNotNow,
        onSkip = onSkip,
    ) {
        ANumbered(
            listOf(
                ANumberedItem(stringResource(R.string.setup_photo_off_step1)),
                ANumberedItem(stringResource(R.string.setup_photo_off_step2)),
                ANumberedItem(stringResource(R.string.setup_photo_off_step3)),
            ),
        )
        Spacer(Modifier.height(8.dp))
        SmallNote(stringResource(R.string.setup_photo_off_note))
    }
}

/** DA-0204: Thumbnails and previews. */
@Composable
internal fun PreviewsStep(
    services: Services,
    router: Router,
    onNext: () -> Unit,
    onSkip: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val canHeic = remember { canMakeHeic() }
    var chosen by remember { mutableStateOf(SetupMemory.previews(context, canHeic)) }
    var usage by remember { mutableStateOf<PreviewUsage?>(null) }
    var hasAccess by remember { mutableStateOf(false) }
    var sample by remember { mutableStateOf<FileItem?>(null) }
    var previewBytes by remember { mutableStateOf<ByteArray?>(null) }
    var originalSize by remember { mutableStateOf<Long?>(null) }
    var limitBytes by remember { mutableStateOf(20L * GIGABYTE) }
    var range by remember { mutableStateOf(1L * GIGABYTE..100L * GIGABYTE) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val saveFailed = stringResource(R.string.setup_previews_save_failed)
    val compared by router.comparedPreviews.collectAsState()

    LaunchedEffect(Unit) {
        hasAccess = try {
            services.system.permission(Permission.Photos).allows
        } catch (_: Exception) {
            false
        }
        if (hasAccess) {
            sample = try {
                withContext(Dispatchers.IO) { newestPhoto(services) }
            } catch (_: Exception) {
                null
            }
            try {
                val u = services.photos.usage(chosen)
                usage = u
                val first = u.cacheLimitRange.first
                val last = u.cacheLimitRange.last
                if (last > first) {
                    range = first..last
                    limitBytes = (20L * GIGABYTE).coerceIn(first, last)
                } else if (u.cacheLimit > 0) {
                    limitBytes = u.cacheLimit
                }
            } catch (_: Exception) {
                usage = null
            }
        }
    }

    LaunchedEffect(sample, chosen) {
        val id = sample?.id ?: return@LaunchedEffect
        try {
            val pair = comparePair(services, id, chosen)
            previewBytes = pair.preview
            originalSize = sample?.size?.takeIf { it > 0 } ?: pair.original.size.toLong()
        } catch (_: Exception) {
            previewBytes = null
        }
        usage = runCatching { services.photos.usage(chosen) }.getOrNull()
    }

    LaunchedEffect(compared) {
        val picked = compared ?: return@LaunchedEffect
        chosen = picked.copy(enabled = true)
        SetupMemory.savePreviews(context, chosen)
        router.setComparedPreviews(null)
    }

    fun openCompare() {
        router.setComparedPreviews(chosen)
        router.push(Route.PhotoCompare)
    }

    fun saveAndGo() {
        scope.launch {
            busy = true
            error = null
            val oldLimit = usage?.cacheLimit
            try {
                val wanted = chosen.copy(enabled = true)
                services.photos.setCacheLimit(limitBytes)
                services.photos.apply(wanted)
                SetupMemory.savePreviews(context, wanted)
                onNext()
            } catch (e: Exception) {
                if (oldLimit != null && oldLimit > 0) runCatching { services.photos.setCacheLimit(oldLimit) }
                error = e.setupMessage(saveFailed)
            } finally {
                busy = false
            }
        }
    }

    val sizes = PreviewSettings.sizes
    val sizeIndex = sizes.indexOf(chosen.pixels).takeIf { it >= 0 } ?: sizes.lastIndex
    val sizeNames = listOf(
        stringResource(R.string.setup_previews_size_720),
        stringResource(R.string.setup_previews_size_1080),
        stringResource(R.string.setup_previews_size_2k),
        stringResource(R.string.setup_previews_size_4k),
    )
    val formatNames = listOf(
        stringResource(R.string.setup_previews_heic),
        stringResource(R.string.setup_previews_jpeg),
    )
    val gbRange = (range.first.toFloat() / GIGABYTE)..(range.last.toFloat() / GIGABYTE)
    val span = (gbRange.endInclusive - gbRange.start).takeIf { it > 0f } ?: 1f
    val gbNow = limitBytes.toFloat() / GIGABYTE
    val fraction = ((gbNow - gbRange.start) / span).coerceIn(0f, 1f)
    val hintPattern = stringResource(R.string.setup_preview_hint)

    SetupScaffold(
        step = 4,
        title = stringResource(R.string.setup_previews_title),
        text = stringResource(R.string.setup_previews_text),
        main = stringResource(R.string.setup_continue),
        onMain = { saveAndGo() },
        mainBusy = busy,
        onNotNow = {
            SetupMemory.savePreviews(context, chosen)
            onNext()
        },
        onSkip = onSkip,
        error = error,
    ) {
        val shape = RoundedCornerShape(16.dp)
        Box(
            Modifier
                .fillMaxWidth()
                .padding(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 16.dp)
                .height(136.dp)
                .clip(shape)
                .clickable(onClick = { openCompare() }),
        ) {
            AThumb(
                modifier = Modifier.fillMaxSize(),
                size = null,
                radius = 16.dp,
                spoken = stringResource(R.string.setup_previews_sample),
            ) {
                val bytes = previewBytes
                val bitmap = remember(bytes) {
                    bytes?.let { runCatching { BitmapFactory.decodeByteArray(it, 0, it.size)?.asImageBitmap() }.getOrNull() }
                }
                if (bitmap != null) {
                    Image(bitmap, contentDescription = null, modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                }
            }
            val hint = if (sample != null && previewBytes != null) {
                hintPattern.format(
                    sizeNames[sizeIndex],
                    formatNames[if (chosen.format == PreviewSettings.Format.Heic) 0 else 1],
                    formatBytes(previewBytes!!.size.toLong()),
                    formatBytes(originalSize ?: 0L),
                )
            } else null
            if (hint != null) {
                Box(
                    Modifier.align(Alignment.BottomStart).padding(8.dp).clip(RoundedCornerShape(8.dp))
                        .background(Color.Black.copy(alpha = 0.55f)),
                ) {
                    DarkHint(hint)
                }
            }
            ABtn(
                label = stringResource(R.string.setup_previews_compare),
                onClick = { openCompare() },
                modifier = Modifier.align(Alignment.TopEnd).padding(8.dp),
                kind = ABtnKind.Outline,
                size = ABtnSize.Small,
            )
        }
        SetupPick(
            label = stringResource(R.string.setup_previews_size),
            items = sizeNames,
            selected = sizeIndex,
            onSelect = { index -> chosen = chosen.copy(pixels = sizes.getOrElse(index) { chosen.pixels }) },
        )
        if (canHeic) {
            SetupPick(
                label = stringResource(R.string.setup_previews_format),
                items = formatNames,
                selected = if (chosen.format == PreviewSettings.Format.Heic) 0 else 1,
                onSelect = { index ->
                    chosen = chosen.copy(format = if (index == 0) PreviewSettings.Format.Heic else PreviewSettings.Format.Jpeg)
                },
            )
        } else {
            SetupPick(
                label = stringResource(R.string.setup_previews_format),
                items = listOf(formatNames[1]),
                selected = 0,
                onSelect = {},
            )
        }
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(stringResource(R.string.setup_previews_space), style = Ak.type.body, color = Ak.colors.ink)
            Text(formatBytes(limitBytes, decimals = false), style = Ak.type.body, color = Ak.colors.ink)
        }
        ASlider(
            value = fraction,
            onValueChange = { f ->
                val gb = gbRange.start + f * span
                limitBytes = (gb.toDouble() * GIGABYTE).toLong()
            },
            modifier = Modifier.padding(horizontal = 16.dp),
            label = stringResource(R.string.setup_previews_space_label),
            valueText = { f -> formatBytes(((gbRange.start + f * span).toDouble() * GIGABYTE).toLong()) },
        )
        val estimate = usage?.estimatedBytes
        if (estimate != null) {
            val photoCount = String.format(Locale.getDefault(), "%,d", usage?.photos ?: 0)
            if (estimate <= limitBytes) {
                Text(
                    stringResource(R.string.setup_previews_fit, photoCount, formatBytes(estimate)),
                    Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                    style = Ak.type.sub,
                    color = Ak.colors.ink2,
                )
            } else {
                Text(
                    stringResource(R.string.setup_previews_over, formatBytes(estimate), photoCount),
                    Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                    style = Ak.type.sub,
                    color = Ak.colors.ink2,
                )
                SmallNote(stringResource(R.string.setup_previews_over_hint))
            }
            Text(
                stringResource(R.string.setup_previews_also, formatBytes(usage?.storedBytes ?: estimate)),
                Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                style = Ak.type.sub,
                color = Ak.colors.sub,
            )
        } else if (!hasAccess) {
            SmallNote(stringResource(R.string.setup_previews_no_access))
        } else if (sample == null) {
            SmallNote(stringResource(R.string.setup_previews_no_photos))
        }
    }
}
