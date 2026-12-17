/*
 * SPDX-FileCopyrightText: 2026 Aurora OSS
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.aurora.store.compose.ui.search

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.SystemClock
import android.util.Log
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.ZipInputStream
import kotlin.math.abs

/**
 * Built-in offline speech recognizer (Vosk). Needs no system RecognitionService, so it works on
 * boxes whose only voice service (e.g. Jio's) never hands results to third-party apps.
 *
 * The small English model (~40 MB) is downloaded on first use into the app's files dir.
 * All methods here block and must run off the main thread.
 */
internal object TvVoskEngine {

    private const val TAG = "TvVoskEngine"
    const val MODEL_NAME = "vosk-model-small-en-us-0.15"
    private const val MODEL_URL = "https://alphacephei.com/vosk/models/$MODEL_NAME.zip"
    private const val SAMPLE_RATE = 16_000

    @Volatile
    private var model: Model? = null

    interface Callback {
        fun onStatus(text: String)
        fun onLevel(level: Float)
        fun onPartial(text: String)
    }

    private fun baseDir(context: Context) = File(context.filesDir, "vosk")
    private fun modelDir(context: Context) = File(baseDir(context), MODEL_NAME)

    fun isModelReady(context: Context): Boolean =
        File(modelDir(context), "am/final.mdl").isFile &&
            File(modelDir(context), "conf/model.conf").isFile &&
            File(modelDir(context), "graph/HCLr.fst").isFile

    /** Downloads and unpacks the model when missing. Returns null on success, else the error. */
    fun ensureModel(context: Context, cancelled: () -> Boolean, cb: Callback): String? {
        if (isModelReady(context)) return null
        val base = baseDir(context).apply { mkdirs() }
        val zip = File(context.cacheDir, "$MODEL_NAME.zip.part")
        val staging = File(base, "staging")
        return try {
            cb.onStatus("Downloading offline voice model (first use only)…")
            var connection = open(URL(MODEL_URL))
            var redirects = 0
            while (connection.responseCode in 300..399 && redirects < 5) {
                val next = connection.getHeaderField("Location") ?: break
                val nextUrl = URL(connection.url, next)
                connection.disconnect()
                connection = open(nextUrl)
                redirects++
            }
            if (connection.responseCode != 200) {
                return "model download failed (HTTP ${connection.responseCode})"
            }
            val total = connection.getHeaderField("Content-Length")?.toLongOrNull() ?: -1L
            var done = 0L
            var lastPercent = -1
            connection.inputStream.use { input ->
                FileOutputStream(zip).use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        if (cancelled()) return "cancelled"
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        done += n
                        val percent = if (total > 0) (done * 100 / total).toInt() else -1
                        if (percent != lastPercent) {
                            lastPercent = percent
                            val mb = done / (1024 * 1024)
                            val totalMb = if (total > 0) total / (1024 * 1024) else 40
                            cb.onStatus(
                                "Downloading offline voice model (first use only)… " +
                                    (if (percent >= 0) "$percent% · " else "") + "$mb / $totalMb MB"
                            )
                            cb.onLevel(if (percent >= 0) percent / 100f else 0f)
                        }
                    }
                }
            }
            connection.disconnect()
            if (total > 0 && done < total) return "model download incomplete ($done of $total bytes)"

            cb.onStatus("Unpacking voice model…")
            staging.deleteRecursively()
            staging.mkdirs()
            val stagingPath = staging.canonicalPath + File.separator
            ZipInputStream(zip.inputStream().buffered()).use { zin ->
                while (true) {
                    val entry = zin.nextEntry ?: break
                    val out = File(staging, entry.name)
                    if (!out.canonicalPath.startsWith(stagingPath)) continue
                    if (entry.isDirectory) {
                        out.mkdirs()
                    } else {
                        out.parentFile?.mkdirs()
                        FileOutputStream(out).use { zin.copyTo(it) }
                    }
                }
            }
            val unpacked = File(staging, MODEL_NAME)
            val target = modelDir(context)
            target.deleteRecursively()
            if (!unpacked.renameTo(target)) return "could not move model into place"
            staging.deleteRecursively()
            zip.delete()
            if (isModelReady(context)) null else "model files missing after unpack"
        } catch (t: Throwable) {
            Log.e(TAG, "Model download failed", t)
            "model download failed (${t.javaClass.simpleName}: ${t.message})"
        } finally {
            if (zip.exists() && !isModelReady(context)) zip.delete()
        }
    }

    private fun open(url: URL): HttpURLConnection =
        (url.openConnection() as HttpURLConnection).apply {
            connectTimeout = 20_000
            readTimeout = 30_000
            instanceFollowRedirects = true
        }

    private fun loadModel(context: Context): Model {
        model?.let { return it }
        synchronized(this) {
            model?.let { return it }
            val m = Model(modelDir(context).absolutePath)
            model = m
            return m
        }
    }

    private fun textOf(json: String?, key: String): String =
        runCatching { JSONObject(json ?: "").optString(key) }.getOrDefault("").trim()

    /**
     * Records from the mic (VOICE_RECOGNITION, then MIC if that source stays silent) and returns
     * either Result.success(text, maybe blank) or Result.failure with a readable reason.
     */
    @SuppressLint("MissingPermission")
    fun listen(context: Context, stopRequested: () -> Boolean, cb: Callback): Result<String> {
        val m = try {
            cb.onStatus("Loading offline voice model…")
            loadModel(context)
        } catch (t: Throwable) {
            Log.e(TAG, "Model load failed", t)
            return Result.failure(
                IllegalStateException("built-in engine could not load (${t.javaClass.simpleName}: ${t.message})")
            )
        }
        val recognizer = try {
            Recognizer(m, SAMPLE_RATE.toFloat())
        } catch (t: Throwable) {
            return Result.failure(IllegalStateException("built-in recognizer failed (${t.javaClass.simpleName})"))
        }
        try {
            val min = AudioRecord.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            if (min <= 0) return Result.failure(IllegalStateException("16 kHz recording not supported"))
            val bufferSize = maxOf(min, SAMPLE_RATE / 5) // ~200 ms
            val sources = listOf(
                MediaRecorder.AudioSource.VOICE_RECOGNITION to "VOICE_RECOGNITION",
                MediaRecorder.AudioSource.MIC to "MIC"
            )
            var openedAny = false
            var lastPartial = ""
            for ((i, pair) in sources.withIndex()) {
                val (source, sourceName) = pair
                if (stopRequested()) break
                val rec = (
                    try {
                        AudioRecord(
                        source,
                        SAMPLE_RATE,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        bufferSize * 2
                    )
                    } catch (t: Throwable) {
                        null
                    }
                    ) ?: continue
                if (rec.state != AudioRecord.STATE_INITIALIZED) {
                    rec.release()
                    continue
                }
                try {
                    rec.startRecording()
                } catch (t: Throwable) {
                    rec.release()
                    continue
                }
                if (rec.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                    rec.release()
                    continue
                }
                openedAny = true
                cb.onStatus("Listening… say an app name (built-in, $sourceName)")
                val buf = ShortArray(bufferSize)
                val started = SystemClock.elapsedRealtime()
                var peakAll = 0
                var silentSwitch = false
                try {
                    while (!stopRequested()) {
                        val elapsed = SystemClock.elapsedRealtime() - started
                        if (elapsed > 10_000) break
                        // This source never delivers any signal: try the next one
                        if (elapsed > 2_500 && peakAll < 60 && i < sources.size - 1) {
                            silentSwitch = true
                            break
                        }
                        val n = rec.read(buf, 0, buf.size)
                        if (n < 0) {
                            Log.w(TAG, "AudioRecord.read=$n on $sourceName")
                            break
                        }
                        if (n == 0) continue
                        var p = 0
                        for (k in 0 until n) {
                            val v = abs(buf[k].toInt())
                            if (v > p) p = v
                        }
                        if (p > peakAll) peakAll = p
                        cb.onLevel((p / 12_000f).coerceIn(0f, 1f))
                        if (recognizer.acceptWaveForm(buf, n)) {
                            val text = textOf(recognizer.result, "text")
                            if (text.isNotBlank()) return Result.success(text)
                        } else {
                            val partial = textOf(recognizer.partialResult, "partial")
                            if (partial.isNotBlank() && partial != lastPartial) {
                                lastPartial = partial
                                cb.onPartial(partial)
                            }
                        }
                    }
                } finally {
                    runCatching { rec.stop() }
                    rec.release()
                }
                if (silentSwitch) {
                    Log.w(TAG, "$sourceName silent, trying next source")
                    continue
                }
                val text = textOf(recognizer.finalResult, "text")
                if (text.isNotBlank()) return Result.success(text)
                if (peakAll < 60) {
                    return Result.failure(
                        IllegalStateException("no audio reached the app from the mic ($sourceName)")
                    )
                }
                return Result.success("")
            }
            if (!openedAny) {
                return Result.failure(
                    IllegalStateException("microphone could not be opened (busy or blocked)")
                )
            }
            val text = textOf(recognizer.finalResult, "text")
            return if (text.isNotBlank()) {
                Result.success(text)
            } else {
                Result.failure(IllegalStateException("no audio reached the app from the mic"))
            }
        } finally {
            runCatching { recognizer.close() }
        }
    }
}
