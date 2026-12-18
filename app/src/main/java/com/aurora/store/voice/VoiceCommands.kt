/*
 * SPDX-FileCopyrightText: 2026 Aurora OSS
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.aurora.store.voice

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.KeyEvent
import com.aurora.store.ComposeActivity
import com.aurora.store.compose.navigation.Screen
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Turns a spoken sentence into an action on the box: open apps, search inside apps (Mic
 * Bridge types the query), YouTube, settings pages, volume, media keys, Aurora installs.
 */
object VoiceCommands {

    /** What a command did. [leftApp] is true when another app now sits in front. */
    data class Outcome(val reply: String, val leftApp: Boolean)

    data class Launchable(val label: String, val packageName: String, val component: ComponentName)

    private val YOUTUBE = listOf(
        "com.google.android.youtube.tv",
        "com.google.android.youtube.tv.morphe",
        "com.google.android.youtube.googletv",
        "com.google.android.youtube"
    )

    private val FILLER = Regex(
        "^(hey jio|ok jio|hello jio|hey aurora|aurora|please|can you|could you|i want to|i wanna|" +
            "let's|lets)\\s+"
    )

    private val SETTINGS = mapOf(
        "wifi" to Settings.ACTION_WIFI_SETTINGS,
        "wi-fi" to Settings.ACTION_WIFI_SETTINGS,
        "internet" to Settings.ACTION_WIFI_SETTINGS,
        "network" to Settings.ACTION_WIFI_SETTINGS,
        "bluetooth" to Settings.ACTION_BLUETOOTH_SETTINGS,
        "display" to Settings.ACTION_DISPLAY_SETTINGS,
        "sound" to Settings.ACTION_SOUND_SETTINGS,
        "date" to Settings.ACTION_DATE_SETTINGS,
        "language" to Settings.ACTION_LOCALE_SETTINGS,
        "keyboard" to Settings.ACTION_INPUT_METHOD_SETTINGS,
        "storage" to Settings.ACTION_INTERNAL_STORAGE_SETTINGS,
        "apps" to Settings.ACTION_APPLICATION_SETTINGS,
        "accessibility" to Settings.ACTION_ACCESSIBILITY_SETTINGS
    )

    val EXAMPLES = listOf(
        "Open YouTube",
        "Play Arijit Singh songs",
        "Search cricket highlights on YouTube",
        "Search Pushpa in Hotstar",
        "Install VLC",
        "Volume up / Mute / Set volume to 8",
        "Pause / Next",
        "Open Wi-Fi settings",
        "Go home"
    )

    /**
     * Runs [spoken]. Returns null when it is not a command (the caller may treat it as a
     * search). With [allowSearchInAurora] false, "install X" still works but plain unknown
     * phrases return null instead of an apology.
     */
    fun run(context: Context, spoken: String, allowSearchInAurora: Boolean = true): Outcome? {
        var text = spoken.trim().lowercase(Locale.ROOT).trimEnd('.', '!', '?')
        repeat(3) { text = text.replace(FILLER, "") }
        if (text.isBlank()) return null

        // Navigation and system
        when (text) {
            "home", "go home", "go to home", "home screen" -> return home(context)
            "settings", "open settings", "go to settings" ->
                return open(context, Intent(Settings.ACTION_SETTINGS), "Opening Settings")
            "volume up", "increase volume", "louder", "turn up the volume", "turn it up" ->
                return volume(context, AudioManager.ADJUST_RAISE, times = 2, "Volume up")
            "volume down", "decrease volume", "lower volume", "turn down the volume", "turn it down" ->
                return volume(context, AudioManager.ADJUST_LOWER, times = 2, "Volume down")
            "mute", "mute volume", "silence" -> return volume(context, AudioManager.ADJUST_MUTE, 1, "Muted")
            "unmute", "unmute volume", "sound on" ->
                return volume(context, AudioManager.ADJUST_UNMUTE, 1, "Sound on")
            "pause", "stop", "pause it" -> return media(context, KeyEvent.KEYCODE_MEDIA_PAUSE, "Paused")
            "resume", "continue", "play it", "play" -> return media(context, KeyEvent.KEYCODE_MEDIA_PLAY, "Playing")
            "next", "next song", "next video", "skip" -> return media(context, KeyEvent.KEYCODE_MEDIA_NEXT, "Next")
            "previous", "previous song", "previous video", "go back a song" ->
                return media(context, KeyEvent.KEYCODE_MEDIA_PREVIOUS, "Previous")
            "what time is it", "time", "what's the time", "whats the time" ->
                return Outcome("It's " + SimpleDateFormat("h:mm a", Locale.getDefault()).format(Date()), false)
            "updates", "update apps", "update all apps", "check updates", "check for updates" ->
                return open(
                    context,
                    Intent(context, ComposeActivity::class.java),
                    "Opening Aurora Store"
                )
        }

        Regex("^(?:set )?volume (?:to )?(\\d{1,3})$").find(text)?.let {
            return setVolume(context, it.groupValues[1].toInt())
        }

        // "<x> settings" / "open <x> settings"
        Regex("^(?:open |go to |show )?(.+?) settings$").find(text)?.let { m ->
            SETTINGS[m.groupValues[1].trim()]?.let { action ->
                return open(context, Intent(action), "Opening ${m.groupValues[1]} settings")
            }
        }

        // Install from Aurora
        Regex("^(?:install|download|get) (?:the )?(.+?)(?: app)?$").find(text)?.let { m ->
            return auroraSearch(context, m.groupValues[1])
        }

        // "search X on|in APP", "play X on APP", "X on youtube"
        Regex("^(?:search(?: for)?|find|look up|play|watch|show me|show)? ?(.+?) (?:on|in) (.+)$")
            .find(text)?.let { m ->
                val query = m.groupValues[1].trim()
                val where = m.groupValues[2].trim().removeSuffix(" app")
                if (query.isNotEmpty()) searchIn(context, where, query)?.let { return it }
            }

        // "play X" / "watch X" → YouTube
        Regex("^(?:play|watch|youtube) (.+)$").find(text)?.let { m ->
            return youtube(context, m.groupValues[1])
        }

        // "open X"
        Regex("^(?:open|launch|start|run|go to|show) (?:the )?(.+?)(?: app)?$").find(text)?.let { m ->
            val name = m.groupValues[1]
            SETTINGS[name]?.let { return open(context, Intent(it), "Opening $name settings") }
            val app = findApp(context, name)
                ?: return Outcome("I couldn't find an app called \"$name\".", false)
            return launch(context, app)
        }

        // "search X" → Aurora store search only from the assistant
        Regex("^(?:search(?: for)?|find|look up) (.+)$").find(text)?.let { m ->
            return if (allowSearchInAurora) youtube(context, m.groupValues[1]) else null
        }

        // A bare app name
        findApp(context, text, strict = true)?.let { return launch(context, it) }

        return if (allowSearchInAurora) {
            Outcome("Sorry, I didn't get \"$spoken\". Try \"Open YouTube\" or \"Play lofi songs\".", false)
        } else {
            null
        }
    }

    // ---- Apps ----

    fun launchableApps(context: Context): List<Launchable> {
        val pm = context.packageManager
        val categories = listOf(Intent.CATEGORY_LEANBACK_LAUNCHER, Intent.CATEGORY_LAUNCHER)
        return categories.flatMap { category ->
            pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(category), 0)
        }.map {
            Launchable(
                label = it.loadLabel(pm).toString(),
                packageName = it.activityInfo.packageName,
                component = ComponentName(it.activityInfo.packageName, it.activityInfo.name)
            )
        }.distinctBy { it.packageName }
    }

    private fun norm(s: String) = s.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9]"), "")

    fun findApp(context: Context, spokenName: String, strict: Boolean = false): Launchable? {
        val want = norm(spokenName)
        if (want.length < 2) return null
        val apps = launchableApps(context)
        if (want == "youtube") {
            apps.firstOrNull { it.packageName in YOUTUBE }?.let { return it }
        }
        fun score(app: Launchable): Int {
            val label = norm(app.label)
            val pkg = app.packageName.lowercase(Locale.ROOT)
            return when {
                label == want -> 100
                label.startsWith(want) || want.startsWith(label) && label.length >= 3 -> 80
                label.contains(want) -> 70
                strict -> 0
                pkg.contains(want) -> 60
                distance(label, want) <= maxOf(1, want.length / 4) -> 50
                else -> 0
            }
        }
        return apps.map { it to score(it) }.filter { it.second > 0 }.maxByOrNull { it.second }?.first
    }

    private fun distance(a: String, b: String): Int {
        val dp = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            var prev = dp[0]
            dp[0] = i
            for (j in 1..b.length) {
                val tmp = dp[j]
                dp[j] = minOf(dp[j] + 1, dp[j - 1] + 1, prev + if (a[i - 1] == b[j - 1]) 0 else 1)
                prev = tmp
            }
        }
        return dp[b.length]
    }

    private fun launch(context: Context, app: Launchable): Outcome {
        val intent = Intent(Intent.ACTION_MAIN).setComponent(app.component)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        return open(context, intent, "Opening ${app.label}")
    }

    private fun searchIn(context: Context, where: String, query: String): Outcome? {
        if (norm(where) in setOf("youtube", "yt")) return youtube(context, query)
        if (norm(where) in setOf("aurora", "aurorastore", "store", "playstore", "googleplay")) {
            return auroraSearch(context, query)
        }
        val app = findApp(context, where) ?: return null
        val opened = launch(context, app)
        if (!opened.leftApp) return opened
        // Mic Bridge waits for the app to come to front, opens its search and types
        Handler(Looper.getMainLooper()).postDelayed(
            { MicBridge.typeInto(context, app.packageName, query) },
            1500
        )
        return Outcome("Searching \"$query\" in ${app.label}", true)
    }

    private fun youtube(context: Context, query: String): Outcome {
        val pm = context.packageManager
        val pkg = YOUTUBE.firstOrNull { p -> runCatching { pm.getPackageInfo(p, 0) }.isSuccess }
        val uri = Uri.parse("https://www.youtube.com/results?search_query=" + Uri.encode(query))
        val intent = Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (pkg != null) intent.setPackage(pkg)
        return open(context, intent, "Searching YouTube for \"$query\"")
    }

    private fun auroraSearch(context: Context, query: String): Outcome {
        PendingSearch.set(query)
        val intent = Intent(context, ComposeActivity::class.java)
            .putExtra(Screen.PARCEL_KEY, Screen.Search)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        return open(context, intent, "Finding \"$query\" in Aurora Store")
    }

    private fun home(context: Context): Outcome = open(
        context,
        Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME),
        "Going home"
    )

    private fun open(context: Context, intent: Intent, reply: String): Outcome {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return if (runCatching { context.startActivity(intent) }.isSuccess) {
            Outcome(reply, true)
        } else {
            Outcome("That isn't available on this box.", false)
        }
    }

    // ---- Sound and media ----

    private fun audio(context: Context) = context.getSystemService(AudioManager::class.java)

    private fun volume(context: Context, direction: Int, times: Int, reply: String): Outcome {
        val am = audio(context)
        repeat(times) {
            am.adjustStreamVolume(AudioManager.STREAM_MUSIC, direction, AudioManager.FLAG_SHOW_UI)
        }
        return Outcome(reply, false)
    }

    private fun setVolume(context: Context, level: Int): Outcome {
        val am = audio(context)
        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        // "volume 8" on a 0-15 scale, or a percentage when above the max
        val target = if (level <= max) level else (level.coerceAtMost(100) * max / 100)
        am.setStreamVolume(AudioManager.STREAM_MUSIC, target, AudioManager.FLAG_SHOW_UI)
        return Outcome("Volume $target of $max", false)
    }

    private fun media(context: Context, keyCode: Int, reply: String): Outcome {
        val am = audio(context)
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
        return Outcome(reply, false)
    }
}
