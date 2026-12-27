package com.yinyue.player.player

import android.content.Intent
import android.view.KeyEvent
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.MoreExecutors
import com.yinyue.player.player.cache.MusicCache
import java.util.concurrent.Executor
import java.util.concurrent.Executors

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class PlaybackService : MediaSessionService() {

    private var mediaSession: MediaSession? = null

    private val resumptionExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "yinyue-playback-resumption").apply { isDaemon = true }
    }

    override fun onCreate() {
        super.onCreate()
        val cacheFactory = MusicCache.cacheDataSourceFactory(this)
        val player = ExoPlayer.Builder(this)
            .setMediaSourceFactory(MvAwareSourceFactory(DefaultMediaSourceFactory(cacheFactory), cacheFactory))
            .setLoadControl(
                DefaultLoadControl.Builder()
                    .setBufferDurationsMs(5_000, 30_000, 1_500, 3_000)
                    .build(),
            )
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                    .build(),
                true,
            )
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()
        player.repeatMode = Player.REPEAT_MODE_OFF
        mediaSession = MediaSession.Builder(this, QueueAwarePlayer(player, applicationContext))
            .setCallback(mediaKeyCallback)
            .build()
    }

    private val mediaKeyCallback = object : MediaSession.Callback {
        override fun onMediaButtonEvent(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            intent: Intent,
        ): Boolean {
            val event = intent.getParcelableExtra<KeyEvent>(Intent.EXTRA_KEY_EVENT)
            if (event != null && handleMediaKey(mediaSession, event)) return true
            return super.onMediaButtonEvent(mediaSession, controller, intent)
        }

        override fun onPlaybackResumption(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
            (mediaSession.player as? QueueAwarePlayer)?.resetPendingLiveUri()
            return playbackResumptionFuture(applicationContext, resumptionExecutor)
        }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = mediaSession

    private var lastMediaKeyAtMs = 0L
    private var lastMediaKeyCode = 0
    private var lastMediaKeyDownTime = -1L

    private fun handleMediaKey(mediaSession: MediaSession, event: KeyEvent): Boolean {
        val code = event.keyCode
        val now = System.currentTimeMillis()
        if (isDuplicateMediaKey(
                action = event.action,
                keyCode = code,
                downTime = event.downTime,
                nowMs = now,
                lastCode = lastMediaKeyCode,
                lastDownTime = lastMediaKeyDownTime,
                lastAtMs = lastMediaKeyAtMs,
            )
        ) {
            return true
        }
        if (event.action == KeyEvent.ACTION_DOWN) {
            lastMediaKeyCode = code
            lastMediaKeyDownTime = event.downTime
            lastMediaKeyAtMs = now
        }
        val isResumeKey = code == KeyEvent.KEYCODE_MEDIA_PLAY ||
            code == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
        if (event.action == KeyEvent.ACTION_DOWN && isResumeKey &&
            mediaKeyShouldResume(
                mediaSession.player.currentMediaItem == null,
                mediaSession.player.playbackState,
            )
        ) {
            resumeRecentPlayback(applicationContext)
            return true
        }
        if (event.action != KeyEvent.ACTION_DOWN) return true
        if (!mediaKeyNeedsExplicitForward(code)) return false
        when (code) {
            KeyEvent.KEYCODE_MEDIA_NEXT -> {
                android.util.Log.i("YY-QUEUE", "媒体键 NEXT → 会话 seekToNext")
                mediaSession.player.seekToNext()
            }
            KeyEvent.KEYCODE_MEDIA_PREVIOUS -> {
                android.util.Log.i("YY-QUEUE", "媒体键 PREVIOUS → 会话 seekToPrevious")
                mediaSession.player.seekToPrevious()
            }
            KeyEvent.KEYCODE_MEDIA_PLAY -> {
                android.util.Log.i("YY-QUEUE", "媒体键 PLAY → 会话 play")
                mediaSession.player.play()
            }
            KeyEvent.KEYCODE_MEDIA_PAUSE -> {
                android.util.Log.i("YY-QUEUE", "媒体键 PAUSE → 会话 pause")
                mediaSession.player.pause()
            }
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                if (mediaSession.player.isPlaying) mediaSession.player.pause()
                else mediaSession.player.play()
            }
            KeyEvent.KEYCODE_MEDIA_STOP -> {
                android.util.Log.i("YY-QUEUE", "媒体键 STOP → 会话 stop")
                mediaSession.player.stop()
            }
        }
        return true
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        val player = mediaSession?.player
        if (player == null || !player.playWhenReady || player.mediaItemCount == 0) {
            stopSelf()
        }
    }

    override fun onDestroy() {
        resumptionExecutor.shutdownNow()
        mediaSession?.run {
            (player as? QueueAwarePlayer)?.releaseQueueSync()
            player.release()
            release()
            mediaSession = null
        }
        super.onDestroy()
    }

    companion object {
        @Volatile
        var mediaSourceDecorator: ((MediaSource) -> MediaSource)? = null

        fun buildMediaItem(
            url: String,
            title: String? = null,
            artist: String? = null,
            durationMs: Long? = null,
            coverUrl: String? = null,
        ): MediaItem =
            MediaItem.Builder()
                .setUri(url)
                .apply {
                    if (url.contains(".m4s")) setMimeType(androidx.media3.common.MimeTypes.AUDIO_MP4)
                    if (durationMs != null && durationMs > 0) {
                        setRequestMetadata(
                            MediaItem.RequestMetadata.Builder()
                                .setExtras(
                                    android.os.Bundle().apply {
                                        putLong(MvAwareSourceFactory.EXTRA_DURATION_MS, durationMs)
                                    },
                                )
                                .build(),
                        )
                    }
                }
                .setMediaMetadata(
                    MediaMetadata.Builder()
                        .setTitle(title)
                        .setArtist(artist)
                        .setArtworkUri(coverUrl?.let { android.net.Uri.parse(it) })
                        .build(),
                )
                .build()
    }
}

data class PlaybackErrorEvent(
    val errorCode: Int,
    val message: String?,
    val atMs: Long = System.currentTimeMillis(),
    val epoch: Int = 0,
)

fun PlayerListenerForErrors(block: (PlaybackErrorEvent) -> Unit): Player.Listener =
    object : Player.Listener {
        override fun onPlayerError(error: PlaybackException) {
            block(PlaybackErrorEvent(error.errorCode, error.message))
        }
    }

fun MoreExecutorsDirect(): Executor = MoreExecutors.directExecutor()
