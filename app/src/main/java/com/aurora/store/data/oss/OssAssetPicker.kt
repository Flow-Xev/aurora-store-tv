/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.aurora.store.data.oss

import android.os.Build

/**
 * Chooses the APK of a release that fits this device. Order: a build for the device's primary
 * ABI, then a universal / ABI-less build, then a build for a secondary ABI the device can still
 * run (armeabi-v7a on a 64-bit box). Builds for ABIs the device can't run are never offered.
 * TV-named variants win ties; debug, store-flavoured and root builds lose.
 */
object OssAssetPicker {

    private val ARM64 = Regex("(arm64|aarch64|armv8|arm-v8)", RegexOption.IGNORE_CASE)
    private val X86_64 = Regex("(x86[-_]?64|x64|amd64)", RegexOption.IGNORE_CASE)
    private val X86 = Regex("(x86|i686|i386)", RegexOption.IGNORE_CASE)
    private val ARMV7 = Regex(
        "(armeabi|armv7|arm32|arm-v7|armhf|(^|[-_.])arm([-_.]|$))",
        RegexOption.IGNORE_CASE
    )
    private val UNIVERSAL = Regex("(universal|noarch|all[-_]?abi|fat)", RegexOption.IGNORE_CASE)
    private val TV = Regex(
        "(androidtv|android[-_]tv|leanback|(^|[-_.])a?tv([-_.]|$))",
        RegexOption.IGNORE_CASE
    )
    private val STORE_FLAVOUR = Regex(
        "(fdroid|izzy|google[-_]?play|playstore|huawei|amazon)",
        RegexOption.IGNORE_CASE
    )

    private val deviceAbis: List<String> by lazy { Build.SUPPORTED_ABIS.toList() }

    /** Rank of [abi] on this device: 0 = primary, higher = less preferred, null = can't run. */
    private fun abiRank(abi: String): Int? = deviceAbis.indexOf(abi).takeIf { it >= 0 }

    /** Android ABI an asset name targets, "" for universal / unknown, null for non-APKs. */
    private fun abiOfName(lower: String): String = when {
        UNIVERSAL.containsMatchIn(lower) -> ""
        ARM64.containsMatchIn(lower) -> "arm64-v8a"
        X86_64.containsMatchIn(lower) -> "x86_64"
        ARMV7.containsMatchIn(lower) -> "armeabi-v7a"
        X86.containsMatchIn(lower) -> "x86"
        else -> ""
    }

    private fun baseScore(abi: String): Int? {
        if (abi.isBlank() || abi == "any" || abi == "universal") return 80
        val rank = abiRank(abi) ?: return null
        return if (rank == 0) 100 else 60 - rank * 5
    }

    /** Score of an asset, or null if it cannot run here. */
    fun score(name: String, knownAbi: String? = null): Int? {
        val lower = name.lowercase()
        if (!lower.endsWith(".apk")) return null
        var score = baseScore(knownAbi ?: abiOfName(lower)) ?: return null
        if (TV.containsMatchIn(lower)) score += 30
        if ("debug" in lower) score -= 40
        if (STORE_FLAVOUR.containsMatchIn(lower)) score -= 20
        if ("root" in lower.replace("nonroot", "").replace("no-root", "")) score -= 15
        if ("legacy" in lower) score -= 5
        return score
    }

    fun isCompatible(asset: OssAsset): Boolean = score(asset.name, asset.abi) != null

    /** APKs of [release] that can run here, best first. */
    fun compatible(release: OssRelease, include: String = ""): List<OssAsset> {
        var apks = release.apks
        if (include.isNotBlank()) {
            val regex = runCatching { Regex(include, RegexOption.IGNORE_CASE) }.getOrNull()
            // A hint that matches nothing must never hide every file
            val filtered = regex?.let { r -> apks.filter { r.containsMatchIn(it.name) } }
            if (!filtered.isNullOrEmpty()) apks = filtered
        }
        return apks.mapNotNull { asset -> score(asset.name, asset.abi)?.let { it to asset } }
            .sortedWith(compareByDescending<Pair<Int, OssAsset>> { it.first }.thenBy { it.second.size })
            .map { it.second }
    }

    fun pick(release: OssRelease, include: String = ""): OssAsset? =
        compatible(release, include).firstOrNull()
}

/** Version helpers: tags such as `v1.2.3`, `32.97s` or `release-2.0` against versionName. */
object OssVersion {
    private val LEADING_NUMBERS = Regex("\\d+(\\.\\d+)*")

    fun normalize(tag: String): String = tag.trim()
        .removePrefix("release-").removePrefix("release_")
        .removePrefix("version").removePrefix("Version")
        .trimStart('v', 'V', '-', '_', ' ')

    private fun numbers(version: String): List<Int>? =
        LEADING_NUMBERS.find(normalize(version))?.value
            ?.split('.')?.map { it.toIntOrNull() ?: 0 }

    /**
     * Whether [latest] is newer than [installed]. Unknown formats never count as an update, so
     * a nightly or oddly named tag can't nag forever.
     */
    fun isNewer(latest: String, installed: String): Boolean {
        val a = numbers(latest) ?: return false
        val b = numbers(installed) ?: return false
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrElse(i) { 0 }
            val y = b.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return false
    }
}
