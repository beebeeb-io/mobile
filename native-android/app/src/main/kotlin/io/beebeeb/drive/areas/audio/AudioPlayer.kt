package io.beebeeb.drive.areas.audio

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.core.content.ContextCompat
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import io.beebeeb.drive.R
import io.beebeeb.drive.core.DriveError
import io.beebeeb.drive.core.FileID
import io.beebeeb.drive.core.FileItem
import io.beebeeb.drive.core.PreviewContent
import io.beebeeb.drive.core.Services
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import io.beebeeb.drive.kit.unlocking

/** What the audio player and its screen show; [queue] is the audio files of the folder that was opened. */
data class AudioState(
    val queue: List<FileItem> = emptyList(),
    val index: Int = 0,
    val title: String = "",
    val artist: String? = null,
    val artwork: ByteArray? = null,
    val image: ImageBitmap? = null,
    val playing: Boolean = false,
    val time: Double = 0.0,
    val duration: Double = 0.0,
    val failure: DriveError? = null,
    val loading: Boolean = false,
    val gone: Boolean = false,
    val folder: String = "",
    val unlocked: Set<FileID> = emptySet(),
    val tagged: Boolean = false,
) {
    val track: FileItem? get() = queue.getOrNull(index)

    /** Up next in the folder: the audio files after the one that plays, in folder order. */
    val upNext: List<FileItem> get() = if (index + 1 < queue.size) queue.drop(index + 1) else emptyList()

    val locked: Boolean get() = track?.let { it.locked && it.id !in unlocked } ?: false
}

/**
 * One audio player for the whole app, shared by the screen and the media session.
 * The screen is only a controller of it; leaving the screen, locking the app or
 * showing another app leaves the music playing.
 */
@OptIn(UnstableApi::class)
object AudioPlayer {
    var state by mutableStateOf(AudioState())
        private set

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var services: Services? = null
    private var appContext: Context? = null
    private var player: ExoPlayer? = null
    private var serviceStarted = false
    private var held: FileID? = null
    private var loadJob: Job? = null
    private var tagJob: Job? = null
    private var watchJob: Job? = null
    private var ticker: Job? = null
    private var folderJob: Job? = null
    private var folderFor: FileID? = null

    /** The ExoPlayer the session plays through; made once on the main thread. */
    internal fun playerFor(context: Context): ExoPlayer = ensurePlayer(context)

    private fun ensurePlayer(context: Context): ExoPlayer {
        player?.let { return it }
        val attributes = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .build()
        val created = ExoPlayer.Builder(context)
            // Pauses for a call and resumes after it.
            .setAudioAttributes(attributes, true)
            // Pauses when the headphones are pulled out.
            .setHandleAudioBecomingNoisy(true)
            .build()
        created.addListener(listener)
        player = created
        return created
    }

    private val listener = object : Player.Listener {
        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            state = state.copy(playing = playWhenReady)
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            when (playbackState) {
                Player.STATE_READY -> {
                    val total = player?.duration ?: C.TIME_UNSET
                    state = state.copy(
                        loading = false,
                        duration = if (total != C.TIME_UNSET && total > 0) total / 1000.0 else state.duration,
                    )
                }
                Player.STATE_ENDED -> ended()
                else -> Unit
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            val track = state.track ?: return
            val context = appContext ?: return
            if (state.loading) return
            fail(track, error, context)
        }
    }

    /** Opens [files] in the queue at [at] and plays; the same track that is already loaded keeps its place. */
    fun start(files: List<FileItem>, at: FileID, services: Services, context: Context) {
        this.services = services
        appContext = context.applicationContext
        if (files.isEmpty()) return
        val index = files.indexOfFirst { it.id == at }.let { if (it < 0) 0 else it }
        val current = state.track
        val sameQueue = state.queue.map { it.id } == files.map { it.id }
        val same = !state.gone && current?.id == files[index].id && sameQueue &&
            state.failure == null && (player != null || state.loading)
        if (same) return
        loadJob?.cancel()
        tagJob?.cancel()
        val keep = state.unlocked.filter { id -> files.any { it.id == id } }.toSet()
        state = state.copy(queue = files, index = index, unlocked = keep, gone = false, failure = null)
        loadFolder(files.firstOrNull()?.parent, context, services)
        load()
    }

    private fun loadFolder(parent: FileID?, context: Context, services: Services) {
        if (folderFor == parent) return
        folderFor = parent
        folderJob?.cancel()
        val fallback = context.getString(R.string.audio_files)
        state = state.copy(folder = fallback)
        if (parent == null) return
        folderJob = scope.launch {
            val name = try {
                services.files.item(parent).name
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                fallback
            }
            if (folderFor == parent) state = state.copy(folder = name.ifBlank { fallback })
        }
    }

    /** Reads the current track from the start again, after a failure or when Play is pressed at the end. */
    fun retry() {
        if (state.track == null || state.locked) return
        load()
    }

    private fun load() {
        val services = services ?: return
        val context = appContext ?: return
        val track = state.track ?: return
        loadJob?.cancel()
        tagJob?.cancel()
        releaseTrack(stopService = false)
        val base = track.name.substringBeforeLast('.', track.name)
        val locked = track.locked && track.id !in state.unlocked
        state = state.copy(
            title = base,
            artist = null,
            artwork = null,
            image = null,
            tagged = false,
            time = 0.0,
            duration = track.duration ?: 0.0,
            playing = false,
            failure = null,
            gone = false,
            loading = !locked,
        )
        watchFile(track, services)
        if (locked) return
        loadJob = scope.launch {
            val content = try {
                services.files.unlocking(track.id) { services.preview.open(track.id) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                if (state.track?.id == track.id) fail(track, e, context)
                return@launch
            }
            if (state.track?.id != track.id || state.gone) {
                runCatching { services.preview.close(track.id) }
                return@launch
            }
            held = track.id
            begin(content, track, services, context)
        }
    }

    private fun begin(content: PreviewContent, track: FileItem, services: Services, context: Context) {
        try {
            val exo = ensurePlayer(context)
            when (content) {
                is PreviewContent.Stream -> exo.setMediaSource(content.source)
                is PreviewContent.File -> exo.setMediaItem(MediaItem.fromUri(Uri.fromFile(content.file)))
                else -> throw DriveError(DriveError.Kind.Unreadable, context.getString(R.string.audio_failed))
            }
            exo.prepare()
            startService(context)
            exo.play()
            state = state.copy(loading = false, failure = null)
            ticker?.cancel()
            ticker = scope.launch {
                while (isActive) {
                    val playing = player ?: break
                    val total = playing.duration
                    state = state.copy(
                        time = playing.currentPosition.coerceAtLeast(0) / 1000.0,
                        duration = if (total != C.TIME_UNSET && total > 0) total / 1000.0 else state.duration,
                        playing = playing.playWhenReady,
                    )
                    delay(250)
                }
            }
            tagJob = scope.launch {
                val tags = tagsOf(content, track, services.files)
                if (state.track?.id != track.id || state.gone) return@launch
                state = state.copy(
                    title = tags.title ?: track.name.substringBeforeLast('.', track.name),
                    artist = tags.artist,
                    artwork = tags.artwork,
                    image = decodeArtwork(tags.artwork),
                    tagged = tags.title != null,
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            if (state.track?.id == track.id) fail(track, e, context)
        }
    }

    private fun fail(track: FileItem, error: Throwable, context: Context) {
        val kind = (error as? DriveError)?.kind
        if (kind == DriveError.Kind.NotFound) {
            endGone()
            return
        }
        releaseTrack(stopService = true)
        if (kind == DriveError.Kind.Locked) {
            state = state.copy(loading = false, failure = null, playing = false)
            return
        }
        val shown = (error as? DriveError)?.takeIf { it.kind != DriveError.Kind.Other }
            ?: DriveError(DriveError.Kind.Other, context.getString(R.string.audio_failed))
        state = state.copy(
            loading = false,
            failure = shown,
            playing = false,
            time = 0.0,
            duration = 0.0,
        )
    }

    /** Pause and play; after the end of the last track, or a failure tried again, opens the file again. */
    fun toggle() {
        if (state.locked || state.failure != null || state.loading) return
        val exo = player
        if (exo == null || exo.mediaItemCount == 0) {
            load()
            return
        }
        if (exo.playWhenReady) exo.pause() else exo.play()
    }

    fun seek(seconds: Double) {
        val exo = player ?: return
        val total = if (exo.duration != C.TIME_UNSET && exo.duration > 0) exo.duration / 1000.0 else state.duration
        val at = seconds.coerceAtLeast(0.0).let { if (total > 0) it.coerceAtMost(total) else it }
        exo.seekTo((at * 1000).toLong())
        state = state.copy(time = at)
    }

    fun next() {
        if (state.index + 1 < state.queue.size) moveTo(state.index + 1)
    }

    /** Back to the start of this track when it has played a while, else to the track before it. */
    fun previous() {
        if (state.time > 3.0 || state.index == 0) {
            seek(0.0)
            return
        }
        moveTo(state.index - 1)
    }

    private fun ended() {
        if (state.index + 1 < state.queue.size) {
            moveTo(state.index + 1)
            return
        }
        releaseTrack(stopService = true)
        state = state.copy(playing = false, time = 0.0, duration = 0.0)
    }

    private fun moveTo(index: Int) {
        if (index !in state.queue.indices) return
        loadJob?.cancel()
        releaseTrack(stopService = false)
        state = state.copy(index = index)
        load()
    }

    /** Asks the phone's lock (or the password) for the locked track, then plays it. */
    suspend fun unlock(): Boolean {
        val services = services ?: return false
        val track = state.track ?: return false
        val ok = services.files.unlock(track.id)
        if (ok && state.track?.id == track.id) {
            state = state.copy(unlocked = state.unlocked + track.id)
            load()
        }
        return ok
    }

    /** Takes the current file again after its sheet was used; a trashed or removed one ends the playback. */
    fun refresh() {
        val services = services ?: return
        val track = state.track ?: return
        scope.launch {
            try {
                update(services.files.item(track.id))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                when ((e as? DriveError)?.kind) {
                    DriveError.Kind.NotFound -> if (state.track?.id == track.id) endGone()
                    DriveError.Kind.Locked -> update(track.copy(locked = true))
                    else -> Unit
                }
            }
        }
    }

    /** Stops the player and forgets the queue. */
    fun stop() {
        loadJob?.cancel()
        tagJob?.cancel()
        watchJob?.cancel()
        watchJob = null
        folderJob?.cancel()
        folderJob = null
        folderFor = null
        releaseTrack(stopService = true)
        state = AudioState()
    }

    private fun watchFile(track: FileItem, services: Services) {
        watchJob?.cancel()
        val parent = track.parent
        watchJob = scope.launch {
            services.files.changes.collect { folder ->
                if (folder != null && folder != parent) return@collect
                try {
                    update(services.files.item(track.id))
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    when ((e as? DriveError)?.kind) {
                        DriveError.Kind.NotFound -> if (state.track?.id == track.id) endGone()
                        DriveError.Kind.Locked -> if (state.track?.id == track.id) update(track.copy(locked = true))
                        else -> Unit
                    }
                }
            }
        }
    }

    private fun update(fresh: FileItem) {
        val i = state.queue.indexOfFirst { it.id == fresh.id }
        if (i < 0) return
        if (fresh.trashed != null) {
            if (state.track?.id == fresh.id) endGone()
            return
        }
        val old = state.queue[i]
        val queue = state.queue.toMutableList().also { it[i] = fresh }
        var next = state.copy(queue = queue)
        if (fresh.locked && !old.locked) next = next.copy(unlocked = next.unlocked - fresh.id)
        if (i == state.index && !state.tagged) {
            next = next.copy(title = fresh.name.substringBeforeLast('.', fresh.name))
        }
        state = next
    }

    /** The file was trashed, locked away or removed: nothing of it may play on. */
    private fun endGone() {
        loadJob?.cancel()
        tagJob?.cancel()
        watchJob?.cancel()
        watchJob = null
        releaseTrack(stopService = true)
        state = state.copy(
            queue = emptyList(),
            index = 0,
            title = "",
            artist = null,
            artwork = null,
            image = null,
            tagged = false,
            playing = false,
            time = 0.0,
            duration = 0.0,
            failure = null,
            loading = false,
            gone = true,
        )
    }

    private fun releaseTrack(stopService: Boolean) {
        loadJob?.cancel()
        loadJob = null
        tagJob?.cancel()
        tagJob = null
        ticker?.cancel()
        ticker = null
        player?.let { exo ->
            runCatching { exo.stop() }
            runCatching { exo.clearMediaItems() }
        }
        held?.let { id -> services?.let { runCatching { it.preview.close(id) } } }
        held = null
        if (stopService) stopService()
    }

    private fun startService(context: Context) {
        if (serviceStarted) return
        serviceStarted = true
        runCatching {
            ContextCompat.startForegroundService(context, Intent(context, AudioService::class.java))
        }
    }

    private fun stopService() {
        val context = appContext ?: return
        if (serviceStarted) {
            serviceStarted = false
            runCatching { context.stopService(Intent(context, AudioService::class.java)) }
        } else {
            releasePlayer()
        }
    }

    /** Called by the service once its session and player are gone. */
    internal fun onServiceDestroyed() {
        if (serviceStarted) return
        releasePlayer()
    }

    private fun releasePlayer() {
        ticker?.cancel()
        ticker = null
        player?.let { exo -> runCatching { exo.release() } }
        player = null
    }

    /** Title, artist and cover as the media session and its card show them. */
    internal fun metadata(): MediaMetadata {
        val current = state
        val trackName = current.track?.name
        val name = trackName?.substringBeforeLast('.', trackName) ?: ""
        val builder = MediaMetadata.Builder().setTitle(current.title.ifBlank { name })
        current.artist?.let { builder.setArtist(it) }
        current.artwork?.let { bytes ->
            if (bytes.isNotEmpty()) runCatching { builder.setArtworkData(bytes, MediaMetadata.PICTURE_TYPE_FRONT_COVER) }
        }
        return builder.build()
    }
}
