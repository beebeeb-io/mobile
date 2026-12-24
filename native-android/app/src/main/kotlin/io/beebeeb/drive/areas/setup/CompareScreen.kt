package io.beebeeb.drive.areas.setup

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import io.beebeeb.drive.R
import io.beebeeb.drive.core.FileItem
import io.beebeeb.drive.core.PreviewSettings
import io.beebeeb.drive.core.Router
import io.beebeeb.drive.core.Services
import io.beebeeb.kit.ABtn
import io.beebeeb.kit.ABtnKind
import io.beebeeb.kit.ABtnSize
import io.beebeeb.kit.AIcon
import io.beebeeb.kit.Ak
import io.beebeeb.kit.AkIcon
import io.beebeeb.kit.ASeg
import io.beebeeb.kit.BeebeebTheme
import java.io.ByteArrayOutputStream
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** The pictures the compare shows: the full original and the preview, with both sizes in bytes. */
internal data class CompareImages(
    val original: Bitmap,
    val preview: Bitmap,
    val originalSize: Long,
    val previewSize: Long,
)

/** DA-0209: Compare the original with a preview, full screen on black; also opened from Settings (DA-0745). */
@Composable
fun CompareScreen(services: Services, router: Router, onClose: (() -> Unit)? = null) {
    BeebeebTheme(dark = true) {
        val context = LocalContext.current
        val view = LocalView.current
        DisposableEffect(Unit) {
            val window = context.findActivity()?.window
            val controller = window?.let { WindowCompat.getInsetsController(it, view) }
            val oldStatus = controller?.isAppearanceLightStatusBars
            val oldNav = controller?.isAppearanceLightNavigationBars
            controller?.isAppearanceLightStatusBars = false
            controller?.isAppearanceLightNavigationBars = false
            onDispose {
                if (oldStatus != null) controller.isAppearanceLightStatusBars = oldStatus
                if (oldNav != null) controller.isAppearanceLightNavigationBars = oldNav
            }
        }
        Box(Modifier.fillMaxSize().background(Color.Black)) {
            CompareBody(services, router, onClose)
        }
    }
}

@Composable
private fun CompareBody(services: Services, router: Router, onClose: (() -> Unit)?) {
    val context = LocalContext.current
    val canHeic = remember { canMakeHeic() }
    var chosen by remember { mutableStateOf<PreviewSettings?>(null) }
    var mode by remember { mutableStateOf(CompareMode.Wipe) }
    var sample by remember { mutableStateOf<FileItem?>(null) }
    var picked by remember { mutableStateOf<Uri?>(null) }
    var images by remember { mutableStateOf<CompareImages?>(null) }
    var loading by remember { mutableStateOf(true) }
    var failed by remember { mutableStateOf(false) }
    var reload by remember { mutableIntStateOf(0) }
    var estimates by remember { mutableStateOf<Map<String, Long>>(emptyMap()) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) picked = uri
    }

    LaunchedEffect(Unit) {
        val start = router.compareStart.value
        router.setCompareStart(null)
        val initial = start
            ?: router.comparedPreviews.value
            ?: try {
                services.photos.previewSettings()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            ?: defaultPreviews(canHeic)
        chosen = initial.copy(enabled = true)
        sample = try {
            withContext(Dispatchers.IO) { newestPhoto(services) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    LaunchedEffect(chosen, sample?.id, picked, reload) {
        val settings = chosen ?: return@LaunchedEffect
        val uri = picked
        val id = sample?.id
        if (uri == null && id == null) {
            images = null
            loading = false
            return@LaunchedEffect
        }
        loading = true
        failed = false
        try {
            images = withContext(Dispatchers.IO) {
                if (uri != null) {
                    localImages(context, uri, settings)
                } else {
                    val pair = comparePair(services, id!!, settings)
                    val full = BitmapFactory.decodeByteArray(pair.original, 0, pair.original.size)
                    val small = BitmapFactory.decodeByteArray(pair.preview, 0, pair.preview.size)
                    if (full == null || small == null) throw IllegalStateException("decode")
                    CompareImages(
                        original = full,
                        preview = small,
                        originalSize = sample?.size?.takeIf { it > 0 } ?: pair.original.size.toLong(),
                        previewSize = pair.preview.size.toLong(),
                    )
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            images = null
            failed = true
        } finally {
            loading = false
        }
    }

    LaunchedEffect(sample?.id, picked, reload) {
        val id = sample?.id ?: return@LaunchedEffect
        if (picked != null) return@LaunchedEffect
        val formats = if (canHeic) PreviewSettings.Format.entries else listOf(PreviewSettings.Format.Jpeg)
        val result = mutableMapOf<String, Long>()
        withContext(Dispatchers.IO) {
            for (format in formats) {
                for (pixels in PreviewSettings.sizes) {
                    val pair = try {
                        comparePair(services, id, PreviewSettings(true, format, pixels))
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        null
                    }
                    if (pair != null) result["${format.name}:$pixels"] = pair.preview.size.toLong()
                }
            }
        }
        estimates = result
    }

    fun close() {
        chosen?.let { router.setComparedPreviews(it) }
        if (onClose != null) onClose() else router.dismiss()
    }

    BackHandler(enabled = true) { close() }

    val settings = chosen ?: defaultPreviews(canHeic)
    val sizeNames = mapOf(
        1280 to stringResource(R.string.setup_previews_size_720),
        1920 to stringResource(R.string.setup_previews_size_1080),
        2560 to stringResource(R.string.setup_previews_size_2k),
        3840 to stringResource(R.string.setup_previews_size_4k),
    )
    val formatNames = mapOf(
        PreviewSettings.Format.Heic to stringResource(R.string.setup_previews_heic),
        PreviewSettings.Format.Jpeg to stringResource(R.string.setup_previews_jpeg),
    )
    val sizeNow = sizeNames[settings.pixels] ?: stringResource(R.string.setup_previews_size_4k)
    val formatNow = formatNames[settings.format] ?: stringResource(R.string.setup_previews_jpeg)
    val missing = picked == null && sample == null

    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth().padding(start = 8.dp, end = 16.dp, top = 12.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val closeLabel = stringResource(R.string.compare_close)
            Box(
                Modifier.size(48.dp).clip(CircleShape)
                    .clickable(role = Role.Button) { close() }
                    .semantics { contentDescription = closeLabel },
                contentAlignment = Alignment.Center,
            ) {
                AIcon(AkIcon.Close, size = 24.dp, tint = Color.White)
            }
            Spacer(Modifier.width(8.dp))
            ASeg(
                items = listOf(
                    stringResource(R.string.compare_mode_stacked),
                    stringResource(R.string.compare_mode_wipe),
                    stringResource(R.string.compare_mode_hold),
                ),
                selected = mode.ordinal,
                onSelect = { index -> mode = CompareMode.entries.getOrElse(index) { CompareMode.Wipe } },
                modifier = Modifier.weight(1f),
            )
        }
        Box(Modifier.fillMaxWidth().weight(1f)) {
            val picture = images
            when {
                loading -> Text(
                    stringResource(R.string.compare_loading),
                    Modifier.align(Alignment.Center),
                    style = Ak.type.body,
                    color = Color.White.copy(alpha = 0.7f),
                )
                failed -> Column(
                    Modifier.align(Alignment.Center),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(stringResource(R.string.compare_failed), style = Ak.type.body, color = Color.White)
                    Spacer(Modifier.height(8.dp))
                    ABtn(
                        label = stringResource(R.string.compare_try_again),
                        onClick = { reload++ },
                        kind = ABtnKind.Text,
                        size = ABtnSize.Medium,
                    )
                }
                missing || picture == null -> Column(
                    Modifier.align(Alignment.Center).padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(stringResource(R.string.compare_none_title), style = Ak.type.head, color = Color.White)
                    Spacer(Modifier.height(8.dp))
                    Text(
                        stringResource(R.string.compare_none_text),
                        style = Ak.type.body,
                        color = Color.White.copy(alpha = 0.7f),
                        textAlign = TextAlign.Center,
                    )
                }
                else -> ComparePhoto(
                    modifier = Modifier.fillMaxSize(),
                    mode = mode,
                    images = picture,
                    originalLabel = stringResource(
                        R.string.compare_original,
                        formatBytes(picture.originalSize),
                    ),
                    previewLabel = stringResource(
                        R.string.compare_side,
                        sizeNow,
                        formatNow,
                        formatBytes(picture.previewSize),
                    ),
                    previewAlt = stringResource(R.string.compare_preview_alt, sizeNow, formatNow),
                    dividerLabel = stringResource(R.string.compare_divider),
                )
            }
        }
        Text(
            stringResource(R.string.compare_hint),
            Modifier.fillMaxWidth().padding(bottom = 4.dp),
            style = Ak.type.cap,
            color = Color.White.copy(alpha = 0.6f),
            textAlign = TextAlign.Center,
        )
        CompareChoices(
            settings = settings,
            canHeic = canHeic,
            sizeNames = sizeNames,
            formatNames = formatNames,
            estimates = estimates,
            hasEstimate = picked == null && sample != null,
            onChoose = { next -> chosen = next.copy(enabled = true) },
            onPickPhoto = {
                picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
            },
        )
    }
}
