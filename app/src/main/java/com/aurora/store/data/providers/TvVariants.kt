/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.aurora.store.data.providers

/**
 * Apps that ship a separate build for Android TV under another package name.
 * On TV, Aurora selects the TV build by default and keeps the phone build one tap away.
 */
object TvVariants {
    private val phoneToTv = mapOf(
        "com.google.android.youtube" to "com.google.android.youtube.tv",
        "com.google.android.apps.youtube.kids" to "com.google.android.youtube.tvkids",
        "com.google.android.apps.youtube.music" to "com.google.android.youtube.tvmusic",
        "com.netflix.mediaclient" to "com.netflix.ninja",
        "com.amazon.avod.thirdpartyclient" to "com.amazon.amazonvideo.livingroom",
        "com.spotify.music" to "com.spotify.tv.android",
        "com.instagram.android" to "com.instagram.airwave",
        "com.mxtech.videoplayer.ad" to "com.mxtech.videoplayer.television"
    )
    private val tvToPhone = phoneToTv.entries.associate { (k, v) -> v to k }

    fun tvOf(packageName: String): String? = phoneToTv[packageName]
    fun phoneOf(packageName: String): String? = tvToPhone[packageName]
    fun isTvBuild(packageName: String): Boolean = packageName in tvToPhone
}
