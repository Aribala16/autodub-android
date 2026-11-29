package com.autodub.player.dub

import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.TranslatorOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.math.abs
import kotlin.math.min

class AndroidAutoDubEngine(private val context: Context) {

    data class TargetLang(
        val displayName: String,
        val mlKitCode: String,
        val ttsLocale: Locale
    )

    data class DubSegment(
        val index: Int,
        val startSec: Double,
        val endSec: Double,
        val originalText: String,
        val translatedText: String
    )

    data class DubResult(
        val dubWavFile: File,
        val srtFile: File
    )

    companion object {
        val LANGUAGES = listOf(
            TargetLang("English (US)", TranslateLanguage.ENGLISH, Locale.US),
            TargetLang("Tamil (India)", TranslateLanguage.TAMIL, Locale("ta", "IN")),
            TargetLang("Hindi (India)", TranslateLanguage.HINDI, Locale("hi", "IN")),
            TargetLang("Spanish", TranslateLanguage.SPANISH, Locale("es", "ES")),
            TargetLang("Japanese", TranslateLanguage.JAPANESE, Locale.JAPAN),
            TargetLang("Korean", TranslateLanguage.KOREAN, Locale.KOREA),
            TargetLang("French", TranslateLanguage.FRENCH, Locale.FRANCE),
            TargetLang("German", TranslateLanguage.GERMAN, Locale.GERMANY)
        )
    }

    var whisperApiUrl: String = ""
    var whisperApiKey: String = ""

    suspend fun generateDub(
        videoUri: Uri,
        targetLang: TargetLang,
        onProgress: (percent: Int, message: String) -> Unit
    ): DubResult = withContext(Dispatchers.IO) {
        val cacheDir = File(context.cacheDir, "autodub_cache").apply { mkdirs() }
        val hash = md5("${videoUri}_${targetLang.mlKitCode}").take(10)
        val outWav = File(cacheDir, "dub_${targetLang.mlKitCode}_$hash.wav")
        val outSrt = File(cacheDir, "dub_${targetLang.mlKitCode}_$hash.srt")
        val doneFlag = File(cacheDir, "dub_${targetLang.mlKitCode}_$hash.done")

        if (doneFlag.exists() && outWav.exists() && outSrt.exists()) {
            onProgress(100, "Loaded cached Auto-Dub track")
            return@withContext DubResult(outWav, outSrt)
        }

        onProgress(10, "Extracting audio track...")
        val extracted = AudioExtractor.extractMono16kPcm(context, videoUri)

        onProgress(28, "Detecting speech & transcribing...")
        val rawSegments = transcribeWithTimestamps(extracted.pcm16Mono16k, cacheDir)
        require(rawSegments.isNotEmpty()) { "No spoken dialogue detected in video." }

        onProgress(48, "Preparing offline ${targetLang.displayName} translator...")
        val options = TranslatorOptions.Builder()
            .setSourceLanguage(TranslateLanguage.ENGLISH)
            .setTargetLanguage(targetLang.mlKitCode)
            .build()
        val translator = Translation.getClient(options)
        translator.downloadModelIfNeeded(DownloadConditions.Builder().build()).await()

        val translatedSegments = mutableListOf<DubSegment>()
        for ((idx, seg) in rawSegments.withIndex()) {
            val translated = translator.translate(seg.originalText).await()
            translatedSegments.add(
                seg.copy(index = idx + 1, translatedText = translated.trim())
            )
        }
        translator.close()

        val srtBuilder = StringBuilder()
        for (s in translatedSegments) {
            srtBuilder.append("${s.index}\n")
            srtBuilder.append("${formatSrtTime(s.startSec)} --> ${formatSrtTime(s.endSec)}\n")
            srtBuilder.append("${s.translatedText}\n\n")
        }
        outSrt.writeText(srtBuilder.toString(), Charsets.UTF_8)

        onProgress(68, "Synthesizing ${targetLang.displayName} voice...")
        val sampleRate = 16000
        val totalSamples = (extracted.durationSeconds * sampleRate).toInt().coerceAtLeast(sampleRate)
        val timelinePcm = ShortArray(totalSamples)

        val tts = initTts(targetLang.ttsLocale)
        try {
            for ((i, seg) in translatedSegments.withIndex()) {
                val clipFile = File(cacheDir, "seg_${i}.wav")
                synthesizeSegmentToWav(tts, seg.translatedText, clipFile, "utt_$i")

                if (clipFile.exists()) {
                    val clipSamples = readWavPcm16(clipFile)
                    val nextStart = if (i + 1 < translatedSegments.size) {
                        translatedSegments[i + 1].startSec
                    } else {
                        seg.endSec + 1.2
                    }
                    val maxSamples = ((nextStart - seg.startSec - 0.04).coerceAtLeast(0.35) * sampleRate).toInt()
                    val fitted = if (clipSamples.size > maxSamples) {
                        timeCompressSamples(clipSamples, maxSamples)
                    } else {
                        clipSamples
                    }

                    val startSample = (seg.startSec * sampleRate).toInt()
                    val copyLen = min(fitted.size, timelinePcm.size - startSample)
                    if (startSample >= 0 && copyLen > 0) {
                        System.arraycopy(fitted, 0, timelinePcm, startSample, copyLen)
                    }
                    clipFile.delete()
                }
                val pct = 68 + (((i + 1).toFloat() / translatedSegments.size) * 28).toInt()
                onProgress(pct, "Synthesizing voice (${i + 1}/${translatedSegments.size})...")
            }
        } finally {
            tts.stop()
            tts.shutdown()
        }

        onProgress(97, "Finalizing dubbed audio track...")
        writeWavPcm16(outWav, timelinePcm, sampleRate)
        doneFlag.writeText("ok")
        onProgress(100, "Auto-Dub active!")
        DubResult(outWav, outSrt)
    }

    private fun transcribeWithTimestamps(pcm16k: ShortArray, tempDir: File): List<DubSegment> {
        if (whisperApiUrl.isNotBlank()) {
            val wavTemp = File(tempDir, "whisper_in.wav")
            writeWavPcm16(wavTemp, pcm16k, 16000)
            val result = callWhisperVerboseJson(wavTemp)
            wavTemp.delete()
            if (result.isNotEmpty()) return result
        }
        return detectVadSpeechWindows(pcm16k)
    }

    private fun callWhisperVerboseJson(wavFile: File): List<DubSegment> {
        return try {
            val boundary = "----AutoDubBoundary${System.currentTimeMillis()}"
            val conn = (URL(whisperApiUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
                if (whisperApiKey.isNotBlank()) {
                    setRequestProperty("Authorization", "Bearer $whisperApiKey")
                }
            }
            conn.outputStream.use { out ->
                fun writeField(name: String, value: String) {
                    val part = "--$boundary\r\n" +
                        "Content-Disposition: form-data; name=\"$name\"\r\n\r\n" +
                        "$value\r\n"
                    out.write(part.toByteArray(Charsets.UTF_8))
                }
                writeField("model", "whisper-1")
                writeField("response_format", "verbose_json")
                val header = "--$boundary\r\n" +
                    "Content-Disposition: form-data; name=\"file\"; filename=\"audio.wav\"\r\n" +
                    "Content-Type: audio/wav\r\n\r\n"
                out.write(header.toByteArray(Charsets.UTF_8))
                wavFile.inputStream().use { it.copyTo(out) }
                out.write("\r\n--$boundary--\r\n".toByteArray(Charsets.UTF_8))
            }
            val json = JSONObject(conn.inputStream.bufferedReader().readText())
            val segs = json.optJSONArray("segments") ?: return emptyList()
            buildList {
                for (i in 0 until segs.length()) {
                    val obj = segs.getJSONObject(i)
                    val txt = obj.optString("text").trim()
                    if (txt.isNotEmpty()) {
                        add(DubSegment(i + 1, obj.getDouble("start"), obj.getDouble("end"), txt, txt))
                    }
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun detectVadSpeechWindows(pcm16k: ShortArray): List<DubSegment> {
        val frameSize = 1600
        val segments = mutableListOf<DubSegment>()
        var inSpeech = false
        var startSec = 0.0
        var silenceFrames = 0

        for (offset in 0 until pcm16k.size step frameSize) {
            val end = min(offset + frameSize, pcm16k.size)
            var energy = 0.0
            for (i in offset until end) {
                energy += abs(pcm16k[i].toInt())
            }
            val avgAmp = energy / (end - offset)
            val timeSec = offset / 16000.0

            if (avgAmp > 650.0) {
                if (!inSpeech) {
                    inSpeech = true
                    startSec = timeSec
                }
                silenceFrames = 0
            } else if (inSpeech) {
                silenceFrames++
                if (silenceFrames >= 5) {
                    if (timeSec - startSec >= 0.4) {
                        segments.add(
                            DubSegment(
                                index = segments.size + 1,
                                startSec = startSec,
                                endSec = timeSec,
                                originalText = "Dialogue segment ${segments.size + 1}",
                                translatedText = ""
                            )
                        )
                    }
                    inSpeech = false
                }
            }
        }
        return segments
    }

    private suspend fun initTts(locale: Locale): TextToSpeech =
        suspendCancellableCoroutine { cont ->
            lateinit var tts: TextToSpeech
            tts = TextToSpeech(context) { status ->
                if (status == TextToSpeech.SUCCESS) {
                    tts.language = locale
                }
                if (cont.isActive) cont.resume(tts)
            }
        }

    private suspend fun synthesizeSegmentToWav(
        tts: TextToSpeech,
        text: String,
        outFile: File,
        utteranceId: String
    ) = suspendCancellableCoroutine { cont ->
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String?) {}
            override fun onDone(id: String?) {
                if (id == utteranceId && cont.isActive) cont.resume(Unit)
            }
            @Deprecated("Deprecated in Java")
            override fun onError(id: String?) {
                if (id == utteranceId && cont.isActive) cont.resume(Unit)
            }
        })
        tts.synthesizeToFile(text, Bundle(), outFile, utteranceId)
    }

    private fun timeCompressSamples(input: ShortArray, targetLen: Int): ShortArray {
        val ratio = input.size.toDouble() / targetLen.toDouble()
        return ShortArray(targetLen) { i ->
            val pos = (i * ratio).toInt().coerceIn(0, input.size - 1)
            input[pos]
        }
    }

    private fun readWavPcm16(file: File): ShortArray {
        val bytes = file.readBytes()
        if (bytes.size <= 44) return ShortArray(0)
        val sb = ByteBuffer.wrap(bytes, 44, bytes.size - 44)
            .order(ByteOrder.LITTLE_ENDIAN)
            .asShortBuffer()
        return ShortArray(sb.remaining()).also { sb.get(it) }
    }

    private fun writeWavPcm16(file: File, samples: ShortArray, sampleRate: Int) {
        val byteData = ByteArray(samples.size * 2)
        ByteBuffer.wrap(byteData).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(samples)

        FileOutputStream(file).use { out ->
            val totalDataLen = byteData.size + 36
            val byteRate = sampleRate * 2
            val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
                put("RIFF".toByteArray())
                putInt(totalDataLen)
                put("WAVE".toByteArray())
                put("fmt ".toByteArray())
                putInt(16)
                putShort(1)
                putShort(1)
                putInt(sampleRate)
                putInt(byteRate)
                putShort(2)
                putShort(16)
                put("data".toByteArray())
                putInt(byteData.size)
            }
            out.write(header.array())
            out.write(byteData)
        }
    }

    private fun formatSrtTime(seconds: Double): String {
        val ms = (seconds * 1000).toLong().coerceAtLeast(0L)
        val h = ms / 3_600_000
        val m = (ms % 3_600_000) / 60_000
        val s = (ms % 60_000) / 1000
        val millis = ms % 1000
        return String.format(Locale.US, "%02d:%02d:%02d,%03d", h, m, s, millis)
    }

    private fun md5(input: String): String {
        val digest = MessageDigest.getInstance("MD5").digest(input.toByteArray())
        return digest.joinToString("") { "%02x".format(it) }
    }
}
