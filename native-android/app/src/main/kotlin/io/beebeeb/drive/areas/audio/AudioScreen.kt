package io.beebeeb.drive.areas.audio

import android.content.Context
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import io.beebeeb.drive.R
import io.beebeeb.drive.areas.text.OpenElsewhereDialog
import io.beebeeb.drive.areas.viewer.mimeOf
import io.beebeeb.drive.areas.viewer.openWith
import io.beebeeb.drive.core.FileID
import io.beebeeb.drive.core.FileItem
import io.beebeeb.drive.core.Route
import io.beebeeb.drive.core.Router
import io.beebeeb.drive.core.Services
import io.beebeeb.kit.ABar
import io.beebeeb.kit.ABarAction
import io.beebeeb.kit.AProgress
import io.beebeeb.drive.kit.FileActionsSheet
import io.beebeeb.drive.kit.StateButton
import io.beebeeb.drive.kit.StateButtonStyle
import io.beebeeb.drive.kit.StatePage
import io.beebeeb.drive.kit.words
import io.beebeeb.kit.AIcon
import io.beebeeb.kit.AScreen
import io.beebeeb.kit.ASlider
import io.beebeeb.kit.Ak
import io.beebeeb.kit.AkIcon
import io.beebeeb.kit.AkSize
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** DA-1503: the audio player screen. It controls [AudioPlayer]; leaving it keeps the music playing. */
@Composable
fun AudioScreen(files: List<FileItem>, start: FileID, services: Services, router: Router) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    LaunchedEffect(files.map { it.id }, start) {
        AudioPlayer.start(files, start, services, context)
    }
    val state = AudioPlayer.state
    val track = state.track
    var actionsOpen by remember { mutableStateOf(false) }
    var ask by remember { mutableStateOf<(() -> Unit)?>(null) }

    LaunchedEffect(state.gone) {
        if (state.gone) router.dismiss()
    }

    val folder = state.folder.ifBlank { context.getString(R.string.audio_files) }
    val shareEnabled = track != null && !track.waitingUpload && !state.locked

    AScreen(
        bar = {
            ABar(
                title = folder,
                onBack = { router.dismiss() },
                actions = listOf(
                    ABarAction(
                        icon = AkIcon.Share,
                        label = context.getString(R.string.audio_share),
                        enabled = shareEnabled,
                        onClick = { track?.let { router.present(Route.Share(it.id)) } },
                    ),
                    ABarAction(
                        icon = AkIcon.MoreH,
                        label = context.getString(R.string.audio_more),
                        enabled = track != null,
                        onClick = { actionsOpen = true },
                    ),
                ),
            )
        },
    ) {
        when {
            track == null -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                AProgress(Modifier.padding(horizontal = 48.dp))
            }
            state.failure != null -> StatePage(
                icon = AkIcon.FileAudio,
                title = track.name,
                text = state.failure.text,
                actions = {
                    StateButton(
                        title = context.getString(R.string.audio_open_other),
                        style = StateButtonStyle.Glass,
                        onClick = { ask = { scope.launch { openOther(context, track, services, router) } } },
                    )
                    StateButton(
                        title = context.getString(R.string.audio_try_again),
                        style = StateButtonStyle.Plain,
                        onClick = { AudioPlayer.retry() },
                    )
                },
            )
            state.locked -> StatePage(
                icon = AkIcon.Lock,
                title = context.getString(R.string.audio_locked_title),
                text = context.getString(R.string.audio_locked_text),
                actions = {
                    StateButton(
                        title = context.getString(R.string.audio_unlock),
                        style = StateButtonStyle.Amber,
                        onClick = {
                            scope.launch {
                                try {
                                    AudioPlayer.unlock()
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Throwable) {
                                    router.toast(e.words ?: context.getString(R.string.audio_failed))
                                }
                            }
                        },
                    )
                },
            )
            state.loading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                AProgress(Modifier.padding(horizontal = 48.dp))
            }
            else -> PlayerBody(state, context)
        }
    }

    if (actionsOpen && track != null) {
        FileActionsSheet(
            item = track,
            services = services,
            router = router,
            onDismiss = {
                actionsOpen = false
                AudioPlayer.refresh()
            },
            scope = scope,
        )
    }
    ask?.let { go -> OpenElsewhereDialog(onDismiss = { ask = null }, onOpen = { ask = null; go() }) }
}

@Composable
private fun PlayerBody(state: AudioState, context: Context) {
    val scope = rememberCoroutineScope()
    var scrubbing by remember { mutableStateOf<Double?>(null) }
    var scrubJob by remember { mutableStateOf<Job?>(null) }
    val length = if (state.duration > 0) state.duration else 0.0
    val at = (scrubbing ?: state.time).let { value ->
        if (length > 0) value.coerceIn(0.0, length) else value.coerceAtLeast(0.0)
    }
    val upNext = state.upNext.take(3)
    val folder = state.folder.ifBlank { context.getString(R.string.audio_files) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 24.dp)
            .padding(top = 8.dp, bottom = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Artwork(state)

        Spacer(Modifier.height(24.dp))

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .semantics(mergeDescendants = true) {},
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = state.title,
                style = Ak.type.title.copy(fontWeight = FontWeight.Bold, textAlign = TextAlign.Center),
                color = Ak.colors.ink,
            )
            val sub = listOfNotNull(state.artist, folder.takeIf { it.isNotBlank() }).joinToString(" · ")
            if (sub.isNotEmpty()) {
                Text(
                    text = sub,
                    style = Ak.type.sub,
                    color = Ak.colors.sub,
                    textAlign = TextAlign.Center,
                )
            }
        }

        Spacer(Modifier.height(24.dp))

        Column(Modifier.fillMaxWidth()) {
            ASlider(
                value = if (length > 0) (at / length).toFloat() else 0f,
                onValueChange = { fraction ->
                    if (length > 0) {
                        val seconds = fraction.toDouble() * length
                        scrubbing = seconds
                        AudioPlayer.seek(seconds)
                        scrubJob?.cancel()
                        scrubJob = scope.launch {
                            delay(600)
                            scrubbing = null
                        }
                    }
                },
                enabled = length > 0,
                label = context.getString(R.string.audio_position),
                valueText = { fraction ->
                    context.getString(
                        R.string.audio_position_value,
                        clock(fraction.toDouble() * length),
                        clock(length),
                    )
                },
            )
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(clock(at), style = Ak.type.cap, color = Ak.colors.sub)
                Text(clock(length), style = Ak.type.cap, color = Ak.colors.sub)
            }
        }

        Spacer(Modifier.height(24.dp))

        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(52.dp),
        ) {
            SkipButton(
                vector = previousVector,
                label = context.getString(R.string.audio_previous),
                enabled = true,
                onClick = { AudioPlayer.previous() },
            )
            val playLabel = context.getString(if (state.playing) R.string.audio_pause else R.string.audio_play)
            Box(
                modifier = Modifier
                    .size(64.dp)
                    .clip(CircleShape)
                    .background(Ak.colors.ink)
                    .clickable(role = Role.Button) { AudioPlayer.toggle() },
                contentAlignment = Alignment.Center,
            ) {
                AIcon(
                    icon = if (state.playing) AkIcon.Pause else AkIcon.Play,
                    size = 32.dp,
                    tint = Ak.colors.onInk,
                    label = playLabel,
                )
            }
            SkipButton(
                vector = nextVector,
                label = context.getString(R.string.audio_next),
                enabled = state.index + 1 < state.queue.size,
                onClick = { AudioPlayer.next() },
            )
        }

        if (upNext.isNotEmpty()) {
            Spacer(Modifier.height(24.dp))
            val names = upNext.joinToString(", ") { it.name.substringBeforeLast('.', it.name) }
            Text(
                text = buildAnnotatedString {
                    withStyle(SpanStyle(color = Ak.colors.sub, fontWeight = FontWeight.SemiBold)) {
                        append(context.getString(R.string.audio_up_next_label, folder))
                    }
                    append(" ")
                    append(names)
                },
                style = Ak.type.cap,
                color = Ak.colors.sub,
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(AkSize.cornerBlock))
                    .background(Ak.colors.container)
                    .padding(12.dp),
            )
        }

        Spacer(Modifier.height(24.dp))

        Text(
            text = context.getString(R.string.audio_footer),
            style = Ak.type.cap,
            color = Ak.colors.sub,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun Artwork(state: AudioState) {
    Box(
        modifier = Modifier
            .widthIn(max = 280.dp)
            .fillMaxWidth()
            .aspectRatio(1f)
            .clip(RoundedCornerShape(AkSize.cornerBlock))
            .background(Ak.colors.tile)
            .clearAndSetSemantics {},
        contentAlignment = Alignment.Center,
    ) {
        val image = state.image
        if (image != null) {
            Image(
                bitmap = image,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            AIcon(AkIcon.FileAudio, size = 72.dp, tint = Ak.colors.glyph)
        }
    }
}

@Composable
private fun SkipButton(vector: ImageVector, label: String, enabled: Boolean, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .size(AkSize.touch)
            .clip(CircleShape)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = vector,
            contentDescription = label,
            modifier = Modifier.size(28.dp),
            tint = if (enabled) Ak.colors.ink else Ak.colors.ink4,
        )
    }
}

private suspend fun openOther(context: Context, track: FileItem, services: Services, router: Router) {
    try {
        val copy = services.files.exportCopy(listOf(track.id), false).firstOrNull()
        if (copy == null || !openWith(context, copy, mimeOf(copy.name))) {
            router.toast(context.getString(R.string.audio_could_not_open_other))
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        router.toast(e.words ?: context.getString(R.string.audio_could_not_open_other))
    }
}

private fun clock(seconds: Double): String {
    val total = if (seconds.isFinite() && seconds > 0) seconds.toLong() else 0L
    return "%d:%02d".format(total / 60, total % 60)
}

private val previousVector: ImageVector by lazy {
    ImageVector.Builder(
        name = "SkipPrevious",
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
    ).addPath(
        pathData = addPathNodes("M6 5.5h2.5v13H6zM19.5 5.5v13L9.5 12z"),
        fill = SolidColor(Color.Black),
    ).build()
}

private val nextVector: ImageVector by lazy {
    ImageVector.Builder(
        name = "SkipNext",
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
    ).addPath(
        pathData = addPathNodes("M18 5.5h-2.5v13H18zM4.5 5.5v13L14.5 12z"),
        fill = SolidColor(Color.Black),
    ).build()
}
