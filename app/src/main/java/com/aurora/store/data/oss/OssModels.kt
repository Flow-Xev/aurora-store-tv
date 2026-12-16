/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.aurora.store.data.oss

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Where an open-source app's releases live. */
@Serializable
enum class OssSource {
    GITHUB,
    GITLAB;

    val label: String
        get() = when (this) {
            GITHUB -> "GitHub"
            GITLAB -> "GitLab"
        }

    /** Prefix of the pseudo package key used while the real package name is still unknown. */
    val keyPrefix: String
        get() = when (this) {
            GITHUB -> "github:"
            GITLAB -> "gitlab:"
        }
}

/** Rows of the bundled open-source catalog, in the order they are shown. */
enum class OssCategory(val id: String) {
    VIDEO("video"),
    PLAYERS("players"),
    GAMES("games"),
    UTILITIES("utilities"),
    TOOLS("tools");

    companion object {
        fun of(id: String): OssCategory? = entries.firstOrNull { it.id == id }
    }
}

/** One entry of the curated catalog bundled as `assets/oss_catalog.json`. */
@Serializable
data class OssCatalogEntry(
    val name: String,
    val packageName: String,
    val source: OssSource = OssSource.GITHUB,
    val repo: String,
    val category: String = "",
    val description: String = "",
    val icon: String = "",
    /** Regex an APK asset name should match when a repo ships several apps or flavours. */
    val assetInclude: String = ""
)

@Serializable
data class OssCatalog(val version: Int = 1, val apps: List<OssCatalogEntry> = emptyList())

/** A repo the user added by URL (Obtainium style). */
@Serializable
data class OssTrackedRepo(
    val source: OssSource,
    val repo: String,
    val packageName: String = "",
    val name: String = ""
)

/** Written when Aurora installs an app from GitHub/GitLab, to know where the copy came from. */
@Serializable
data class OssInstallRecord(
    val packageName: String,
    val source: OssSource,
    val repo: String,
    val signers: List<String> = emptyList(),
    val tag: String = ""
)

/** A reference to an open-source app: where it lives and (if known) its package name. */
data class OssRef(
    val source: OssSource,
    val repo: String,
    val packageName: String?,
    val name: String,
    val description: String = "",
    val icon: String = "",
    val category: OssCategory? = null,
    val assetInclude: String = "",
    val inCatalog: Boolean = false,
    val stars: Int = 0,
    val room: String = ""
) {
    /** Package name when known, else a stable pseudo key such as `github:owner/repo`. */
    val key: String get() = packageName ?: pseudoKey

    val pseudoKey: String get() = source.keyPrefix + repo

    val webUrl: String
        get() = when (source) {
            OssSource.GITHUB -> "https://github.com/$repo"
            OssSource.GITLAB -> "https://gitlab.com/$repo"
        }

    val owner: String get() = repo.substringBeforeLast('/')

    /** Owner avatar served by GitHub without using the API quota. */
    val fallbackIcon: String
        get() = when (source) {
            OssSource.GITHUB -> "https://github.com/${repo.substringBefore('/')}.png?size=200"
            OssSource.GITLAB -> ""
        }
}

data class OssAsset(
    val name: String,
    val url: String,
    val size: Long,
    val sha256: String?,
    /** ABI read from the APK itself (Open Shelf catalog): "any"/"universal" or an Android ABI. */
    val abi: String? = null
)

data class OssRelease(
    val tag: String,
    val title: String,
    val notes: String,
    val publishedAt: String,
    val prerelease: Boolean,
    val assets: List<OssAsset>,
    val url: String
) {
    val apks: List<OssAsset> get() = assets.filter { it.name.endsWith(".apk", ignoreCase = true) }
}

data class OssRepoInfo(
    val fullName: String,
    val description: String,
    val stars: Int,
    val avatarUrl: String,
    val webUrl: String,
    val topics: List<String> = emptyList(),
    val archived: Boolean = false
)

/** Everything the details page needs about one open-source app. */
data class OssApp(
    val ref: OssRef,
    val info: OssRepoInfo?,
    val release: OssRelease?,
    val asset: OssAsset?,
    val readme: String = ""
) {
    val iconUrl: String
        get() = ref.icon.ifBlank { info?.avatarUrl.orEmpty() }.ifBlank { ref.fallbackIcon }
}

/** An installed open-source app with a newer release. */
data class OssUpdate(
    val ref: OssRef,
    val packageName: String,
    val installedVersion: String,
    val latestVersion: String,
    val release: OssRelease,
    val asset: OssAsset
)

// ---- Raw API shapes ----

@Serializable
internal data class GhOwner(
    val login: String = "",
    @SerialName("avatar_url") val avatarUrl: String = ""
)

@Serializable
internal data class GhRepo(
    @SerialName("full_name") val fullName: String = "",
    val name: String = "",
    val description: String? = null,
    @SerialName("stargazers_count") val stars: Int = 0,
    @SerialName("html_url") val htmlUrl: String = "",
    val owner: GhOwner = GhOwner(),
    val topics: List<String> = emptyList(),
    val archived: Boolean = false,
    val fork: Boolean = false
)

@Serializable
internal data class GhSearch(val items: List<GhRepo> = emptyList())

@Serializable
internal data class GhAsset(
    val name: String = "",
    val size: Long = 0,
    @SerialName("browser_download_url") val url: String = "",
    val digest: String? = null
)

@Serializable
internal data class GhRelease(
    @SerialName("tag_name") val tag: String = "",
    val name: String? = null,
    val body: String? = null,
    val draft: Boolean = false,
    val prerelease: Boolean = false,
    @SerialName("published_at") val publishedAt: String? = null,
    @SerialName("html_url") val htmlUrl: String = "",
    val assets: List<GhAsset> = emptyList()
)

@Serializable
internal data class GhReadme(val content: String = "", val encoding: String = "")

@Serializable
internal data class GlNamespace(@SerialName("avatar_url") val avatarUrl: String? = null)

@Serializable
internal data class GlProject(
    val name: String = "",
    @SerialName("path_with_namespace") val path: String = "",
    val description: String? = null,
    @SerialName("star_count") val stars: Int = 0,
    @SerialName("web_url") val webUrl: String = "",
    @SerialName("avatar_url") val avatarUrl: String? = null,
    val namespace: GlNamespace = GlNamespace(),
    val topics: List<String> = emptyList(),
    val archived: Boolean = false
)

@Serializable
internal data class GlLink(
    val name: String = "",
    val url: String = "",
    @SerialName("direct_asset_url") val directUrl: String? = null
)

@Serializable
internal data class GlAssets(val links: List<GlLink> = emptyList())

@Serializable
internal data class GlRelease(
    @SerialName("tag_name") val tag: String = "",
    val name: String? = null,
    val description: String? = null,
    @SerialName("released_at") val releasedAt: String? = null,
    @SerialName("upcoming_release") val upcoming: Boolean = false,
    val assets: GlAssets = GlAssets(),
    @SerialName("_links") val links: GlReleaseLinks = GlReleaseLinks()
)

@Serializable
internal data class GlReleaseLinks(val self: String = "")
