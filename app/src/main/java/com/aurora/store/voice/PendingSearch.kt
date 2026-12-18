/*
 * SPDX-FileCopyrightText: 2026 Aurora OSS
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.aurora.store.voice

/** A store search asked for by voice ("install VLC"); the search screen runs it once it opens. */
object PendingSearch {
    @Volatile
    private var query: String? = null

    fun set(value: String) {
        query = value
    }

    fun take(): String? = query.also { query = null }
}
