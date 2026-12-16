/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.aurora.store.data.oss

import android.content.Context
import android.os.Build
import android.util.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.Request

/**
 * The Open Shelf catalog (github.com/wingedpanther/openshelf): ~4,700 Android TV apps found on
 * GitHub, each with its package name, minSdk, stars and every release APK with its real ABI and
 * SHA-256, read from the APK itself. Downloaded once (≈1.8 MB gzipped), kept on disk and
 * refreshed every 12 hours. Only apps this device can actually install, from repos with at
 * least [MIN_STARS] stars, are exposed, ranked by stars.
 */
@Singleton
class OssShelf @Inject constructor(
    @ApplicationContext context: Context,
    private val http: OssHttp
) {
    companion object {
        private const val TAG = "OssShelf"
        const val URL = "https://wingedpanther.github.io/openshelf/catalog.json"
        const val MIN_STARS = 10
        private val TTL = TimeUnit.HOURS.toMillis(12)
    }

    private val json = Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
    }

    private val file = File(context.filesDir, "oss_shelf.json")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()

    private val _apps = MutableStateFlow<List<ShelfApp>>(emptyList())

    /** Installable apps, most stars first. Empty until the first load finishes. */
    val apps: StateFlow<List<ShelfApp>> = _apps.asStateFlow()

    private val _packs = MutableStateFlow<List<ShelfPack>>(emptyList())
    val packs: StateFlow<List<ShelfPack>> = _packs.asStateFlow()

    @Volatile
    private var byRepo: Map<String, ShelfApp> = emptyMap()

    @Volatile
    private var byPackage: Map<String, ShelfApp> = emptyMap()

    init {
        scope.launch { refresh() }
    }

    fun byRepo(repo: String): ShelfApp? = byRepo[repo.lowercase()]

    fun byPackage(packageName: String?): ShelfApp? = packageName?.let { byPackage[it] }

    /** Loads the disk copy first, then the network copy when it is older than 12 hours. */
    suspend fun refresh(force: Boolean = false) = mutex.withLock {
        if (_apps.value.isEmpty() && file.exists()) publish(file.readText())
        val stale = !file.exists() || System.currentTimeMillis() - file.lastModified() > TTL
        if (!stale && !force && _apps.value.isNotEmpty()) return@withLock
        runCatching {
            val request = Request.Builder().url(URL).header("User-Agent", "AuroraStoreTV").build()
            http.client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) error("HTTP ${response.code}")
                val text = response.body.string()
                if (publish(text)) {
                    val tmp = File(file.path + ".tmp")
                    tmp.writeText(text)
                    tmp.renameTo(file)
                }
            }
        }.onFailure { Log.w(TAG, "Catalog refresh failed", it) }
    }

    private fun publish(text: String): Boolean = runCatching {
        val catalog = json.decodeFromString(ShelfCatalog.serializer(), text)
        val usable = catalog.apps
            .filter { it.isUsable() }
            .sortedByDescending { it.stars }
        if (usable.isEmpty()) return@runCatching false
        byRepo = usable.associateBy { it.repo.lowercase() }
        byPackage = usable.filter { !it.packageName.isNullOrBlank() }
            .groupBy { it.packageName!! }
            .mapValues { (_, list) -> list.first() } // most stars wins
        usable.forEach { app ->
            OssIndex.mark(app.packageName ?: (OssSource.GITHUB.keyPrefix + app.repo), OssBadge.OPEN_SOURCE)
        }
        _packs.value = catalog.packs
        _apps.value = usable
        true
    }.onFailure { Log.e(TAG, "Catalog parse failed", it) }.getOrDefault(false)
}

@Serializable
data class ShelfCatalog(
    val generated: String = "",
    val apps: List<ShelfApp> = emptyList(),
    val packs: List<ShelfPack> = emptyList(),
    val mirrors: List<String> = emptyList()
)

@Serializable
data class ShelfPack(val id: String = "", val title: String = "", val repos: List<String> = emptyList())

@Serializable
data class ShelfArt(
    val icon: String? = null,
    val banner: String? = null,
    val feature: String? = null,
    val shots: List<String> = emptyList()
)

@Serializable
data class ShelfApk(
    val name: String = "",
    val abi: String? = null,
    val url: String = "",
    val size: Long = 0,
    val sha256: String? = null
)

@Serializable
data class ShelfApp(
    val repo: String = "",
    val name: String = "",
    @SerialName("package") val packageName: String? = null,
    val versionCode: Long = 0,
    val versionName: String = "",
    val minSdk: Int = 0,
    val room: String = "",
    val note: String = "",
    val desc: String = "",
    val topics: List<String> = emptyList(),
    val maker: String = "",
    val stars: Int = 0,
    val licence: String? = null,
    val archived: Boolean = false,
    val version: String = "",
    val date: String = "",
    val certSha256: String? = null,
    val art: ShelfArt = ShelfArt(),
    val apks: List<ShelfApk> = emptyList(),
    val forkOf: String? = null,
    val basedOn: String? = null,
    val trend: Int = 0,
    val code: Int? = null,
    val downloads: Long = 0
) {
    val description: String get() = note.ifBlank { desc }

    val assets: List<OssAsset>
        get() = apks.map { OssAsset(it.name, it.url, it.size, it.sha256, it.abi ?: "any") }

    /** Best APK for this device, or null when none can run here. */
    val bestAsset: OssAsset? get() = OssAssetPicker.compatible(release()).firstOrNull()

    fun isUsable(): Boolean =
        repo.contains('/') &&
            stars >= OssShelf.MIN_STARS &&
            minSdk <= Build.VERSION.SDK_INT &&
            apks.isNotEmpty() &&
            assets.any { OssAssetPicker.isCompatible(it) }

    fun release(): OssRelease = OssRelease(
        tag = version.ifBlank { versionName },
        title = version.ifBlank { versionName },
        notes = "",
        publishedAt = if (date.isNotBlank()) date + "T00:00:00Z" else "",
        prerelease = false,
        assets = assets,
        url = "https://github.com/$repo/releases"
    )

    /** Text searched by the store's search. */
    val haystack: String by lazy {
        "$name $repo $note $desc $room ${topics.joinToString(" ")} ${packageName.orEmpty()}".lowercase()
    }
}
