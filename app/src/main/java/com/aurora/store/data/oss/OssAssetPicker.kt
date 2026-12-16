/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.aurora.store.data.oss

import android.os.Build

/**
 * Chooses the APK of a release that fits this device: the device's own ABI first
 * (armeabi-v7a on the Jio box), then universal / ABI-less builds. Builds only for other ABIs
 * (arm64-only, x86) are never offered on a 32-bit box. TV-named variants win ties.
 */
object OssAssetPicker {

    private val ARM64 = Regex("(arm64|aarch64|armv8|arm-v8)", RegexOption.IGNORE_CASE)
    private val X86 = Regex("(x86|x64|amd64|i686)", RegexOption.IGNORE_CASE)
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
    private val supportsArm64 get() = deviceAbis.any { it.startsWith("arm64") }
    private val supportsArm32 get() = deviceAbis.any { it.startsWith("armeabi") }
    private val supportsX86 get() = deviceAbis.any { it.startsWith("x86") }

    /** Score of an asset name, or null if it cannot run here. */
    fun score(name: String): Int? {
        val lower = name.lowercase()
        if (!lower.endsWith(".apk")) return null
        val isV7 = ARMV7.containsMatchIn(lower) && !ARM64.containsMatchIn(lower)
        val isArm64 = ARM64.containsMatchIn(lower)
        val isX86 = X86.containsMatchIn(lower)
        val isUniversal = UNIVERSAL.containsMatchIn(lower)

        var score = when {
            isV7 -> if (supportsArm32) 100 else return null
            isUniversal -> 60
            isArm64 -> if (supportsArm64) 90 else return null
            isX86 -> if (supportsX86) 90 else return null
            else -> 50 // no ABI in the name: usually a universal build
        }
        if (isUniversal && (isArm64 || isX86) && !isV7) score = 40
        if (TV.containsMatchIn(lower)) score += 30
        if ("debug" in lower) score -= 40
        if (STORE_FLAVOUR.containsMatchIn(lower)) score -= 20
        if ("root" in lower.replace("nonroot", "").replace("no-root", "")) score -= 15
        if ("legacy" in lower) score -= 5
        return score
    }

    /** APKs of [release] that can run here, best first. */
    fun compatible(release: OssRelease, include: String = ""): List<OssAsset> {
        var apks = release.apks
        if (include.isNotBlank()) {
            val regex = runCatching { Regex(include, RegexOption.IGNORE_CASE) }.getOrNull()
            // A hint that matches nothing must never hide every file
            val filtered = regex?.let { r -> apks.filter { r.containsMatchIn(it.name) } }
            if (!filtered.isNullOrEmpty()) apks = filtered
        }
        return apks.mapNotNull { asset -> score(asset.name)?.let { it to asset } }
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
