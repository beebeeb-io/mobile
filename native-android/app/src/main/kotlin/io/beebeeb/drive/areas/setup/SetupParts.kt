package io.beebeeb.drive.areas.setup

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.media.MediaCodecList
import android.net.Uri
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import io.beebeeb.drive.R
import io.beebeeb.drive.core.FileItem
import io.beebeeb.drive.core.FileKind
import io.beebeeb.drive.core.FirstRunState
import io.beebeeb.drive.core.Permission
import io.beebeeb.drive.core.PhotoSource
import io.beebeeb.drive.core.PreviewSettings
import io.beebeeb.drive.core.Services
import io.beebeeb.drive.core.SetupItem
import io.beebeeb.kit.AActions
import io.beebeeb.kit.ABtn
import io.beebeeb.kit.ABtnKind
import io.beebeeb.kit.ABtnSize
import io.beebeeb.kit.AScreen
import io.beebeeb.kit.ASeg
import io.beebeeb.kit.ASteps
import io.beebeeb.kit.ATile
import io.beebeeb.kit.Ak
import io.beebeeb.kit.AkIcon
import io.beebeeb.kit.AkSize
import java.math.BigDecimal
import java.math.RoundingMode
import kotlinx.coroutines.CancellationException

/** The steps of first-run setup, in the order drawn (DA-0201 to DA-0208). [bar] is the place in the row of eight. */
internal enum class SetupStage(val bar: Int) {
    Passkey(1),
    Lock(2),
    Photos(3),
    PhotoAccessOff(3),
    Previews(4),
    People(5),
    Files(6),
    Notifications(7),
    Summary(8),
}

/** What of the setup is kept on the phone: the step it was left at and the choices not saved to services yet. */
internal object SetupMemory {
    private const val FILE = "setup"
    private const val KEY_STAGE = "stage"
    private const val KEY_PHOTOS = "photos_choice"
    private const val KEY_MOBILE = "mobile_data"
    private const val KEY_PIXELS = "preview_pixels"
    private const val KEY_FORMAT = "preview_format"
    private const val KEY_PASSKEY = "passkey_added"
    private const val KEY_GUIDE = "guide_pending"

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun stage(context: Context): SetupStage? =
        prefs(context).getString(KEY_STAGE, null)?.let { name -> SetupStage.entries.find { it.name == name } }

    fun saveStage(context: Context, stage: SetupStage) {
        prefs(context).edit().putString(KEY_STAGE, stage.name).apply()
    }

    fun photosChoice(context: Context): Int = prefs(context).getInt(KEY_PHOTOS, 0).coerceIn(0, 1)

    fun mobileData(context: Context): Boolean = prefs(context).getBoolean(KEY_MOBILE, false)

    fun saveDraft(context: Context, choice: Int, mobileData: Boolean) {
        prefs(context).edit().putInt(KEY_PHOTOS, choice).putBoolean(KEY_MOBILE, mobileData).apply()
    }

    fun passkeyAdded(context: Context): Boolean = prefs(context).getBoolean(KEY_PASSKEY, false)

    fun savePasskeyAdded(context: Context) {
        prefs(context).edit().putBoolean(KEY_PASSKEY, true).apply()
    }

    fun previews(context: Context, canHeic: Boolean): PreviewSettings {
        val p = prefs(context)
        val fallback = defaultPreviews(canHeic)
        val pixels = p.getInt(KEY_PIXELS, fallback.pixels).takeIf { it in PreviewSettings.sizes } ?: fallback.pixels
        val format = p.getString(KEY_FORMAT, null)
            ?.let { name -> PreviewSettings.Format.entries.find { it.name == name } }
            ?.takeUnless { it == PreviewSettings.Format.Heic && !canHeic }
            ?: fallback.format
        return PreviewSettings(enabled = true, format = format, pixels = pixels)
    }

    fun savePreviews(context: Context, settings: PreviewSettings) {
        prefs(context).edit().putInt(KEY_PIXELS, settings.pixels).putString(KEY_FORMAT, settings.format.name).apply()
    }

    /** Setup ended with Back: the next start opens the Files tab with the guide. */
    fun saveGuidePending(context: Context) {
        prefs(context).edit().putBoolean(KEY_GUIDE, true).apply()
    }

    /** True once after setup ended that way. */
    fun takeGuidePending(context: Context): Boolean {
        val p = prefs(context)
        if (!p.getBoolean(KEY_GUIDE, false)) return false
        p.edit().putBoolean(KEY_GUIDE, false).apply()
        return true
    }

    fun clear(context: Context) {
        prefs(context).edit().clear().apply()
    }
}

/** The default when previews are not set up: 4K HEIC, or 4K JPEG on a phone that can't make HEIC. */
internal fun defaultPreviews(canHeic: Boolean): PreviewSettings = PreviewSettings(
    enabled = true,
    format = if (canHeic) PreviewSettings.Format.Heic else PreviewSettings.Format.Jpeg,
    pixels = 3840,
)

/** True when this phone has an HEVC encoder, which is what makes HEIC previews. */
internal fun canMakeHeic(): Boolean = try {
    MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { info ->
        info.isEncoder && info.supportedTypes.any { it.equals("video/hevc", ignoreCase = true) }
    }
} catch (_: Exception) {
    // A phone that cannot tell about its codecs cannot make HEIC previews either.
    false
}

/** A size in words, as the drawing writes it: "213 KB", "1.0 MB", "20 GB". */
internal fun formatBytes(bytes: Long, decimals: Boolean = true): String {
    val units = listOf("B", "KB", "MB", "GB", "TB")
    var value = bytes.toDouble()
    var unit = 0
    while (value >= 1024.0 && unit < units.lastIndex) {
        value /= 1024.0
        unit++
    }
    if (unit == 0) return "$bytes B"
    val whole = value == value.toLong().toDouble()
    val places = when {
        !decimals -> 0
        units[unit] == "KB" -> 0
        units[unit] == "MB" -> 1
        else -> if (whole) 0 else 1
    }
    val rounded = BigDecimal(value).setScale(places, RoundingMode.HALF_UP).toPlainString()
    return "$rounded ${units[unit]}"
}

internal const val GIGABYTE = 1_073_741_824L

/** The preview pair of one photo: [preview] is the rendered preview and [original] the full file. */
internal data class PreviewPair(val preview: ByteArray, val original: ByteArray)

/** What `PhotosService.compare` returned, with the smaller of the two as the preview. */
internal suspend fun comparePair(services: Services, id: String, settings: PreviewSettings): PreviewPair {
    val (first, second) = services.photos.compare(id, settings)
    return if (first.size <= second.size) PreviewPair(first, second) else PreviewPair(second, first)
}

/** The newest photo in the photo list, for the sample pictures of DA-0204 and DA-0209. */
internal suspend fun newestPhoto(services: Services): FileItem? {
    val sections = services.photos.sections(PhotoSource.All)
    for (section in sections) {
        val page = services.photos.photos(section, PhotoSource.All, null)
        val found = page.items.firstOrNull { !it.isFolder && (it.kind == FileKind.Image || it.kind == FileKind.Raw) }
        if (found != null) return found
    }
    return null
}

/** Reads a local picture picked in Android's photo picker. */
internal fun readUri(context: Context, uri: Uri): ByteArray =
    context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
        ?: throw IllegalStateException("empty")

/** Keeps read access to a picked picture when Android's picker offers it. */
internal fun keepUriAccess(context: Context, uris: List<Uri>) {
    for (uri in uris) {
        try {
            context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (_: SecurityException) {
            // The picker did not offer lasting access for this picture; the grant still lasts for this run.
        }
    }
}

@Composable
internal fun previewSizeName(pixels: Int): String = stringResource(
    when (pixels) {
        1280 -> R.string.setup_previews_size_720
        1920 -> R.string.setup_previews_size_1080
        2560 -> R.string.setup_previews_size_2k
        else -> R.string.setup_previews_size_4k
    },
)

@Composable
internal fun previewFormatName(format: PreviewSettings.Format): String = stringResource(
    when (format) {
        PreviewSettings.Format.Heic -> R.string.setup_previews_heic
        PreviewSettings.Format.Jpeg -> R.string.setup_previews_jpeg
    },
)
