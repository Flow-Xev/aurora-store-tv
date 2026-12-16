/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.aurora.store.data.oss

import android.content.Context
import android.util.Base64
import android.util.Log
import androidx.core.content.edit
import com.aurora.gplayapi.model.App
import com.aurora.gplayapi.model.Artwork
import com.aurora.store.util.PackageUtil
import dagger.hilt.android.qualifiers.ApplicationContext
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

/**
 * Open-source apps from GitHub and GitLab releases: the bundled TV catalog, repos the user
 * tracks, GitHub trending/search, and update checks for installed open-source apps.
 */
@Singleton
class OssRepository @Inject constructor(
    @ApplicationContext private val context: Context,
    private val http: OssHttp,
    private val json: Json
) {
    companion object {
        private const val TAG = "OssRepository"
        private const val PREFS = "open_source"
        private const val KEY_TRACKED = "tracked_repos"
        private const val KEY_RECORDS = "install_records"
        private const val GH = "https://api.github.com"
        private const val GL = "https://gitlab.com/api/v4"
        private val TRENDING_TTL = TimeUnit.HOURS.toMillis(12)
        private val LAUNCHER_WORDS = listOf("launcher", "home screen", "homescreen", "home-screen")
        private val PLAY_INSTALLERS = setOf("com.android.vending", "com.google.android.feedback")

        private val GITHUB_URL = Regex(
            "^(?:https?://)?(?:www\\.)?github\\.com/([^/\\s]+)/([^/\\s#?]+)",
            RegexOption.IGNORE_CASE
        )
        private val GITLAB_URL = Regex(
            "^(?:https?://)?(?:www\\.)?gitlab\\.com/([^\\s#?]+)",
            RegexOption.IGNORE_CASE
        )
        private val SHORT_REPO = Regex("^([A-Za-z0-9_.-]+)/([A-Za-z0-9_.-]+)$")
    }

    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val trackedSerializer = ListSerializer(OssTrackedRepo.serializer())
    private val recordSerializer = ListSerializer(OssInstallRecord.serializer())

    /** Bundled catalog; read once from assets. Never throws: a broken file means no picks. */
    val catalog: List<OssCatalogEntry> by lazy {
        runCatching {
            val text = context.assets.open("oss_catalog.json").bufferedReader().use { it.readText() }
            json.decodeFromString(OssCatalog.serializer(), text).apps
        }.onFailure { Log.e(TAG, "Failed to read catalog", it) }.getOrDefault(emptyList())
            .also { entries -> entries.forEach { OssIndex.mark(it.packageName, OssBadge.OPEN_SOURCE) } }
    }

    private val _tracked = MutableStateFlow(readTracked())
    val tracked: StateFlow<List<OssTrackedRepo>> = _tracked.asStateFlow()

    private val _updates = MutableStateFlow<List<OssUpdate>>(emptyList())
    val updates: StateFlow<List<OssUpdate>> = _updates.asStateFlow()

    private val _checkingUpdates = MutableStateFlow(false)
    val checkingUpdates: StateFlow<Boolean> = _checkingUpdates.asStateFlow()

    val isRateLimited: Boolean get() = http.isRateLimited

    init {
        _tracked.value.forEach { repo ->
            OssIndex.mark(
                repo.packageName.ifBlank { repo.source.keyPrefix + repo.repo },
                if (repo.packageName.isBlank()) badgeFor(repo.source) else OssBadge.OPEN_SOURCE
            )
        }
    }

    private fun badgeFor(source: OssSource) = when (source) {
        OssSource.GITHUB -> OssBadge.GITHUB
        OssSource.GITLAB -> OssBadge.GITLAB
    }

    // ---------- Refs ----------

    fun refOf(entry: OssCatalogEntry) = OssRef(
        source = entry.source,
        repo = entry.repo,
        packageName = entry.packageName,
        name = entry.name,
        description = entry.description,
        icon = entry.icon,
        category = OssCategory.of(entry.category),
        assetInclude = entry.assetInclude,
        inCatalog = true
    )

    private fun refOf(repo: OssTrackedRepo): OssRef {
        val inCatalog = catalog.firstOrNull { it.repo.equals(repo.repo, true) }
        return inCatalog?.let { refOf(it) } ?: OssRef(
            source = repo.source,
            repo = repo.repo,
            packageName = repo.packageName.ifBlank { null },
            name = repo.name.ifBlank { repo.repo.substringAfterLast('/') }
        )
    }

    fun catalogRefs(): List<OssRef> = catalog.map { refOf(it) }

    fun trackedRefs(): List<OssRef> = _tracked.value.map { refOf(it) }

    /**
     * Resolves a details-page key: a package name from the catalog or a tracked repo, or a
     * pseudo key such as `github:owner/repo`. Null for apps that are only on Play.
     */
    fun lookup(key: String): OssRef? {
        catalog.firstOrNull { it.packageName == key }?.let { return refOf(it) }
        _tracked.value.firstOrNull { it.packageName == key }?.let { return refOf(it) }
        records().firstOrNull { it.packageName == key }?.let { record ->
            return catalog.firstOrNull { it.repo.equals(record.repo, true) }?.let { refOf(it) }
                ?: OssRef(record.source, record.repo, record.packageName, key.substringAfterLast('.'))
        }
        OssSource.entries.forEach { source ->
            if (key.startsWith(source.keyPrefix)) {
                val repo = key.removePrefix(source.keyPrefix)
                catalog.firstOrNull { it.repo.equals(repo, true) && it.source == source }
                    ?.let { return refOf(it) }
                _tracked.value.firstOrNull { it.repo.equals(repo, true) && it.source == source }
                    ?.let { return refOf(it) }
                if (repo.contains('/')) {
                    return OssRef(source, repo, null, repo.substringAfterLast('/'))
                }
            }
        }
        return null
    }

    fun isOpenSource(packageName: String): Boolean = lookup(packageName) != null

    // ---------- Tracking (add your own) ----------

    /** Parses `https://github.com/o/r`, `gitlab.com/g/sub/p`, or `o/r` (GitHub). */
    fun parseRepoUrl(input: String): Pair<OssSource, String>? {
        val text = input.trim().removeSuffix("/").removeSuffix(".git")
        GITHUB_URL.find(text)?.let { m ->
            return OssSource.GITHUB to "${m.groupValues[1]}/${m.groupValues[2].removeSuffix(".git")}"
        }
        GITLAB_URL.find(text)?.let { m ->
            val path = m.groupValues[1].substringBefore("/-/").trim('/')
            if (path.count { it == '/' } >= 1) return OssSource.GITLAB to path.removeSuffix(".git")
        }
        SHORT_REPO.find(text)?.let { m -> return OssSource.GITHUB to "${m.groupValues[1]}/${m.groupValues[2]}" }
        return null
    }

    /** Validates the repo has releases with an APK this device can run, then tracks it. */
    suspend fun track(source: OssSource, repo: String): Result<OssRef> = runCatching {
        val ref = OssRef(source, repo, null, repo.substringAfterLast('/'))
        val info = repoInfo(ref)
        val release = latestRelease(ref) ?: error("no_apk")
        if (OssAssetPicker.pick(release) == null) error("no_compatible_apk")
        val canonical = info?.fullName?.ifBlank { null } ?: repo
        val known = catalog.firstOrNull { it.repo.equals(canonical, true) }
        val entry = OssTrackedRepo(
            source = source,
            repo = canonical,
            packageName = known?.packageName.orEmpty(),
            name = known?.name ?: canonical.substringAfterLast('/')
        )
        saveTracked(_tracked.value.filterNot { it.repo.equals(canonical, true) } + entry)
        OssIndex.mark(entry.packageName.ifBlank { source.keyPrefix + canonical }, badgeFor(source))
        refOf(entry)
    }

    fun untrack(repo: String) {
        saveTracked(_tracked.value.filterNot { it.repo.equals(repo, true) })
    }

    /** Learned after a download: remember the real package name of a tracked repo. */
    fun rememberPackage(ref: OssRef, packageName: String) {
        val list = _tracked.value
        if (list.any { it.repo.equals(ref.repo, true) }) {
            saveTracked(
                list.map {
                    if (it.repo.equals(ref.repo, true)) it.copy(packageName = packageName) else it
                }
            )
        }
        OssIndex.mark(packageName, OssBadge.OPEN_SOURCE)
    }

    private fun readTracked(): List<OssTrackedRepo> = runCatching {
        json.decodeFromString(trackedSerializer, prefs.getString(KEY_TRACKED, "[]") ?: "[]")
    }.getOrDefault(emptyList())

    private fun saveTracked(list: List<OssTrackedRepo>) {
        prefs.edit { putString(KEY_TRACKED, json.encodeToString(trackedSerializer, list)) }
        _tracked.value = list
    }

    // ---------- Install records / installed source ----------

    fun records(): List<OssInstallRecord> = runCatching {
        json.decodeFromString(recordSerializer, prefs.getString(KEY_RECORDS, "[]") ?: "[]")
    }.getOrDefault(emptyList())

    fun saveRecord(record: OssInstallRecord) {
        val list = records().filterNot { it.packageName == record.packageName } + record
        prefs.edit { putString(KEY_RECORDS, json.encodeToString(recordSerializer, list)) }
    }

    /** Where the installed copy of [packageName] came from, or null if it is not installed. */
    fun installedSource(packageName: String?): InstalledSource? {
        if (packageName == null || !PackageUtil.isInstalled(context, packageName)) return null
        val record = records().firstOrNull { it.packageName == packageName }
        if (record != null) {
            val installed = OssSignatures.installed(context, packageName)
            if (installed.isNotEmpty() && installed.any { it in record.signers }) {
                return InstalledSource.Oss(record.source)
            }
        }
        val installer = PackageUtil.getInstallerPackageName(context, packageName)
        return if (installer != null && (installer in PLAY_INSTALLERS || installer == context.packageName)) {
            InstalledSource.Play
        } else {
            InstalledSource.Other
        }
    }

    // ---------- API ----------

    private fun encode(path: String) = URLEncoder.encode(path, "UTF-8")

    suspend fun repoInfo(ref: OssRef): OssRepoInfo? = runCatching {
        when (ref.source) {
            OssSource.GITHUB -> {
                val repo = json.decodeFromString(GhRepo.serializer(), http.get("$GH/repos/${ref.repo}"))
                OssRepoInfo(
                    fullName = repo.fullName,
                    description = repo.description.orEmpty(),
                    stars = repo.stars,
                    avatarUrl = repo.owner.avatarUrl,
                    webUrl = repo.htmlUrl.ifBlank { ref.webUrl },
                    topics = repo.topics,
                    archived = repo.archived
                )
            }

            OssSource.GITLAB -> {
                val project = json.decodeFromString(
                    GlProject.serializer(),
                    http.get("$GL/projects/${encode(ref.repo)}")
                )
                OssRepoInfo(
                    fullName = project.path,
                    description = project.description.orEmpty(),
                    stars = project.stars,
                    avatarUrl = project.avatarUrl ?: project.namespace.avatarUrl.orEmpty(),
                    webUrl = project.webUrl.ifBlank { ref.webUrl },
                    topics = project.topics,
                    archived = project.archived
                )
            }
        }
    }.onFailure {
        if (it is OssRateLimitException || it is OssNotFoundException) throw it
        Log.w(TAG, "No repo info for ${ref.repo}", it)
    }.getOrNull()

    suspend fun releases(ref: OssRef): List<OssRelease> = when (ref.source) {
        OssSource.GITHUB -> json.decodeFromString(
            ListSerializer(GhRelease.serializer()),
            http.get("$GH/repos/${ref.repo}/releases?per_page=10")
        ).filterNot { it.draft }.map { release ->
            OssRelease(
                tag = release.tag,
                title = release.name?.ifBlank { null } ?: release.tag,
                notes = release.body.orEmpty(),
                publishedAt = release.publishedAt.orEmpty(),
                prerelease = release.prerelease,
                assets = release.assets.map {
                    OssAsset(
                        name = it.name,
                        url = it.url,
                        size = it.size,
                        sha256 = it.digest?.takeIf { d -> d.startsWith("sha256:") }
                            ?.removePrefix("sha256:")
                    )
                },
                url = release.htmlUrl
            )
        }

        OssSource.GITLAB -> json.decodeFromString(
            ListSerializer(GlRelease.serializer()),
            http.get("$GL/projects/${encode(ref.repo)}/releases?per_page=10")
        ).filterNot { it.upcoming }.map { release ->
            OssRelease(
                tag = release.tag,
                title = release.name?.ifBlank { null } ?: release.tag,
                notes = release.description.orEmpty(),
                publishedAt = release.releasedAt.orEmpty(),
                prerelease = false,
                assets = release.assets.links.map {
                    val url = it.directUrl?.ifBlank { null } ?: it.url
                    // GitLab links are often named without the extension
                    val name = if (it.name.endsWith(".apk", true)) {
                        it.name
                    } else if (url.substringBefore('?').endsWith(".apk", true)) {
                        url.substringBefore('?').substringAfterLast('/')
                    } else {
                        it.name
                    }
                    OssAsset(name = name, url = url, size = 0, sha256 = null)
                },
                url = "${ref.webUrl}/-/releases/${release.tag}"
            )
        }
    }

    /** Newest stable release with an APK; a pre-release only when no stable one has APKs. */
    suspend fun latestRelease(ref: OssRef): OssRelease? {
        val all = releases(ref).filter { it.apks.isNotEmpty() }
        return all.firstOrNull { !it.prerelease } ?: all.firstOrNull()
    }

    private suspend fun readme(ref: OssRef): String = runCatching {
        if (ref.source != OssSource.GITHUB) return@runCatching ""
        val readme = json.decodeFromString(
            GhReadme.serializer(),
            http.get("$GH/repos/${ref.repo}/readme", TRENDING_TTL)
        )
        if (readme.encoding != "base64") return@runCatching ""
        val text = String(Base64.decode(readme.content, Base64.DEFAULT))
        OssText.excerpt(text)
    }.getOrDefault("")

    /** Everything for the details page. Throws [OssRateLimitException] with no cached copy. */
    suspend fun load(ref: OssRef): OssApp = coroutineScope {
        val info = async { repoInfo(ref) }
        val release = async { latestRelease(ref) }
        val loadedRelease = release.await()
        val loadedInfo = info.await()
        val readme = if (ref.description.isBlank() && loadedInfo?.description.isNullOrBlank()) {
            readme(ref)
        } else {
            ""
        }
        OssApp(
            ref = ref,
            info = loadedInfo,
            release = loadedRelease,
            asset = loadedRelease?.let { OssAssetPicker.pick(it, ref.assetInclude) },
            readme = readme
        )
    }

    // ---------- Trending & search ----------

    private fun isLauncher(repo: GhRepo): Boolean {
        val text = (repo.name + " " + repo.description.orEmpty() + " " + repo.topics.joinToString(" "))
            .lowercase()
        return LAUNCHER_WORDS.any { it in text }
    }

    private fun refFromGitHub(repo: GhRepo): OssRef {
        catalog.firstOrNull { it.repo.equals(repo.fullName, true) }?.let { return refOf(it) }
        _tracked.value.firstOrNull { it.repo.equals(repo.fullName, true) }?.let { return refOf(it) }
        return OssRef(
            source = OssSource.GITHUB,
            repo = repo.fullName,
            packageName = null,
            name = repo.name,
            description = repo.description.orEmpty(),
            icon = repo.owner.avatarUrl
        ).also { OssIndex.mark(it.key, OssBadge.GITHUB) }
    }

    private val releaseChecks = Semaphore(3)

    private suspend fun hasApk(ref: OssRef): Boolean = releaseChecks.withPermit {
        runCatching { latestRelease(ref)?.let { OssAssetPicker.pick(it, ref.assetInclude) } != null }
            .getOrDefault(false)
    }

    /**
     * Popular Android TV repos on GitHub that publish an APK this box can run. Launchers are
     * left out on purpose. Cached for 12 hours; returns nothing (never throws) on failure.
     */
    suspend fun trending(limit: Int = 12): List<Pair<OssRef, Int>> = withContext(Dispatchers.IO) {
        runCatching {
            val url = "$GH/search/repositories?q=topic:android-tv+fork:false+archived:false" +
                "&sort=stars&order=desc&per_page=30"
            val result = json.decodeFromString(GhSearch.serializer(), http.get(url, TRENDING_TTL))
            val candidates = result.items
                .filterNot { isLauncher(it) || it.archived }
                .take(limit + 6)
                .map { refFromGitHub(it) to it.stars }
            candidates.map { pair -> async { pair.takeIf { hasApk(it.first) } } }
                .awaitAll().filterNotNull().distinctBy { it.first.key }.take(limit)
        }.onFailure { Log.w(TAG, "Trending failed", it) }.getOrDefault(emptyList())
    }

    /** Catalog and tracked repos matching [query]. */
    fun searchLocal(query: String): List<OssRef> {
        val q = query.trim().lowercase()
        if (q.length < 2) return emptyList()
        return (catalogRefs() + trackedRefs()).filter {
            it.name.lowercase().contains(q) || it.repo.lowercase().contains(q) ||
                it.description.lowercase().contains(q) || it.packageName?.lowercase() == q
        }.distinctBy { it.key }
    }

    /** GitHub repos for [query] that look like Android apps and ship a usable APK. */
    suspend fun searchGitHub(query: String, limit: Int = 4): List<OssRef> = withContext(Dispatchers.IO) {
        val q = query.trim()
        if (q.length < 3 || http.isRateLimited) return@withContext emptyList()
        runCatching {
            val url = "$GH/search/repositories?q=${encode("$q topic:android in:name,description")}" +
                "&per_page=8"
            val result = json.decodeFromString(GhSearch.serializer(), http.get(url))
            result.items.filterNot { isLauncher(it) || it.archived || it.stars < 100 }
                .take(limit + 2)
                .map { refFromGitHub(it) }
                .map { ref -> async { ref.takeIf { hasApk(it) } } }
                .awaitAll().filterNotNull().take(limit)
        }.getOrDefault(emptyList())
    }

    // ---------- Updates ----------

    /**
     * Installed open-source apps with a newer release. Apps installed from Play are left to
     * Play's own updates, so one package never shows up twice.
     */
    suspend fun checkUpdates(): List<OssUpdate> = withContext(Dispatchers.IO) {
        _checkingUpdates.value = true
        try {
            val refs = (catalogRefs() + trackedRefs())
                .filter { it.packageName != null }
                .distinctBy { it.packageName }
                .filter { ref ->
                    val source = installedSource(ref.packageName)
                    source is InstalledSource.Oss || source == InstalledSource.Other
                }
            val found = refs.map { ref ->
                async {
                    releaseChecks.withPermit {
                        runCatching {
                            val pkg = ref.packageName!!
                            val release = latestRelease(ref) ?: return@runCatching null
                            val asset = OssAssetPicker.pick(release, ref.assetInclude)
                                ?: return@runCatching null
                            val installed = PackageUtil.getInstalledVersionName(context, pkg)
                            val latest = OssVersion.normalize(release.tag)
                            if (OssVersion.isNewer(latest, installed)) {
                                OssUpdate(ref, pkg, installed, latest, release, asset)
                            } else {
                                null
                            }
                        }.getOrNull()
                    }
                }
            }.awaitAll().filterNotNull()
            _updates.value = found
            found
        } finally {
            _checkingUpdates.value = false
        }
    }

    fun dropUpdate(packageName: String) {
        _updates.value = _updates.value.filterNot { it.packageName == packageName }
    }

    // ---------- Play-model bridge ----------

    /** An [App] for Aurora's existing rows and lists; tapping it opens the details page. */
    fun toApp(ref: OssRef, stars: Int? = null): App = App(
        packageName = ref.key,
        displayName = ref.name,
        developerName = ref.owner.substringAfterLast('/').ifBlank { ref.source.label },
        description = ref.description,
        shortDescription = ref.description,
        iconArtwork = Artwork(url = ref.icon.ifBlank { ref.fallbackIcon }),
        isFree = true,
        downloadString = stars?.takeIf { it > 0 }?.let { "★ " + OssText.compact(it) } ?: ref.source.label
    )
}

/** Where an installed app came from. */
sealed class InstalledSource {
    data object Play : InstalledSource()
    data object Other : InstalledSource()
    data class Oss(val source: OssSource) : InstalledSource()
}
