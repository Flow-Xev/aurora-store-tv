/*
 * SPDX-FileCopyrightText: 2026 Aurora OSS
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.aurora.store.compose.ui.search

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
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
import com.aurora.store.util.Preferences
import com.aurora.store.util.save

private const val TAG = "TvVoiceSearch"

private const val KEY_ENGINE = "TV_VOICE_ENGINE"
private const val KEY_SYSTEM_FAILED = "TV_VOICE_SYSTEM_FAILED"

private val GOOGLE_RECOGNIZERS = setOf(
    "com.google.android.katniss",
    "com.google.android.googlequicksearchbox",
    "com.google.android.tts"
)

/** Which speech engine the TV search mic uses. Stored in preferences. */
internal enum class VoiceEngine(val key: String, val label: String) {
    Auto("auto", "Auto"),
    BuiltIn("builtin", "Built-in (offline)"),
    System("system", "Box voice service"),
    MicBridge("micbridge", "Mic Bridge (Jio voice)");

    companion object {
        fun from(key: String): VoiceEngine = entries.firstOrNull { it.key == key } ?: Auto
    }
}

/**
 * Voice search for TV boxes that often lack a full Google app.
 *
 * Auto mode: with a Google recognizer installed, use it. Without one, try the box's own
 * RecognitionService (e.g. Jio's) once with a short timeout; if it returns nothing, remember
 * that and use the built-in offline Vosk engine from then on. Every failure is shown on screen
 * with the SpeechRecognizer error name; a RECOGNIZE_SPEECH app is the last resort.
 */
private const val MIC_BRIDGE = "dev.dedsec.micbridge"
private const val JIO_VA = "com.android.app.jio.voiceassist"
private const val BRIDGE_TIMEOUT_MS = 25_000L

internal class TvVoiceSearch(private val context: Context) {

    /** Set by the composable on every composition. */
    var onText: (String) -> Unit = {}

    /** Launches the RECOGNIZE_SPEECH activity; returns true when it opened. */
    var launchActivity: (Intent) -> Boolean = { false }

    var engine by mutableStateOf(VoiceEngine.from(Preferences.getString(context, KEY_ENGINE)))
        private set
    var listening by mutableStateOf(false)
        private set
    var builtInActive by mutableStateOf(false)
        private set
    var partial by mutableStateOf("")
        private set
    var status by mutableStateOf("")
        private set
    var isError by mutableStateOf(false)
        private set

    /** 0..1 input level (or download progress), negative when hidden. */
    var level by mutableFloatStateOf(-1f)
        private set

    val busy: Boolean get() = listening || builtInActive

    private val main = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    private var session = 0
    private var candidates: List<ComponentName?> = emptyList()
    private var index = 0
    private var engineLabel = ""
    private var ready = false
    private var heardSomething = false
    private var shortTimeouts = false
    private var systemTried = false
    private var builtInTried = false
    private var rememberSystemResult = false
    private val trail = mutableListOf<String>()

    @Volatile
    private var builtInStop = false

    val speechIntent: Intent
        get() = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            .putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.packageName)
            .putExtra(RecognizerIntent.EXTRA_PROMPT, "Say an app name")

    private fun micBridgeInstalled(): Boolean = runCatching {
        context.packageManager.getPackageInfo(MIC_BRIDGE, 0)
        context.packageManager.getPackageInfo(JIO_VA, 0)
        true
    }.getOrDefault(false)

    /** Starts an activity without waiting for a result; returns true when it opened. */
    var startPlain: (Intent) -> Boolean = { false }

    /** True while the Jio voice screen is up and Mic Bridge may type the words into our field. */
    var awaitingBridge by mutableStateOf(false)
        private set
    private var bridgeStartedAt = 0L

    /**
     * Mic Bridge path: open the Jio voice screen (it owns the remote's mic). Mic Bridge's
     * accessibility service reads what Jio heard and types it into our search field, which
     * the search bar then submits.
     */
    private fun startMicBridge(): Boolean {
        val intents = listOf(
            Intent("com.jio.va.LAUNCHER").setPackage(JIO_VA),
            Intent(Intent.ACTION_ASSIST).setPackage(JIO_VA),
            Intent("com.jio.pod.VOICE_ASSIST").setPackage(JIO_VA)
        ).map { it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
        if (intents.none { startPlain(it) }) {
            trail.add("Jio voice screen did not open")
            return false
        }
        awaitingBridge = true
        bridgeStartedAt = System.currentTimeMillis()
        isError = false
        status = "Speak now on the Jio voice screen. Mic Bridge will type it here."
        main.postDelayed({
            if (awaitingBridge && System.currentTimeMillis() - bridgeStartedAt >= BRIDGE_TIMEOUT_MS) {
                awaitingBridge = false
                status = "Nothing came back from Jio voice. Press the mic to try again."
            }
        }, BRIDGE_TIMEOUT_MS)
        return true
    }

    /** The search bar got text while Mic Bridge was active: it is the spoken query. */
    fun bridgeDelivered() {
        awaitingBridge = false
        status = ""
        isError = false
    }

    fun selectEngine(choice: VoiceEngine) {
        if (busy) reset()
        engine = choice
        context.save(KEY_ENGINE, choice.key)
        // Picking an engine by hand gives the box service a fresh chance in Auto later
        context.save(KEY_SYSTEM_FAILED, "")
        isError = false
        status = when (choice) {
            VoiceEngine.Auto -> "Voice engine: Auto"
            VoiceEngine.BuiltIn -> if (TvVoskEngine.isModelReady(context)) {
                "Voice engine: built-in (offline model ready)"
            } else {
                "Voice engine: built-in (a ~40 MB model downloads on first use)"
            }
            VoiceEngine.System -> "Voice engine: box voice service"
            VoiceEngine.MicBridge -> "Voice engine: Mic Bridge (Jio remote voice)"
        }
    }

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
            c.packageName in GOOGLE_RECOGNIZERS -> 2
            c == systemDefault -> 3
            else -> 4
        }

        val ordered: List<ComponentName?> = installed.sortedBy { rank(it) }
        val available = runCatching { SpeechRecognizer.isRecognitionAvailable(context) }
            .getOrDefault(false)
        Log.i(TAG, "engines=$ordered default=$systemDefault available=$available")
        return if (ordered.isEmpty() && available) listOf(null) else ordered
    }

    fun toggle() {
        when {
            builtInActive -> {
                builtInStop = true
                status = "Recognizing…"
            }
            listening -> {
                status = "Recognizing…"
                runCatching { recognizer?.stopListening() }
            }
        }
    }

    /** Starts recognition with the chosen engine. Call once RECORD_AUDIO is granted. */
    fun begin() {
        reset()
        trail.clear()
        systemTried = false
        builtInTried = false
        rememberSystemResult = false
        candidates = findEngines()
        // Mic Bridge first: on Jio boxes it is the only path that reaches the remote's mic
        if ((engine == VoiceEngine.MicBridge || engine == VoiceEngine.Auto) && micBridgeInstalled()) {
            if (startMicBridge()) return
        }
        startAfterBridge()
    }

    private fun startAfterBridge() {
        val hasGoogle = candidates.any { it != null && it.packageName in GOOGLE_RECOGNIZERS }
        shortTimeouts = !hasGoogle
        val systemFailedBefore = Preferences.getString(context, KEY_SYSTEM_FAILED) == "true"
        val systemFirst = when (engine) {
            VoiceEngine.System -> true
            VoiceEngine.BuiltIn -> false
            VoiceEngine.MicBridge -> candidates.isNotEmpty()
            VoiceEngine.Auto -> hasGoogle || (candidates.isNotEmpty() && !systemFailedBefore)
        }
        rememberSystemResult = engine == VoiceEngine.Auto && !hasGoogle
        if (systemFirst && candidates.isNotEmpty()) startSystem() else startBuiltIn()
    }

    /** RECORD_AUDIO was refused: a voice app may still work, it records on its own. */
    fun permissionDenied() {
        reset()
        trail.clear()
        trail.add("microphone permission denied")
        if (launchActivity(speechIntent)) {
            status = "Opening voice app…"
        } else {
            fail(
                "Microphone permission denied. Allow it in Settings › Apps › Aurora Store › " +
                    "Permissions, then press the mic again."
            )
        }
    }

    fun onActivityResult(text: String?, resultCode: Int) {
        if (!text.isNullOrBlank()) {
            reset()
            onText(text)
            return
        }
        trail.add("voice app returned nothing (result $resultCode)")
        fail(summary("Voice search failed."))
    }

    fun dispose() {
        session++
        builtInStop = true
        main.removeCallbacksAndMessages(null)
        destroyRecognizer()
    }

    private fun reset() {
        session++
        builtInStop = true
        main.removeCallbacksAndMessages(null)
        destroyRecognizer()
        listening = false
        builtInActive = false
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

    // ---- System RecognitionService chain ----

    private fun startSystem() {
        systemTried = true
        index = 0
        startEngine()
    }

    private fun startEngine() {
        destroyRecognizer()
        main.removeCallbacksAndMessages(null)
        if (index >= candidates.size) {
            systemExhausted()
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
        val readyMs = if (shortTimeouts) 4_000L else 6_000L
        val stopMs = if (shortTimeouts) 7_000L else 15_000L
        val giveUpMs = if (shortTimeouts) 10_000L else 22_000L
        main.postDelayed({
            if (token == session && !ready) nextEngine("no response in ${readyMs / 1000}s")
        }, readyMs)
        main.postDelayed({
            if (token == session && listening) runCatching { recognizer?.stopListening() }
        }, stopMs)
        main.postDelayed({
            if (token == session && listening) {
                if (heardSomething && !shortTimeouts) {
                    fail(summary("Timed out waiting for $engineLabel."))
                } else {
                    nextEngine("returned nothing in ${giveUpMs / 1000}s")
                }
            }
        }, giveUpMs)
    }

    private fun nextEngine(reason: String) {
        Log.w(TAG, "$engineLabel: $reason")
        trail.add("$engineLabel: $reason")
        index++
        if (index < candidates.size) startEngine() else systemExhausted()
    }

    private fun systemExhausted() {
        session++
        main.removeCallbacksAndMessages(null)
        destroyRecognizer()
        listening = false
        partial = ""
        level = -1f
        if (rememberSystemResult) context.save(KEY_SYSTEM_FAILED, "true")
        if (!builtInTried && hasMicPermission()) {
            startBuiltIn("Box voice service gave no text. Switching to the built-in recognizer…")
        } else {
            fallbackToActivity()
        }
    }

    private fun systemSucceeded(text: String) {
        if (rememberSystemResult) context.save(KEY_SYSTEM_FAILED, "")
        reset()
        onText(text)
    }

    // ---- Built-in offline engine ----

    private fun startBuiltIn(intro: String? = null) {
        builtInTried = true
        session++
        main.removeCallbacksAndMessages(null)
        destroyRecognizer()
        val token = session
        builtInStop = false
        listening = false
        builtInActive = true
        isError = false
        partial = ""
        level = 0f
        status = intro ?: "Starting built-in recognizer…"
        val appContext = context.applicationContext
        val callback = object : TvVoskEngine.Callback {
            override fun onStatus(text: String) {
                main.post { if (token == session) status = text }
            }

            override fun onLevel(level: Float) {
                main.post { if (token == session) this@TvVoiceSearch.level = level }
            }

            override fun onPartial(text: String) {
                main.post { if (token == session) partial = text }
            }
        }
        Thread({
            val stopped = { builtInStop || token != session }
            val modelError = TvVoskEngine.ensureModel(appContext, stopped, callback)
            if (modelError != null) {
                main.post { if (token == session) builtInFailed(modelError) }
            } else {
                main.post { if (token == session) level = 0f }
                val result = TvVoskEngine.listen(appContext, stopped, callback)
                main.post { if (token == session) builtInFinished(result) }
            }
        }, "tv-voice-builtin").start()
    }

    private fun builtInFinished(result: Result<String>) {
        val text = result.getOrNull()
        when {
            text == null -> builtInFailed(result.exceptionOrNull()?.message ?: "unknown error")
            text.isBlank() -> fail("Didn't catch that (built-in). Press the mic and say an app name.")
            else -> {
                reset()
                onText(text)
            }
        }
    }

    private fun builtInFailed(reason: String) {
        Log.w(TAG, "built-in: $reason")
        trail.add("built-in: $reason")
        session++
        builtInStop = true
        builtInActive = false
        partial = ""
        level = -1f
        if (!systemTried && candidates.isNotEmpty()) {
            shortTimeouts = true
            startSystem()
        } else {
            fallbackToActivity()
        }
    }

    private fun fallbackToActivity() {
        session++
        main.removeCallbacksAndMessages(null)
        destroyRecognizer()
        listening = false
        builtInActive = false
        partial = ""
        level = -1f
        if (launchActivity(speechIntent)) {
            isError = false
            status = "Opening voice app…"
        } else {
            trail.add("no RECOGNIZE_SPEECH app")
            fail(summary("Voice search failed."))
        }
    }

    private fun fail(message: String) {
        session++
        builtInStop = true
        main.removeCallbacksAndMessages(null)
        destroyRecognizer()
        listening = false
        builtInActive = false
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
                if (heardSomething && !shortTimeouts) {
                    fail("Didn't catch that (empty result from $engineLabel). Press the mic to try again.")
                } else {
                    nextEngine("empty result")
                }
            } else {
                systemSucceeded(text)
            }
        }

        override fun onError(error: Int) {
            if (!live()) return
            val name = speechErrorName(error)
            val noSpeech = error == SpeechRecognizer.ERROR_NO_MATCH ||
                error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT
            if (noSpeech && heardSomething && !shortTimeouts) {
                fail("Didn't catch that ($name from $engineLabel). Press the mic to try again.")
            } else {
                nextEngine(name)
            }
        }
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
