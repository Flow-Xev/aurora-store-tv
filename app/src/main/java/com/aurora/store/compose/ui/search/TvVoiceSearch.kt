/*
 * SPDX-FileCopyrightText: 2026 Aurora OSS
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.aurora.store.compose.ui.search

import android.Manifest
import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognitionService
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import kotlin.math.abs

private const val TAG = "TvVoiceSearch"

/**
 * Voice search for TV boxes that often lack a full Google app.
 *
 * Chain: every installed RecognitionService picked explicitly (Katniss, then the Google app,
 * then the system default, then any other) -> a RECOGNIZE_SPEECH activity -> an AudioRecord
 * mic test with a level meter, so the user can at least see whether audio reaches the app.
 * Every failure is shown on screen with the SpeechRecognizer error name.
 */
internal class TvVoiceSearch(private val context: Context) {

    /** Set by the composable on every composition. */
    var onText: (String) -> Unit = {}

    /** Launches the RECOGNIZE_SPEECH activity; returns true when it opened. */
    var launchActivity: (Intent) -> Boolean = { false }

    var listening by mutableStateOf(false)
        private set
    var meterActive by mutableStateOf(false)
        private set
    var partial by mutableStateOf("")
        private set
    var status by mutableStateOf("")
        private set
    var isError by mutableStateOf(false)
        private set

    /** 0..1 input level while listening or testing the mic, negative when hidden. */
    var level by mutableFloatStateOf(-1f)
        private set

    val busy: Boolean get() = listening || meterActive

    private val main = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    private var session = 0
    private var candidates: List<ComponentName?> = emptyList()
    private var index = 0
    private var engineLabel = ""
    private var ready = false
    private var heardSomething = false
    private val trail = mutableListOf<String>()

    @Volatile
    private var meterRunning = false

    val speechIntent: Intent
        get() = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            .putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.packageName)
            .putExtra(RecognizerIntent.EXTRA_PROMPT, "Say an app name")

    private fun hasMicPermission(): Boolean = ContextCompat.checkSelfPermission(
        context,
        Manifest.permission.RECORD_AUDIO
    ) == PackageManager.PERMISSION_GRANTED

    /** Installed recognition services, best first. A null entry means "system default". */
    private fun findEngines(): List<ComponentName?> {
        val pm = context.packageManager
        val installed = runCatching {
            @Suppress("DEPRECATION")
            pm.queryIntentServices(Intent(RecognitionService.SERVICE_INTERFACE), 0)
        }.getOrNull().orEmpty()
            .mapNotNull { it.serviceInfo }
            .map { ComponentName(it.packageName, it.name) }
            .distinct()
        val systemDefault = runCatching {
            Settings.Secure.getString(context.contentResolver, "voice_recognition_service")
        }.getOrNull()?.takeIf { it.isNotBlank() }
            ?.let { ComponentName.unflattenFromString(it) }

        fun rank(c: ComponentName): Int = when {
            c.packageName == "com.google.android.katniss" -> 0
            c.packageName == "com.google.android.googlequicksearchbox" -> 1
            c == systemDefault -> 2
            else -> 3
        }

        val ordered: List<ComponentName?> = installed.sortedBy { rank(it) }
        val available = runCatching { SpeechRecognizer.isRecognitionAvailable(context) }
            .getOrDefault(false)
        Log.i(TAG, "engines=$ordered default=$systemDefault available=$available")
        return if (ordered.isEmpty() && available) listOf(null) else ordered
    }

    fun toggle() {
        when {
            meterActive -> meterRunning = false
            listening -> {
                status = "Processing…"
                runCatching { recognizer?.stopListening() }
            }
        }
    }

    /** Starts the whole chain. Call only once RECORD_AUDIO is granted. */
    fun begin() {
        reset()
        trail.clear()
        candidates = findEngines()
        index = 0
        if (candidates.isEmpty()) {
            trail.add("no RecognitionService installed")
            fallbackToActivity()
        } else {
            startEngine()
        }
    }

    /** RECORD_AUDIO was refused: a voice app may still work, it records on its own. */
    fun permissionDenied() {
        reset()
        trail.clear()
        trail.add("microphone permission denied")
        if (!launchActivity(speechIntent)) {
            fail(
                "Microphone permission denied. Allow it in Settings › Apps › Aurora Store › " +
                    "Permissions, then press the mic again."
            )
        } else {
            status = "Opening voice app…"
        }
    }

    fun onActivityResult(text: String?, resultCode: Int) {
        if (!text.isNullOrBlank()) {
            reset()
            onText(text)
            return
        }
        trail.add("voice app returned nothing (result $resultCode)")
        if (hasMicPermission()) startMeter() else fail(summary("Voice search failed."))
    }

    fun dispose() {
        session++
        meterRunning = false
        main.removeCallbacksAndMessages(null)
        destroyRecognizer()
    }

    private fun reset() {
        session++
        main.removeCallbacksAndMessages(null)
        destroyRecognizer()
        meterRunning = false
        listening = false
        meterActive = false
        partial = ""
        status = ""
        isError = false
        level = -1f
    }

    private fun destroyRecognizer() {
        val r = recognizer ?: return
        recognizer = null
        runCatching { r.cancel() }
        runCatching { r.destroy() }
    }

    private fun startEngine() {
        destroyRecognizer()
        main.removeCallbacksAndMessages(null)
        if (index >= candidates.size) {
            fallbackToActivity()
            return
        }
        val component = candidates[index]
        val token = ++session
        ready = false
        heardSomething = false
        partial = ""
        engineLabel = component?.packageName ?: "system default"
        val created = runCatching {
            if (component != null) {
                SpeechRecognizer.createSpeechRecognizer(context, component)
            } else {
                SpeechRecognizer.createSpeechRecognizer(context)
            }
        }
        val r = created.getOrNull()
        if (r == null) {
            nextEngine("could not create (${created.exceptionOrNull()?.javaClass?.simpleName})")
            return
        }
        recognizer = r
        r.setRecognitionListener(Listener(token))
        listening = true
        isError = false
        level = 0f
        status = "Connecting to $engineLabel…"
        val started = runCatching { r.startListening(speechIntent) }
        if (started.isFailure) {
            nextEngine("startListening failed (${started.exceptionOrNull()?.javaClass?.simpleName})")
            return
        }
        // Engine never answered: move on
        main.postDelayed({
            if (token == session && !ready) nextEngine("no response in 6s")
        }, 6_000)
        // Make the engine finish if it keeps listening forever
        main.postDelayed({
            if (token == session && listening) runCatching { recognizer?.stopListening() }
        }, 15_000)
        main.postDelayed({
            if (token == session && listening) {
                if (heardSomething) fail(summary("Timed out waiting for $engineLabel."))
                else nextEngine("timed out, no audio")
            }
        }, 22_000)
    }

    private fun nextEngine(reason: String) {
        Log.w(TAG, "$engineLabel: $reason")
        trail.add("$engineLabel: $reason")
        index++
        if (index < candidates.size) startEngine() else fallbackToActivity()
    }

    private fun fallbackToActivity() {
        session++
        main.removeCallbacksAndMessages(null)
        destroyRecognizer()
        listening = false
        partial = ""
        level = -1f
        if (launchActivity(speechIntent)) {
            isError = false
            status = "Opening voice app…"
        } else {
            trail.add("no RECOGNIZE_SPEECH app")
            if (hasMicPermission()) startMeter() else fail(summary("Voice search failed."))
        }
    }

    private fun fail(message: String) {
        session++
        main.removeCallbacksAndMessages(null)
        destroyRecognizer()
        meterRunning = false
        listening = false
        meterActive = false
        partial = ""
        level = -1f
        isError = true
        status = message
    }

    private fun summary(head: String): String =
        if (trail.isEmpty()) head else "$head Tried: ${trail.joinToString("; ")}"

    private inner class Listener(private val token: Int) : RecognitionListener {
        private fun live() = token == session

        override fun onReadyForSpeech(params: Bundle?) {
            if (!live()) return
            ready = true
            isError = false
            status = "Listening… say an app name ($engineLabel)"
        }

        override fun onBeginningOfSpeech() {
            if (!live()) return
            ready = true
            heardSomething = true
        }

        override fun onRmsChanged(rmsdB: Float) {
            if (!live()) return
            level = ((rmsdB + 2f) / 12f).coerceIn(0f, 1f)
            if (rmsdB > 4f) heardSomething = true
        }

        override fun onBufferReceived(buffer: ByteArray?) {}

        override fun onEndOfSpeech() {
            if (!live()) return
            status = "Recognizing…"
        }

        override fun onEvent(eventType: Int, params: Bundle?) {}

        override fun onPartialResults(partialResults: Bundle?) {
            if (!live()) return
            partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.firstOrNull()?.takeIf { it.isNotBlank() }?.let { partial = it }
        }

        override fun onResults(results: Bundle?) {
            if (!live()) return
            val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.firstOrNull()
            if (text.isNullOrBlank()) {
                if (heardSomething) {
                    fail("Didn't catch that (empty result from $engineLabel). Press the mic to try again.")
                } else {
                    nextEngine("empty result, no audio")
                }
            } else {
                reset()
                onText(text)
            }
        }

        override fun onError(error: Int) {
            if (!live()) return
            val name = speechErrorName(error)
            val noSpeech = error == SpeechRecognizer.ERROR_NO_MATCH ||
                error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT
            if (noSpeech && heardSomething) {
                fail("Didn't catch that ($name from $engineLabel). Press the mic to try again.")
            } else {
                nextEngine(name)
            }
        }
    }

    /** Last resort: record raw audio so the user sees whether the remote's mic reaches us. */
    @SuppressLint("MissingPermission")
    private fun startMeter() {
        if (!hasMicPermission()) {
            fail(summary("Microphone permission denied."))
            return
        }
        session++
        main.removeCallbacksAndMessages(null)
        destroyRecognizer()
        val token = session
        listening = false
        meterActive = true
        meterRunning = true
        isError = true
        level = 0f
        status = "No speech engine worked. Mic test: speak now and watch the bar…"
        val earlier = trail.toList()

        Thread({
            val rate = 16_000
            var usedSource = ""
            var bestPeak = 0
            val opened = mutableListOf<String>()
            val sources = listOf(
                MediaRecorder.AudioSource.VOICE_RECOGNITION to "VOICE_RECOGNITION",
                MediaRecorder.AudioSource.MIC to "MIC"
            )
            for ((source, sourceName) in sources) {
                if (!meterRunning) break
                val min = AudioRecord.getMinBufferSize(
                    rate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                )
                if (min <= 0) continue
                val rec = runCatching {
                    AudioRecord(
                        source,
                        rate,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        min * 2
                    )
                }.getOrNull() ?: continue
                if (rec.state != AudioRecord.STATE_INITIALIZED) {
                    rec.release()
                    continue
                }
                runCatching { rec.startRecording() }
                if (rec.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                    rec.release()
                    continue
                }
                opened.add(sourceName)
                usedSource = sourceName
                main.post {
                    if (token == session) {
                        status = "No speech engine worked. Mic test ($sourceName): speak now…"
                    }
                }
                val buf = ShortArray(min)
                var peak = 0
                val end = SystemClock.elapsedRealtime() + 7_000
                while (meterRunning && SystemClock.elapsedRealtime() < end) {
                    val n = rec.read(buf, 0, buf.size)
                    if (n < 0) break
                    var p = 0
                    for (i in 0 until n) {
                        val v = abs(buf[i].toInt())
                        if (v > p) p = v
                    }
                    if (p > peak) peak = p
                    val lvl = (p / 12_000f).coerceIn(0f, 1f)
                    main.post { if (token == session) level = lvl }
                }
                runCatching { rec.stop() }
                rec.release()
                if (peak > bestPeak) bestPeak = peak
                if (peak >= 500) break
            }
            val percent = bestPeak * 100 / 32_767
            val tried = if (earlier.isEmpty()) "" else " Tried: ${earlier.joinToString("; ")}"
            val message = when {
                opened.isEmpty() ->
                    "Microphone could not be opened (AudioRecord failed for VOICE_RECOGNITION and MIC). " +
                        "The remote's voice service may be holding it.$tried"
                bestPeak >= 500 ->
                    "Mic works ($usedSource, peak $percent%) but no speech engine on this box could " +
                        "transcribe. Install \"Speech Services by Google\" or the Google app, then retry.$tried"
                else ->
                    "No audio reached the app (${opened.joinToString("/")}, peak $percent%). The remote's " +
                        "mic may only feed the system assistant.$tried"
            }
            main.post {
                if (token == session) {
                    meterRunning = false
                    meterActive = false
                    level = -1f
                    isError = true
                    status = message
                }
            }
        }, "tv-voice-meter").start()
    }
}

internal fun speechErrorName(error: Int): String = when (error) {
    1 -> "ERROR_NETWORK_TIMEOUT"
    2 -> "ERROR_NETWORK"
    3 -> "ERROR_AUDIO"
    4 -> "ERROR_SERVER"
    5 -> "ERROR_CLIENT"
    6 -> "ERROR_SPEECH_TIMEOUT"
    7 -> "ERROR_NO_MATCH"
    8 -> "ERROR_RECOGNIZER_BUSY"
    9 -> "ERROR_INSUFFICIENT_PERMISSIONS"
    10 -> "ERROR_TOO_MANY_REQUESTS"
    11 -> "ERROR_SERVER_DISCONNECTED"
    12 -> "ERROR_LANGUAGE_NOT_SUPPORTED"
    13 -> "ERROR_LANGUAGE_UNAVAILABLE"
    14 -> "ERROR_CANNOT_CHECK_SUPPORT"
    15 -> "ERROR_CANNOT_LISTEN_TO_DOWNLOAD_EVENTS"
    else -> "ERROR_$error"
} + " ($error)"
