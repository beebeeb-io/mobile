package io.beebeeb.drive.areas.audio

import android.app.PendingIntent
import android.content.Intent
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import io.beebeeb.drive.MainActivity

/**
 * The player as the media session sees it: it adds what only our queue knows (title,
 * artist, cover), and passes previous and next to the queue instead of the one item.
 */
@OptIn(UnstableApi::class)
private class AudioSessionPlayer(player: Player) : ForwardingPlayer(player) {
    override fun getAvailableCommands(): Player.Commands = super.getAvailableCommands().buildUpon()
        .add(Player.COMMAND_SEEK_TO_PREVIOUS)
        .add(Player.COMMAND_SEEK_TO_NEXT)
        .add(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
        .add(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
        .build()

    override fun seekToPrevious() {
        AudioPlayer.previous()
    }

    override fun seekToNext() {
        AudioPlayer.next()
    }

    override fun seekToPreviousMediaItem() {
        AudioPlayer.previous()
    }

    override fun seekToNextMediaItem() {
        AudioPlayer.next()
    }

    override fun getCurrentMediaItem(): MediaItem? {
        val base = super.getCurrentMediaItem() ?: return null
        return base.buildUpon().setMediaMetadata(AudioPlayer.metadata()).build()
    }

    override fun getMediaMetadata(): MediaMetadata =
        if (AudioPlayer.state.track != null) AudioPlayer.metadata() else super.getMediaMetadata()
}

/**
 * Keeps audio playing in a media session when the app is not in front: audio focus
 * and unplugged headphones (in [AudioPlayer]), and what Android draws on the lock screen.
 */
@OptIn(UnstableApi::class)
class AudioService : MediaSessionService() {
    private var session: MediaSession? = null

    override fun onCreate() {
        super.onCreate()
        val player = AudioPlayer.playerFor(this)
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val made = MediaSession.Builder(this, AudioSessionPlayer(player))
            .setSessionActivity(open)
            .build()
        session = made
        addSession(made)
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = session

    override fun onTaskRemoved(rootIntent: Intent?) {
        if (AudioPlayer.state.playing) return
        stopSelf()
    }

    override fun onDestroy() {
        session?.release()
        session = null
        AudioPlayer.onServiceDestroyed()
        super.onDestroy()
    }
}
