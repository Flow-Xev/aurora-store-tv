/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.aurora.store.viewmodel.oss

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.aurora.gplayapi.model.App
import com.aurora.store.AuroraApp
import com.aurora.store.data.event.InstallerEvent
import com.aurora.store.data.oss.InstalledSource
import com.aurora.store.data.oss.OssApp
import com.aurora.store.data.oss.OssAsset
import com.aurora.store.data.oss.OssAssetPicker
import com.aurora.store.data.oss.OssCategory
import com.aurora.store.data.oss.OssInstaller
import com.aurora.store.data.oss.OssNotFoundException
import com.aurora.store.data.oss.OssRateLimitException
import com.aurora.store.data.oss.OssRef
import com.aurora.store.data.oss.OssRepository
import com.aurora.store.data.oss.OssSource
import com.aurora.store.data.oss.OssTask
import com.aurora.store.data.oss.OssTrackedRepo
import com.aurora.store.data.oss.OssUpdate
import com.aurora.store.data.oss.OssVersion
import com.aurora.store.data.oss.ShelfApp
import com.aurora.store.util.PackageUtil
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import com.aurora.gplayapi.web.WebPlayClient
import com.aurora.store.data.providers.CompatFilter

const val OSS_PICKS = "oss_picks"
const val OSS_GAMES = "oss_games"
const val OSS_TRENDING = "oss_trending"
const val OSS_TRACKED = "oss_tracked"
const val OSS_TOP = "oss_top"
const val OSS_RISING = "oss_rising"
const val ROOM_PREFIX = "room_"
const val PACK_PREFIX = "pack_"

/** State of the open-source half of the details page. */
sealed interface OssDetailsState {
    data object Loading : OssDetailsState
    data class Loaded(val app: OssApp) : OssDetailsState
    data class Error(val kind: Kind, val resetAtMillis: Long = 0) : OssDetailsState {
        enum class Kind { RATE_LIMIT, NOT_FOUND, NETWORK }
    }
}

/** What the primary button should do for the selected open-source build. */
sealed interface OssAction {
    data object Install : OssAction
    data object Update : OssAction
    data object Open : OssAction
    data object Unavailable : OssAction
}

@HiltViewModel
class OssDetailsViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    val repository: OssRepository,
    private val installer: OssInstaller,
    private val webPlayClient: WebPlayClient,
    private val compatFilter: CompatFilter
) : ViewModel() {

    private val _related = MutableStateFlow<List<App>>(emptyList())

    /** Similar apps, open source and Play mixed, without this app. */
    val related: StateFlow<List<App>> = _related.asStateFlow()

    private val _fromMaker = MutableStateFlow<List<App>>(emptyList())

    /** Other installable apps by the same GitHub owner. */
    val fromMaker: StateFlow<List<App>> = _fromMaker.asStateFlow()

    /** The Open Shelf entry for this app (art, licence, topics), when the Shelf knows it. */
    fun shelfApp(ref: OssRef): ShelfApp? =
        if (ref.source == OssSource.GITHUB) repository.shelf.byRepo(ref.repo) else null

    private fun loadRelated(ref: OssRef) {
        viewModelScope.launch {
            val self = setOfNotNull(ref.key, ref.pseudoKey, packageOf(ref))
            val entry = shelfApp(ref)
            val room = ref.room.ifBlank { entry?.room.orEmpty() }
            val topics = entry?.topics.orEmpty().map { it.lowercase() }.toSet()
            val owner = ref.repo.substringBefore('/').lowercase()
            val shelf = repository.shelf.apps.value.filter {
                it.forkOf == null && !it.archived && !it.repo.equals(ref.repo, true)
            }

            _fromMaker.value = shelf
                .filter { it.repo.substringBefore('/').lowercase() == owner }
                .take(20)
                .map { repository.toApp(repository.refOf(it), it.stars) }
                .filter { it.packageName !in self }

            fun score(app: ShelfApp): Int {
                val sameRoom = if (room.isNotBlank() && room != "Other" && app.room == room) 3 else 0
                return sameRoom + app.topics.count { it.lowercase() in topics }
            }
            val oss = shelf.asSequence()
                .map { it to score(it) }
                .filter { it.second > 0 }
                .sortedWith(compareByDescending<Pair<ShelfApp, Int>> { it.second }.thenByDescending { it.first.stars })
                .take(16)
                .map { repository.toApp(repository.refOf(it.first), it.first.stars) }
                .filter { it.packageName !in self }
                .toList()
            _related.value = oss

            // Play's results for the app's name: usually the closest commercial alternatives
            val play = withTimeoutOrNull(8_000) {
                runCatching {
                    val bundle = withContext(Dispatchers.IO) { webPlayClient.search.results(ref.name) }
                    compatFilter.apps(bundle.clusters.flatMap { it.apps }.distinctBy { it.packageName })
                }.getOrNull()
            }.orEmpty()
                .filter { it.packageName !in self && it.displayName.isNotBlank() }
                .take(14)

            if (play.isNotEmpty()) {
                val mixed = buildList {
                    for (i in 0 until maxOf(oss.size, play.size)) {
                        oss.getOrNull(i)?.let(::add)
                        play.getOrNull(i)?.let(::add)
                    }
                }
                _related.value = mixed.distinctBy { it.packageName }.take(28)
            }
        }
    }

    private val _state = MutableStateFlow<OssDetailsState>(OssDetailsState.Loading)
    val state: StateFlow<OssDetailsState> = _state.asStateFlow()

    private val _selectedAsset = MutableStateFlow<OssAsset?>(null)
    val selectedAsset: StateFlow<OssAsset?> = _selectedAsset.asStateFlow()

    private val _installed = MutableStateFlow<InstalledSource?>(null)
    val installed: StateFlow<InstalledSource?> = _installed.asStateFlow()

    /** Bumped whenever something is installed or removed, to refresh version texts. */
    private val _packageTick = MutableStateFlow(0)
    val packageTick: StateFlow<Int> = _packageTick.asStateFlow()

    val tasks: StateFlow<Map<String, OssTask>> = installer.tasks

    private var ref: OssRef? = null

    init {
        AuroraApp.events.installerEvent.onEach { event ->
            if (event is InstallerEvent.Installed || event is InstallerEvent.Uninstalled) {
                refreshInstalled()
            }
        }.launchIn(viewModelScope)
    }

    fun resolve(key: String): OssRef? = repository.lookup(key)

    /** Package name of [ref], including one learned from an earlier install. */
    fun packageOf(ref: OssRef): String? = ref.packageName
        ?: repository.lookup(ref.pseudoKey)?.packageName
        ?: repository.records().firstOrNull { it.repo.equals(ref.repo, true) }?.packageName

    fun bind(ref: OssRef) {
        if (this.ref == ref && _state.value is OssDetailsState.Loaded) return
        this.ref = ref
        refreshInstalled()
        load()
        loadRelated(ref)
    }

    fun load() {
        val current = ref ?: return
        viewModelScope.launch {
            _state.value = OssDetailsState.Loading
            _state.value = try {
                val app = repository.load(current)
                _selectedAsset.value = app.asset
                OssDetailsState.Loaded(app)
            } catch (exception: OssRateLimitException) {
                OssDetailsState.Error(OssDetailsState.Error.Kind.RATE_LIMIT, exception.resetAtMillis)
            } catch (exception: OssNotFoundException) {
                OssDetailsState.Error(OssDetailsState.Error.Kind.NOT_FOUND)
            } catch (exception: kotlinx.coroutines.CancellationException) {
                throw exception
            } catch (exception: Exception) {
                OssDetailsState.Error(OssDetailsState.Error.Kind.NETWORK)
            }
        }
    }

    fun refreshInstalled() {
        val current = ref ?: return
        _installed.value = repository.installedSource(packageOf(current))
        _packageTick.value = _packageTick.value + 1
    }

    fun selectAsset(asset: OssAsset) {
        _selectedAsset.value = asset
    }

    fun compatibleAssets(app: OssApp): List<OssAsset> =
        app.release?.let { OssAssetPicker.compatible(it, app.ref.assetInclude) }.orEmpty()

    fun installedVersion(packageName: String?): String? =
        packageName?.takeIf { PackageUtil.isInstalled(context, it) }
            ?.let { PackageUtil.getInstalledVersionName(context, it) }

    fun actionFor(app: OssApp): OssAction {
        val release = app.release ?: return OssAction.Unavailable
        if (_selectedAsset.value == null) return OssAction.Unavailable
        val pkg = packageOf(app.ref)
        val installedVersion = installedVersion(pkg) ?: return OssAction.Install
        return if (OssVersion.isNewer(OssVersion.normalize(release.tag), installedVersion)) {
            OssAction.Update
        } else {
            OssAction.Open
        }
    }

    fun install(app: OssApp) {
        val release = app.release ?: return
        val asset = _selectedAsset.value ?: return
        installer.install(app.ref, release, asset)
    }

    fun cancel(app: OssApp) = installer.cancel(app.ref.key)

    fun dismissTask(app: OssApp) = installer.dismiss(app.ref.key)

    fun installAgain(app: OssApp): Boolean = installer.installAgain(app.ref.key)
}

/** Open-source rows for the For you page and the full open-source browse page. */
@HiltViewModel
class OssHomeViewModel @Inject constructor(
    val repository: OssRepository
) : ViewModel() {

    private companion object {
        const val ROW = 30
        const val ALL = 400
        val HIDDEN_FROM_PICKS = setOf("Games", "Launchers", "Other")
    }

    private val _trending = MutableStateFlow<List<App>>(emptyList())
    val trending: StateFlow<List<App>> = _trending.asStateFlow()

    private val _trendingLoaded = MutableStateFlow(false)
    val trendingLoaded: StateFlow<Boolean> = _trendingLoaded.asStateFlow()

    val tracked: StateFlow<List<OssTrackedRepo>> = repository.tracked

    /** The Open Shelf catalog; rows rebuild when it arrives. */
    val shelfApps: StateFlow<List<ShelfApp>> = repository.shelf.apps

    init {
        viewModelScope.launch {
            _trending.value = repository.trending(limit = 60).map { (ref, stars) -> repository.toApp(ref, stars) }
            _trendingLoaded.value = true
        }
    }

    fun appsIn(category: OssCategory): List<App> = repository.catalogRefs()
        .filter { it.category == category }
        .sortedByDescending { it.stars }
        .map { repository.toApp(it) }

    private fun shelfTop(limit: Int = ROW, filter: (ShelfApp) -> Boolean): List<App> = shelfApps.value
        .asSequence()
        .filter { it.forkOf == null && filter(it) }
        .take(limit)
        .map { repository.toApp(repository.refOf(it), it.stars) }
        .toList()

    /** TV picks for the Apps page: curated apps, then the most-starred installable TV apps. */
    fun picks(limit: Int = ROW + 10): List<App> = (
        OssCategory.entries.filter { it != OssCategory.GAMES }.flatMap { appsIn(it) } +
            shelfTop(limit) { it.room !in HIDDEN_FROM_PICKS }
        ).distinctBy { it.packageName }.take(limit)

    fun games(limit: Int = ROW): List<App> =
        (appsIn(OssCategory.GAMES) + shelfTop(limit) { it.room == "Games" })
            .distinctBy { it.packageName }

    fun topStarred(limit: Int = ROW): List<App> = shelfTop(limit) { true }

    /** Fresh this month: the Shelf's trend score, newest momentum first, excluding [exclude]. */
    fun rising(exclude: Set<String> = emptySet()): List<App> = shelfApps.value
        .asSequence()
        .filter { it.forkOf == null && !it.archived && it.trend > 0 }
        .sortedByDescending { it.trend }
        .map { repository.toApp(repository.refOf(it), it.stars) }
        .filter { it.packageName !in exclude }
        .take(ROW)
        .toList()

    /** Every app of one row, for its "show all" page. Null when the id is unknown. */
    fun section(id: String): List<App>? = when {
        id == OSS_PICKS -> picks(ALL)
        id == OSS_GAMES -> games(ALL)
        id == OSS_TRENDING -> trending.value
        id == OSS_TRACKED -> trackedApps()
        id == OSS_TOP -> topStarred(ALL)
        id.startsWith(ROOM_PREFIX) -> {
            val room = id.removePrefix(ROOM_PREFIX)
            shelfApps.value.filter { it.forkOf == null && it.room.ifBlank { "Other" } == room }
                .map { repository.toApp(repository.refOf(it), it.stars) }
        }
        id.startsWith(PACK_PREFIX) -> packs().firstOrNull { it.first == id.removePrefix(PACK_PREFIX) }?.second
        else -> null
    }

    /** Open Shelf's rooms (Streaming, Video players, Music, …), biggest first, "Other" last. */
    fun rooms(limit: Int = ROW): List<Pair<String, List<App>>> = shelfApps.value
        .groupBy { it.room.ifBlank { "Other" } }
        .toList()
        .sortedWith(compareBy<Pair<String, List<ShelfApp>>> { it.first == "Other" }
            .thenByDescending { it.second.size })
        .map { (room, apps) ->
            room to apps.filter { it.forkOf == null }.take(limit)
                .map { repository.toApp(repository.refOf(it), it.stars) }
        }
        .filter { it.second.size > 1 }

    /** Hand-picked starter packs from Open Shelf ("New TV", "Home media", …). */
    fun packs(): List<Pair<String, List<App>>> = repository.shelf.packs.value.map { pack ->
        pack.title to pack.repos.mapNotNull { repository.shelf.byRepo(it) }
            .map { repository.toApp(repository.refOf(it), it.stars) }
    }.filter { it.second.size > 1 }

    fun trackedApps(): List<App> = repository.trackedRefs().map { repository.toApp(it) }
        .distinctBy { it.packageName }
}

/** Add-your-own repos. */
@HiltViewModel
class OssAddRepoViewModel @Inject constructor(
    private val repository: OssRepository
) : ViewModel() {

    sealed interface Status {
        data object Idle : Status
        data object Checking : Status
        data class Added(val ref: OssRef) : Status
        data class Failed(val reason: Reason) : Status
        enum class Reason { INVALID_URL, NOT_FOUND, NO_APK, NO_COMPATIBLE_APK, RATE_LIMIT, NETWORK }
    }

    private val _status = MutableStateFlow<Status>(Status.Idle)
    val status: StateFlow<Status> = _status.asStateFlow()

    val tracked: StateFlow<List<OssTrackedRepo>> = repository.tracked

    fun add(input: String) {
        val parsed = repository.parseRepoUrl(input)
        if (parsed == null) {
            _status.value = Status.Failed(Status.Reason.INVALID_URL)
            return
        }
        val (source, repo) = parsed
        _status.value = Status.Checking
        viewModelScope.launch {
            val result = repository.track(source, repo)
            _status.value = result.fold<Status, OssRef>(
                onSuccess = { Status.Added(it) },
                onFailure = {
                    Status.Failed(
                        when {
                            it is OssRateLimitException -> Status.Reason.RATE_LIMIT
                            it is OssNotFoundException -> Status.Reason.NOT_FOUND
                            it.message == "no_apk" -> Status.Reason.NO_APK
                            it.message == "no_compatible_apk" -> Status.Reason.NO_COMPATIBLE_APK
                            else -> Status.Reason.NETWORK
                        }
                    )
                }
            )
        }
    }

    fun remove(repo: String) = repository.untrack(repo)

    fun keyOf(repo: OssTrackedRepo): String =
        repo.packageName.ifBlank { repo.source.keyPrefix + repo.repo }

    fun sourceLabel(source: OssSource) = source.label
}

/** Open-source updates shown inside the existing Updates screen. */
@HiltViewModel
class OssUpdatesViewModel @Inject constructor(
    private val repository: OssRepository,
    private val installer: OssInstaller
) : ViewModel() {

    val updates: StateFlow<List<OssUpdate>> = repository.updates
    val checking: StateFlow<Boolean> = repository.checkingUpdates
    val tasks: StateFlow<Map<String, OssTask>> = installer.tasks

    init {
        refresh()
    }

    fun refresh() {
        viewModelScope.launch { runCatching { repository.checkUpdates() } }
    }

    fun update(update: OssUpdate) = installer.install(update.ref, update.release, update.asset)

    fun cancel(update: OssUpdate) = installer.cancel(update.ref.key)

    /** Packages whose installed copy came from GitHub/GitLab; Play must not list them too. */
    fun ossInstalledPackages(): Set<String> = repository.records()
        .map { it.packageName }
        .filter { repository.installedSource(it) is InstalledSource.Oss }
        .toSet()
}
