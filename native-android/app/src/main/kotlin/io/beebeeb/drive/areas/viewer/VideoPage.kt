package io.beebeeb.drive.areas.viewer

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.net.Uri
import android.view.SurfaceView
import android.view.WindowManager
import android.view.accessibility.AccessibilityManager
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import io.beebeeb.drive.R
import io.beebeeb.drive.core.PreviewContent
import io.beebeeb.kit.APlayer
import io.beebeeb.kit.APlayerKind
import io.beebeeb.kit.AProgress
import io.beebeeb.kit.AkTone
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

@Composable
fun VideoPage(
    content: PreviewContent,
    modifier: Modifier = Modifier,
    barsVisible: Boolean? = null,
    onBarsVisible: ((Boolean) -> Unit)? = null,
) {
    val context = LocalContext.current
    var retry by remember { mutableIntStateOf(0) }
    val player = remember(retry) { ExoPlayer.Builder(context).build() }
    var playing by remember { mutableStateOf(false) }
    var buffering by remember { mutableStateOf(true) }
    var failed by remember { mutableStateOf<String?>(null) }
    var position by remember { mutableIntStateOf(0) }
    var length by remember { mutableIntStateOf(0) }
    var ownControls by remember { mutableStateOf(true) }
    val controls = barsVisible ?: ownControls
    val reportBars by rememberUpdatedState(onBarsVisible)
    val talkBack = remember(context) {
        val manager = context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
        manager?.isEnabled == true && manager.isTouchExplorationEnabled
    }
    val view = LocalView.current
    val lifecycleOwner = LocalLifecycleOwner.current

    LaunchedEffect(player, content) {
        failed = null
        buffering = true
        playing = false
        position = 0
        length = 0
        ownControls = true
        reportBars?.invoke(true)
        try {
            when (content) {
                is PreviewContent.Stream -> player.setMediaSource(content.source)
                is PreviewContent.File -> player.setMediaItem(MediaItem.fromUri(Uri.fromFile(content.file)))
                else -> throw IllegalStateException("Unsupported video")
            }
            player.prepare()
            player.playWhenReady = true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            failed = e.message ?: ""
        }
    }

    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                playing = isPlaying
            }

            override fun onPlaybackStateChanged(state: Int) {
                buffering = state == Player.STATE_BUFFERING
                if (state == Player.STATE_READY) {
                    failed = null
                    val d = player.duration
                    if (d > 0) length = (d / 1000L).toInt()
                }
                if (state == Player.STATE_ENDED) {
                    ownControls = true
                    reportBars?.invoke(true)
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                failed = error.message ?: ""
                playing = false
                buffering = false
            }
        }
        player.addListener(listener)
        onDispose {
            player.removeListener(listener)
            player.release()
        }
    }

    LaunchedEffect(playing) {
        while (playing) {
            position = (player.currentPosition.coerceAtLeast(0L) / 1000L).toInt()
            val d = player.duration
            if (d > 0) length = (d / 1000L).toInt()
            delay(250)
        }
    }

    DisposableEffect(playing) {
        val window = view.context.findActivity()?.window
        if (playing) window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose { if (playing) window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
    }

    DisposableEffect(lifecycleOwner, player) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) player.pause()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(playing, controls, talkBack) {
        if (playing && controls && !talkBack) {
            delay(3000)
            ownControls = false
            reportBars?.invoke(false)
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(Color.Black)
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    var moved = false
                    while (true) {
                        val event = awaitPointerEvent()
                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                        if (!change.pressed) {
                            if (!moved && !change.isConsumed) {
                                val next = !controls
                                ownControls = next
                                reportBars?.invoke(next)
                            }
                            break
                        }
                        if ((change.position - down.position).getDistance() > viewConfiguration.touchSlop) moved = true
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        key(player) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { ctx -> SurfaceView(ctx).also { player.setVideoSurfaceView(it) } },
            )
        }
        if (failed == null && buffering) {
            AProgress(tone = AkTone.Neutral)
        }
        val errorText = failed
        if (errorText != null) {
            ViewerState(
                text = stringResource(R.string.viewer_video_failed),
                detail = errorText.takeIf { it.isNotBlank() },
                retryLabel = stringResource(R.string.viewer_try_again),
                onRetry = { retry += 1 },
            )
        }
        if (errorText == null && controls) {
            APlayer(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .padding(start = 12.dp, end = 12.dp, bottom = 92.dp),
                kind = APlayerKind.Video,
                position = position,
                length = length,
                playing = playing,
                onSeek = { seconds -> player.seekTo(seconds * 1000L) },
                onBack = { player.seekTo((player.currentPosition - 10_000L).coerceAtLeast(0L)) },
                onForward = {
                    val target = player.currentPosition + 10_000L
                    val d = player.duration
                    if (d > 0) player.seekTo(target.coerceAtMost(d)) else player.seekTo(target)
                },
                onPlay = {
                    if (player.isPlaying) {
                        player.pause()
                    } else {
                        if (player.playbackState == Player.STATE_ENDED) player.seekTo(0L)
                        player.play()
                    }
                },
            )
        }
    }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
