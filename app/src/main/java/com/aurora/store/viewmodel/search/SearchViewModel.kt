/*
 * SPDX-FileCopyrightText: 2026 Aurora OSS
 * SPDX-FileCopyrightText: 2021 Rahul Kumar Patel <whyorean@gmail.com>
 * SPDX-FileCopyrightText: 2025 The Calyx Institute
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.aurora.store.viewmodel.search

import com.aurora.store.data.providers.CompatFilter
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.paging.PagingData
import androidx.paging.cachedIn
import androidx.paging.filter
import com.aurora.extensions.TAG
import com.aurora.extensions.requiresGMS
import com.aurora.gplayapi.PlayClient
import com.aurora.gplayapi.PlayException
import com.aurora.gplayapi.api.SearchSuggestion
import com.aurora.gplayapi.model.App
import com.aurora.gplayapi.model.BundleCursor
import com.aurora.gplayapi.model.StreamBundle
import com.aurora.gplayapi.web.WebPlayClient
import com.aurora.store.AuroraApp
import com.aurora.store.data.PageResult
import com.aurora.store.data.event.AuthEvent
import com.aurora.store.data.model.SearchFilter
import com.aurora.store.data.paging.GenericPagingSource.Companion.manualPager
import com.aurora.store.data.providers.AuthProvider
import com.aurora.store.data.oss.OssRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

@HiltViewModel
class SearchViewModel @Inject constructor(
    val authProvider: AuthProvider,
    private val webPlayClient: WebPlayClient,
    private val playClient: PlayClient,
    private val compatFilter: CompatFilter,
    private val ossRepository: OssRepository
) : ViewModel() {

    private val _suggestions = MutableStateFlow<List<SearchSuggestion>>(emptyList())
    val suggestions = _suggestions.asStateFlow()

    private val searchFilter = MutableStateFlow(SearchFilter())
    private val _apps = MutableStateFlow<PagingData<App>>(PagingData.empty())
    val apps = combine(searchFilter, _apps) { filter, pagingData ->
        pagingData.filter { app ->
            when {
                filter.openSourceOnly &&
                    com.aurora.store.data.oss.OssIndex.badge(app.packageName) == null -> false
                filter.noAds && app.containsAds -> false
                filter.isFree && !app.isFree -> false
                filter.noGMS && app.requiresGMS() -> false
                app.rating.average < filter.minRating -> false
                app.installs < filter.minInstalls -> false
                else -> true
            }
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(), PagingData.empty())

    fun filterResults(filter: SearchFilter) {
        searchFilter.value = filter
    }

    fun search(query: String) {
        var cursor: BundleCursor? = null

        fun StreamBundle.flatApps(): List<App> =
            clusters.flatMap { it.apps }.distinctBy { app -> app.packageName }

        // Packages already listed, so an app from Play and from GitHub/GitLab appears once
        val shown = java.util.Collections.synchronizedSet(mutableSetOf<String>())

        manualPager { page ->
            val items = try {
                if (page == 1) {
                    shown.clear()
                    firstPage(query, shown) { cursor = it }
                } else {
                    val bundle = cursor?.let { webPlayClient.search.next(query, it) }
                    cursor = bundle?.next
                    compatFilter.apps(bundle?.flatApps() ?: emptyList())
                        .filter { shown.add(it.packageName) }
                }
            } catch (exception: PlayException.Unauthorized) {
                Log.w(TAG, "Search returned ${exception.code}, redirecting to Splash")
                AuroraApp.events.send(AuthEvent.SessionExpired())
                emptyList()
            }
            PageResult(items)
        }.flow.distinctUntilChanged()
            .cachedIn(viewModelScope)
            .onEach { _apps.value = it }
            .launchIn(viewModelScope)
    }

    /**
     * Play's first page merged with open-source matches: catalog and tracked repos first (an
     * app that is also on Play keeps its Play entry and gets an "Open source" badge), then a
     * few GitHub repos. GitHub is asked at most once per query (cached) and never holds up Play.
     */
    private suspend fun firstPage(
        query: String,
        shown: MutableSet<String>,
        onCursor: (BundleCursor?) -> Unit
    ): List<App> = coroutineScope {
        val remote = async {
            withTimeoutOrNull(5_000) { runCatching { ossRepository.searchGitHub(query) }.getOrNull() }
                .orEmpty()
        }
        val local = ossRepository.searchLocal(query, limit = 12)

        val play = try {
            val bundle = webPlayClient.search.results(query)
            onCursor(bundle.next)
            fun StreamBundle.allApps(): List<App> =
                clusters.flatMap { it.apps }.distinctBy { app -> app.packageName }
            val apps = compatFilter.apps(bundle.allApps())
            val exactMatch = appForPackageName(query.trim())
            if (exactMatch != null) {
                listOf(exactMatch) + apps.filterNot { it.packageName == exactMatch.packageName }
            } else {
                apps
            }
        } catch (exception: PlayException.Unauthorized) {
            throw exception
        } catch (exception: kotlinx.coroutines.CancellationException) {
            throw exception
        } catch (exception: Exception) {
            // Play failing must not hide open-source matches; with none, report the error
            if (local.isEmpty() && remote.await().isEmpty()) throw exception
            Log.w(TAG, "Play search failed, showing open-source matches only", exception)
            emptyList()
        }

        val playPackages = play.map { it.packageName }.toSet()
        val ossLocal = local.filter { it.key !in playPackages }.map { ossRepository.toApp(it) }
        val ossRemote = remote.await()
            .filter { it.key !in playPackages && local.none { l -> l.key == it.key } }
            .map { ossRepository.toApp(it) }

        (ossLocal + play + ossRemote).filter { shown.add(it.packageName) }
    }

    private suspend fun appForPackageName(query: String): App? {
        if (!PACKAGE_NAME.matches(query)) return null
        return try {
            playClient.apps.details(query)
        } catch (exception: PlayException.Unauthorized) {
            throw exception
        } catch (exception: Exception) {
            Log.i(TAG, "No app for package name $query", exception)
            null
        }
    }

    /** Open-source matches first (with their icons), then Play's suggestions, no duplicates. */
    fun fetchSuggestions(query: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val oss = runCatching { ossRepository.suggest(query, 4) }.getOrDefault(emptyList())
                .map { SearchSuggestion(title = it.name, imageUrl = it.icon.ifBlank { it.fallbackIcon }) }
            _suggestions.value = oss
            val play = runCatching { webPlayClient.search.suggestions(query) }.getOrDefault(emptyList())
                .filter { it.title.isNotBlank() }
            _suggestions.value = (oss + play)
                .distinctBy { it.title.trim().lowercase() }
                .take(8)
        }
    }

    companion object {
        private val PACKAGE_NAME = Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+$")
    }
}
