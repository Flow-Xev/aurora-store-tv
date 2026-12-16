/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.aurora.store.data.oss

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.os.Build
import androidx.compose.runtime.mutableStateMapOf
import java.security.MessageDigest

/** Small badge shown on list items that have an open-source source. */
enum class OssBadge { OPEN_SOURCE, GITHUB, GITLAB }

/**
 * Which packages (or pseudo keys) have an open-source source, so list items anywhere in the app
 * can show a badge without each screen wiring in the repository. Backed by snapshot state, so
 * items recompose once the catalog is loaded.
 */
object OssIndex {
    private val badges = mutableStateMapOf<String, OssBadge>()

    fun mark(key: String, badge: OssBadge) {
        if (key.isBlank()) return
        // A known package keeps its "Open source" badge; pseudo keys keep their host badge
        if (badges[key] == OssBadge.OPEN_SOURCE && badge != OssBadge.OPEN_SOURCE) return
        badges[key] = badge
    }

    fun badge(key: String): OssBadge? = badges[key]

    fun isPseudoKey(key: String): Boolean =
        OssSource.entries.any { key.startsWith(it.keyPrefix) }
}

/** SHA-256 of signing certificates, for installed apps and downloaded APKs. */
object OssSignatures {

    private fun hash(signature: Signature): String =
        MessageDigest.getInstance("SHA-256").digest(signature.toByteArray())
            .joinToString("") { "%02x".format(it) }

    @Suppress("DEPRECATION")
    private fun signers(info: PackageInfo?): List<String> {
        if (info == null) return emptyList()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val signingInfo = info.signingInfo ?: return emptyList()
            val list = if (signingInfo.hasMultipleSigners()) {
                signingInfo.apkContentsSigners
            } else {
                signingInfo.signingCertificateHistory
            }
            list?.map { hash(it) }.orEmpty()
        } else {
            info.signatures?.map { hash(it) }.orEmpty()
        }
    }

    @Suppress("DEPRECATION")
    private val flags: Int
        get() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            PackageManager.GET_SIGNATURES
        }

    fun installed(context: Context, packageName: String): List<String> = runCatching {
        signers(context.packageManager.getPackageInfo(packageName, flags))
    }.getOrDefault(emptyList())

    fun archive(context: Context, path: String): Pair<PackageInfo?, List<String>> = runCatching {
        val info = context.packageManager.getPackageArchiveInfo(path, flags)
        info to signers(info)
    }.getOrDefault(null to emptyList())
}

/** Text helpers for READMEs and release notes. */
object OssText {

    fun compact(count: Int): String = when {
        count >= 1_000_000 -> String.format(java.util.Locale.US, "%.1fM", count / 1_000_000f)
        count >= 10_000 -> "${count / 1000}k"
        count >= 1000 -> String.format(java.util.Locale.US, "%.1fk", count / 1000f)
        else -> count.toString()
    }

    /** Markdown to readable plain text: no images, links reduced to their text, light lists. */
    fun plain(markdown: String): String = markdown
        .replace(Regex("<!--.*?-->", RegexOption.DOT_MATCHES_ALL), "")
        .replace(Regex("!\\[[^\\]]*]\\([^)]*\\)"), "")
        .replace(Regex("<img[^>]*>", RegexOption.IGNORE_CASE), "")
        .replace(Regex("<br\\s*/?>", RegexOption.IGNORE_CASE), "\n")
        .replace(Regex("</?(p|div|details|summary|picture|source|a|b|i|strong|em|h\\d|sup|sub|span|center|kbd|code)[^>]*>", RegexOption.IGNORE_CASE), "")
        .replace(Regex("\\[([^\\]]+)]\\([^)]*\\)"), "$1")
        .replace(Regex("(?m)^#{1,6}\\s*"), "")
        .replace(Regex("(?m)^\\s*[-*+]\\s+"), "• ")
        .replace(Regex("\\*\\*|__|`"), "")
        .replace(Regex("(?m)^\\s*>\\s?"), "")
        .replace(Regex("(?m)^\\|.*\\|\\s*$"), "")
        .replace(Regex("(?m)^-{3,}\\s*$"), "")
        .replace(Regex("\n{3,}"), "\n\n")
        .trim()

    /** First meaningful paragraphs of a README. */
    fun excerpt(markdown: String, maxChars: Int = 700): String {
        val text = plain(markdown)
        val paragraphs = text.split(Regex("\n\\s*\n"))
            .map { it.trim() }
            .filter { it.length > 40 && !it.startsWith("http") }
        val joined = paragraphs.take(3).joinToString("\n\n")
        return if (joined.length > maxChars) joined.take(maxChars).substringBeforeLast(' ') + "…" else joined
    }

    /** ISO-8601 instant to a short local date, or the input when it can't be parsed. */
    fun date(iso: String): String {
        if (iso.isBlank()) return ""
        return runCatching {
            val parser = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", java.util.Locale.US)
            parser.timeZone = java.util.TimeZone.getTimeZone("UTC")
            val parsed = parser.parse(iso.take(19)) ?: return iso.take(10)
            java.text.DateFormat.getDateInstance(java.text.DateFormat.MEDIUM).format(parsed)
        }.getOrDefault(iso.take(10))
    }
}
