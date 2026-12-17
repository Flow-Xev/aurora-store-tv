/*
 * SPDX-FileCopyrightText: 2026 Aurora OSS
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.aurora.store.compose.ui.apps

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.livedata.observeAsState
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aurora.gplayapi.model.App
import com.aurora.gplayapi.model.ContentType
import com.aurora.gplayapi.model.StreamBundle
import com.aurora.gplayapi.model.StreamCluster
import com.aurora.store.HomeStash
import com.aurora.store.R
import com.aurora.store.compose.composable.StreamCarousel
import com.aurora.store.compose.ui.oss.OssRows
import com.aurora.store.data.model.ViewState
import com.aurora.store.viewmodel.homestream.StreamViewModel
import com.aurora.store.viewmodel.oss.OssHomeViewModel
import com.aurora.store.viewmodel.oss.ROOM_PREFIX

@Composable
internal fun ForYouContent(
    pageType: Int,
    viewModel: StreamViewModel,
    onAppClick: (App) -> Unit,
    onHeaderClick: (StreamCluster) -> Unit,
    onClusterScrolled: (StreamCluster) -> Unit,
    onScrolledToEnd: () -> Unit,
    ossViewModel: OssHomeViewModel = hiltViewModel()
) {
    val category = category(pageType)
    val state by viewModel.liveData.observeAsState()
    val trending by ossViewModel.trending.collectAsStateWithLifecycle()
    val tracked by ossViewModel.tracked.collectAsStateWithLifecycle()
    val shelf by ossViewModel.shelfApps.collectAsStateWithLifecycle()

    LaunchedEffect(category) {
        viewModel.getStreamBundle(category)
    }

    val picksTitle = stringResource(R.string.oss_row_picks)
    val gamesTitle = stringResource(R.string.oss_row_games_picks)
    val trendingTitle = stringResource(R.string.oss_row_trending)
    val trackedTitle = stringResource(R.string.oss_row_tracked)
    val topTitle = stringResource(R.string.oss_row_top)
    val roomTitle = stringResource(R.string.oss_row_room)

    // Open-source rows, woven in between Play's rows rather than living in a tab of their own.
    // Each row skips apps an earlier open-source row already showed, so nothing repeats.
    val ossClusters = remember(category, trending, tracked, shelf) {
        val rows = buildList {
            if (category == ContentType.GAME) {
                add(ossCluster(OssRows.GAMES, gamesTitle, ossViewModel.games()))
            } else {
                add(ossCluster(OssRows.PICKS, picksTitle, ossViewModel.picks()))
                add(ossCluster(OssRows.TRENDING, trendingTitle, trending.take(30)))
                add(ossCluster(OssRows.TRACKED, trackedTitle, ossViewModel.trackedApps()))
                ossViewModel.rooms()
                    .filter { it.first != "Games" && it.first != "Other" && it.first != "Launchers" }
                    .take(4)
                    .forEach { (room, apps) ->
                        add(ossCluster(ROOM_PREFIX + room, roomTitle.format(room), apps))
                    }
                add(ossCluster(OssRows.TOP, topTitle, ossViewModel.topStarred()))
            }
        }
        val seen = mutableSetOf<String>()
        rows.map { row ->
            val fresh = row.apps.filter { it.packageName !in seen }
            seen += fresh.map { it.packageName }
            row.copy(apps = fresh)
        }.filter { it.apps.size > 1 }
    }

    @Suppress("UNCHECKED_CAST")
    val streamBundle = (state as? ViewState.Success<*>)?.data as? HomeStash
    val playBundle = streamBundle?.get(category)
    val merged = when {
        playBundle != null -> playBundle.copy(clusters = mix(playBundle.clusters, ossClusters))
        // Play failed: still show the open-source rows rather than an endless shimmer
        state is ViewState.Error && ossClusters.isNotEmpty() ->
            StreamBundle(id = "oss", clusters = ossClusters)
        else -> null
    }

    StreamCarousel(
        modifier = Modifier.fillMaxSize(),
        streamBundle = merged,
        onHeaderClick = onHeaderClick,
        onAppClick = onAppClick,
        onClusterScrolled = onClusterScrolled,
        onScrolledToEnd = onScrolledToEnd
    )
}

private fun ossCluster(id: String, title: String, apps: List<App>) = StreamCluster(
    id = id,
    title = title,
    apps = apps.distinctBy { it.packageName },
    browseUrl = OssRows.browseUrl(id)
)

/**
 * Open-source rows woven into Play's: the first right after Play's first row, then one after
 * every second Play row, so the page alternates instead of stacking them all in one place.
 */
private fun mix(play: List<StreamCluster>, oss: List<StreamCluster>): List<StreamCluster> {
    if (oss.isEmpty()) return play
    val pending = ArrayDeque(oss)
    val result = mutableListOf<StreamCluster>()
    play.forEachIndexed { index, cluster ->
        result += cluster
        if ((index == 0 || index % 2 == 0) && pending.isNotEmpty()) result += pending.removeFirst()
    }
    result += pending
    return result
}
