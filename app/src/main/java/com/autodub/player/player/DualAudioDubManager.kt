package com.autodub.player.player

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import java.io.File
import kotlin.math.abs

/**
 * Synchronizes a primary Video+OriginalAudio ExoPlayer with a secondary DubbedAudio ExoPlayer,
 * enabling instant Original/Dubbed switching, background audio ducking, and sync offset tuning.
 */
@OptIn(UnstableApi::class)
class DualAudioDubManager(context: Context) {

    val videoPlayer: ExoPlayer = ExoPlayer.Builder(context).build()
    private val dubAudioPlayer: ExoPlayer = ExoPlayer.Builder(context).build()

    private var currentVideoUri: Uri? = null
    private var dubReady: Boolean = false
    private var dubEnabled: Boolean = false
    private var duckOriginal: Boolean = true
    private var syncOffsetMs: Long = 0L

    private val syncHandler = Handler(Looper.getMainLooper())
    private val syncRunnable = object : Runnable {
        override fun run() {
            keepDubInSync()
            syncHandler.postDelayed(this, 250L)
        }
    }

    init {
        videoPlayer.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (!dubReady || !dubEnabled) return
                if (isPlaying) {
                    syncDubPositionImmediate()
                    dubAudioPlayer.play()
                } else {
                    dubAudioPlayer.pause()
                }
            }

            override fun onPositionDiscontinuity(
                oldPosition: Player.PositionInfo,
                newPosition: Player.PositionInfo,
                reason: Int
            ) {
                if (dubReady && dubEnabled) {
                    syncDubPositionImmediate()
                }
            }

            override fun onPlaybackParametersChanged(playbackParameters: PlaybackParameters) {
                dubAudioPlayer.playbackParameters = playbackParameters
            }
        })
        syncHandler.post(syncRunnable)
    }

    fun loadMedia(uri: Uri) {
        currentVideoUri = uri
        dubReady = false
        dubEnabled = false
        syncOffsetMs = 0L

        dubAudioPlayer.stop()
        dubAudioPlayer.clearMediaItems()

        videoPlayer.volume = 1.0f
        videoPlayer.setMediaItem(MediaItem.fromUri(uri))
        videoPlayer.prepare()
        videoPlayer.playWhenReady = true
    }

    fun attachDubTrack(dubWavFile: File, srtFile: File?, enableNow: Boolean = true) {
        val videoUri = currentVideoUri ?: return

        // Attach translated SRT subtitles directly to primary PlayerView
        if (srtFile != null && srtFile.exists()) {
            val subConfig = MediaItem.SubtitleConfiguration.Builder(Uri.fromFile(srtFile))
                .setMimeType(MimeTypes.APPLICATION_SUBRIP)
                .setLanguage("und")
                .setSelectionFlags(C.SELECTION_FLAG_DEFAULT)
                .build()

            val currentPos = videoPlayer.currentPosition
            val wasPlaying = videoPlayer.isPlaying
            val updatedItem = MediaItem.Builder()
                .setUri(videoUri)
                .setSubtitleConfigurations(listOf(subConfig))
                .build()

            videoPlayer.setMediaItem(updatedItem, currentPos)
            videoPlayer.prepare()
            videoPlayer.playWhenReady = wasPlaying
        }

        dubAudioPlayer.setMediaItem(MediaItem.fromUri(Uri.fromFile(dubWavFile)))
        dubAudioPlayer.prepare()
        dubReady = true
        setDubMode(enabled = enableNow, duck = duckOriginal)
    }

    fun setDubMode(enabled: Boolean, duck: Boolean) {
        dubEnabled = enabled && dubReady
        duckOriginal = duck

        if (!dubEnabled) {
            dubAudioPlayer.pause()
            dubAudioPlayer.volume = 0f
            videoPlayer.volume = 1.0f
            return
        }

        // Duck original track to 18% so background music/SFX remain audible underneath AI voice
        videoPlayer.volume = if (duckOriginal) 0.18f else 0.0f
        dubAudioPlayer.volume = 1.0f
        syncDubPositionImmediate()
        if (videoPlayer.isPlaying) {
            dubAudioPlayer.play()
        }
    }

    fun setSyncOffsetSeconds(seconds: Float) {
        syncOffsetMs = (seconds * 1000f).toLong()
        if (dubEnabled) {
            syncDubPositionImmediate()
        }
    }

    private fun syncDubPositionImmediate() {
        val target = (videoPlayer.currentPosition + syncOffsetMs).coerceAtLeast(0L)
        dubAudioPlayer.seekTo(target)
    }

    private fun keepDubInSync() {
        if (!dubReady || !dubEnabled || !videoPlayer.isPlaying) return
        val expected = (videoPlayer.currentPosition + syncOffsetMs).coerceAtLeast(0L)
        val drift = abs(dubAudioPlayer.currentPosition - expected)
        if (drift > 90L) {
            dubAudioPlayer.seekTo(expected)
        }
    }

    fun release() {
        syncHandler.removeCallbacks(syncRunnable)
        videoPlayer.release()
        dubAudioPlayer.release()
    }
}
