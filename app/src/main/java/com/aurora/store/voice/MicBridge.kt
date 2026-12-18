/*
 * SPDX-FileCopyrightText: 2026 Aurora OSS
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.aurora.store.voice

import android.content.Context
import android.content.Intent

/**
 * Voice on Jio set-top boxes. The remote's mic belongs to Jio's voice screen; the Mic Bridge
 * app (dev.dedsec.micbridge, accessibility service) reads what Jio heard and types it into
 * the text field of the app in front. So "listening" = opening Jio's voice screen over us,
 * and the words arrive as text typed into our focused field.
 */
object MicBridge {
    const val PACKAGE = "dev.dedsec.micbridge"
    const val JIO_VOICE = "com.android.app.jio.voiceassist"
    private const val ACTION_TYPE = "dev.dedsec.micbridge.TEST"

    private fun installed(context: Context, pkg: String) =
        runCatching { context.packageManager.getPackageInfo(pkg, 0); true }.getOrDefault(false)

    fun isReady(context: Context) = installed(context, PACKAGE) && installed(context, JIO_VOICE)

    fun missing(context: Context): String? = when {
        !installed(context, JIO_VOICE) -> "Jio voice assistant is not on this box."
        !installed(context, PACKAGE) -> "Install Mic Bridge and turn on its accessibility service."
        else -> null
    }

    /** Opens Jio's voice screen; returns true when it opened. */
    fun listen(context: Context): Boolean = listOf(
        Intent("com.jio.va.LAUNCHER"),
        Intent(Intent.ACTION_ASSIST),
        Intent("com.jio.pod.VOICE_ASSIST")
    ).any { intent ->
        runCatching {
            context.startActivity(
                intent.setPackage(JIO_VOICE).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }.isSuccess
    }

    /**
     * Asks Mic Bridge to type [query] into [targetPackage]'s search field once that app is in
     * front (it opens the app's search box itself when needed).
     */
    fun typeInto(context: Context, targetPackage: String, query: String) {
        context.sendBroadcast(
            Intent(ACTION_TYPE)
                .setPackage(PACKAGE)
                .putExtra("target", targetPackage)
                .putExtra("query", query)
        )
    }
}
