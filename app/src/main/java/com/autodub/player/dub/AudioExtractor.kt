package com.autodub.player.dub

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import java.io.ByteArrayOutputStream
import java.nio.ByteOrder

/**
 * Extracts and resamples the first audio track of any Android media URI into
 * 16 kHz mono 16-bit PCM samples for speech detection and transcription.
 */
object AudioExtractor {

    data class ExtractedAudio(
        val pcm16Mono16k: ShortArray,
        val durationSeconds: Double
    )

    fun extractMono16kPcm(context: Context, uri: Uri): ExtractedAudio {
        val extractor = MediaExtractor()
        extractor.setDataSource(context, uri, null)

        var audioTrackIndex = -1
        var format: MediaFormat? = null
        for (i in 0 until extractor.trackCount) {
            val fmt = extractor.getTrackFormat(i)
            val mime = fmt.getString(MediaFormat.KEY_MIME) ?: ""
            if (mime.startsWith("audio/")) {
                audioTrackIndex = i
                format = fmt
                break
            }
        }
        require(audioTrackIndex >= 0 && format != null) { "No audio track found in selected file." }

        extractor.selectTrack(audioTrackIndex)
        val mime = format.getString(MediaFormat.KEY_MIME)!!
        val srcSampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        val srcChannels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        val durationUs = if (format.containsKey(MediaFormat.KEY_DURATION)) {
            format.getLong(MediaFormat.KEY_DURATION)
        } else 0L

        val codec = MediaCodec.createDecoderByType(mime)
        codec.configure(format, null, null, 0)
        codec.start()

        val rawPcmBytes = ByteArrayOutputStream()
        val bufferInfo = MediaCodec.BufferInfo()
        var sawInputEOS = false
        var sawOutputEOS = false

        while (!sawOutputEOS) {
            if (!sawInputEOS) {
                val inIdx = codec.dequeueInputBuffer(10_000L)
                if (inIdx >= 0) {
                    val inBuf = codec.getInputBuffer(inIdx)!!
                    val sampleSize = extractor.readSampleData(inBuf, 0)
                    if (sampleSize < 0) {
                        codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        sawInputEOS = true
                    } else {
                        codec.queueInputBuffer(inIdx, 0, sampleSize, extractor.sampleTime, 0)
                        extractor.advance()
                    }
                }
            }

            val outIdx = codec.dequeueOutputBuffer(bufferInfo, 10_000L)
            if (outIdx >= 0) {
                val outBuf = codec.getOutputBuffer(outIdx)!!
                val chunk = ByteArray(bufferInfo.size)
                outBuf.get(chunk)
                outBuf.clear()
                rawPcmBytes.write(chunk)
                codec.releaseOutputBuffer(outIdx, false)
                if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                    sawOutputEOS = true
                }
            }
        }

        codec.stop()
        codec.release()
        extractor.release()

        val shortBuf = java.nio.ByteBuffer.wrap(rawPcmBytes.toByteArray())
            .order(ByteOrder.LITTLE_ENDIAN)
            .asShortBuffer()
        val interleaved = ShortArray(shortBuf.remaining())
        shortBuf.get(interleaved)

        // Downmix to mono
        val monoCount = interleaved.size / srcChannels
        val mono = ShortArray(monoCount)
        for (i in 0 until monoCount) {
            var sum = 0
            for (c in 0 until srcChannels) {
                sum += interleaved[i * srcChannels + c].toInt()
            }
            mono[i] = (sum / srcChannels).toShort()
        }

        // Linear resample to 16,000 Hz
        val ratio = srcSampleRate.toDouble() / 16000.0
        val outLen = (mono.size / ratio).toInt()
        val resampled = ShortArray(outLen)
        for (i in 0 until outLen) {
            val srcPos = i * ratio
            val idx0 = srcPos.toInt().coerceIn(0, mono.size - 1)
            val idx1 = (idx0 + 1).coerceIn(0, mono.size - 1)
            val frac = srcPos - idx0
            resampled[i] = (mono[idx0] * (1.0 - frac) + mono[idx1] * frac).toInt().toShort()
        }

        val durSec = if (durationUs > 0L) durationUs / 1_000_000.0 else (resampled.size / 16000.0)
        return ExtractedAudio(resampled, durSec)
    }
}
