/*
 * SPDX-FileCopyrightText: 2026 Aurora OSS
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.aurora.store.compose.ui.search

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.aurora.store.voice.MicBridge

private const val BRIDGE_TIMEOUT_MS = 25_000L

/**
 * TV search voice, Mic Bridge only: the mic opens Jio's voice screen, Mic Bridge types the
 * words into the search field and the search bar submits them.
 */
internal class TvVoiceSearch(private val context: Context) {

    var awaitingBridge by mutableStateOf(false)
        private set
    var status by mutableStateOf("")
        private set
    var isError by mutableStateOf(false)
        private set

    val busy: Boolean get() = awaitingBridge

    private val main = Handler(Looper.getMainLooper())
    private var startedAt = 0L

    fun begin() {
        main.removeCallbacksAndMessages(null)
        MicBridge.missing(context)?.let { return fail(it) }
        if (!MicBridge.listen(context)) return fail("Jio voice screen did not open.")
        awaitingBridge = true
        isError = false
        startedAt = System.currentTimeMillis()
        status = "Speak on the Jio voice screen…"
        main.postDelayed({
            if (awaitingBridge && System.currentTimeMillis() - startedAt >= BRIDGE_TIMEOUT_MS) {
                awaitingBridge = false
                fail("Didn't catch that. Press the mic to try again.")
            }
        }, BRIDGE_TIMEOUT_MS)
    }

    fun cancel() {
        main.removeCallbacksAndMessages(null)
        awaitingBridge = false
        status = ""
        isError = false
    }

    /** The search bar got text while Mic Bridge was active: it is the spoken query. */
    fun bridgeDelivered() = cancel()

    fun dispose() = main.removeCallbacksAndMessages(null)

    private fun fail(message: String) {
        awaitingBridge = false
        isError = true
        status = message
    }
}
