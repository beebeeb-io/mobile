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

@Composable
internal fun CompareChoices(
    settings: PreviewSettings,
    canHeic: Boolean,
    sizeNames: Map<Int, String>,
    formatNames: Map<PreviewSettings.Format, String>,
    estimates: Map<String, Long>,
    hasEstimate: Boolean,
    onChoose: (PreviewSettings) -> Unit,
    onPickPhoto: () -> Unit,
) {
    Column(
        Modifier.fillMaxWidth().background(Ak.colors.sheet).padding(horizontal = 16.dp, vertical = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Row(Modifier.fillMaxWidth().selectableGroup(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (pixels in PreviewSettings.sizes) {
                CompareTile(
                    title = sizeNames[pixels] ?: "$pixels",
                    sub = estimates["${settings.format.name}:$pixels"]?.takeIf { hasEstimate }?.let { formatBytes(it) },
                    selected = settings.pixels == pixels,
                    modifier = Modifier.weight(1f),
                    onClick = { onChoose(settings.copy(pixels = pixels)) },
                )
            }
        }
        Spacer(Modifier.height(8.dp))
        Row(Modifier.fillMaxWidth().selectableGroup(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            val formats = if (canHeic) PreviewSettings.Format.entries else listOf(PreviewSettings.Format.Jpeg)
            for (format in formats) {
                CompareTile(
                    title = formatNames[format] ?: format.name,
                    sub = estimates["${format.name}:${settings.pixels}"]?.takeIf { hasEstimate }?.let { formatBytes(it) },
                    selected = settings.format == format,
                    modifier = Modifier.weight(1f),
                    onClick = { onChoose(settings.copy(format = format)) },
                )
            }
        }
        Spacer(Modifier.height(8.dp))
        ABtn(
            label = stringResource(R.string.compare_choose_photo),
            onClick = onPickPhoto,
            kind = ABtnKind.Text,
            size = ABtnSize.Medium,
            icon = AkIcon.Photo,
        )
    }
}

@Composable
internal fun CompareTile(
    title: String,
    sub: String?,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(10.dp)
    Column(
        modifier
            .clip(shape)
            .border(1.dp, if (selected) Ak.colors.amber else Color.White.copy(alpha = 0.25f), shape)
            .selectable(selected = selected, role = Role.RadioButton, onClick = onClick)
            .padding(vertical = 8.dp, horizontal = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(title, style = Ak.type.sub, color = Color.White, textAlign = TextAlign.Center)
        if (sub != null) {
            Text(sub, style = Ak.type.cap, color = Color.White.copy(alpha = 0.65f), textAlign = TextAlign.Center)
        }
    }
}

/** Makes a local picture from Android's picker: the full image and a preview scaled to the chosen size. */
internal fun localImages(context: Context, uri: Uri, settings: PreviewSettings): CompareImages {
    val bytes = readUri(context, uri)
    val full = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: throw IllegalStateException("image")
    val ratio = if (full.width > settings.pixels) settings.pixels.toFloat() / full.width else 1f
    val small = if (ratio < 1f) {
        Bitmap.createScaledBitmap(full, (full.width * ratio).roundToInt(), (full.height * ratio).roundToInt(), true)
    } else {
        full
    }
    val out = ByteArrayOutputStream()
    small.compress(
        when {
            settings.format == PreviewSettings.Format.Heic && Build.VERSION.SDK_INT >= 30 -> Bitmap.CompressFormat.WEBP_LOSSY
            else -> Bitmap.CompressFormat.JPEG
        },
        85,
        out,
    )
    return CompareImages(full, small, bytes.size.toLong(), out.size().toLong())
}
