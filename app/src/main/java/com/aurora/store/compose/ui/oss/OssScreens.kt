/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.aurora.store.compose.ui.oss

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.dimensionResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import com.aurora.gplayapi.model.App
import com.aurora.gplayapi.model.StreamCluster
import com.aurora.store.R
import com.aurora.store.compose.composable.AuroraListItem
import com.aurora.store.compose.composable.ClusterRow
import com.aurora.store.compose.composable.SectionHeader
import com.aurora.store.compose.composable.ShimmerCarouselSection
import com.aurora.store.compose.composable.TopAppBar
import com.aurora.store.compose.composable.tvFocusHighlight
import com.aurora.store.compose.navigation.Destination
import com.aurora.store.data.oss.OssCategory
import com.aurora.store.viewmodel.oss.OssAddRepoViewModel
import com.aurora.store.viewmodel.oss.OssHomeViewModel

/** Ids of the open-source rows mixed into the For you page. */
object OssRows {
    const val PICKS = "oss_picks"
    const val GAMES = "oss_games"
    const val TRENDING = "oss_trending"
    const val TRACKED = "oss_tracked"
    const val BROWSE_URL = "oss://browse"

    fun isOss(cluster: StreamCluster): Boolean = cluster.browseUrl.startsWith("oss://")
}

@StringRes
private fun OssCategory.titleRes(): Int = when (this) {
    OssCategory.VIDEO -> R.string.oss_row_video
    OssCategory.PLAYERS -> R.string.oss_row_players
    OssCategory.GAMES -> R.string.oss_row_games
    OssCategory.UTILITIES -> R.string.oss_row_utilities
    OssCategory.TOOLS -> R.string.oss_row_tools
}

/**
 * Every open-source app in one place: the TV catalog by row, repos the user added, and what's
 * trending on GitHub. Opened from the header of an open-source row; not a separate tab.
 */
@Composable
fun OssBrowseScreen(
    onNavigateTo: (Destination) -> Unit,
    viewModel: OssHomeViewModel = hiltViewModel()
) {
    val trending by viewModel.trending.collectAsStateWithLifecycle()
    val trendingLoaded by viewModel.trendingLoaded.collectAsStateWithLifecycle()
    val tracked by viewModel.tracked.collectAsStateWithLifecycle()
    val shelf by viewModel.shelfApps.collectAsStateWithLifecycle()
    val trackedApps = remember(tracked) { viewModel.trackedApps() }
    val packs = remember(shelf) { viewModel.packs() }
    val rooms = remember(shelf) { viewModel.rooms() }
    val top = remember(shelf) { viewModel.topStarred() }
    val onAppClick: (App) -> Unit = { onNavigateTo(Destination.AppDetails(it.packageName)) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = stringResource(R.string.oss_browse_title),
                actions = {
                    IconButton(onClick = { onNavigateTo(Destination.OssAddRepo) }) {
                        Icon(
                            painter = painterResource(R.drawable.ic_add),
                            contentDescription = stringResource(R.string.oss_add_repo)
                        )
                    }
                }
            )
        }
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .padding(padding)
                .fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(dimensionResource(R.dimen.spacing_xsmall))
        ) {
            if (top.size > 1) {
                item(key = "h_top") {
                    SectionHeader(
                        title = stringResource(R.string.oss_row_top),
                        subtitle = stringResource(R.string.oss_row_top_desc, shelf.size)
                    )
                }
                item(key = "r_top") {
                    ClusterRow(cluster = StreamCluster(id = "oss_top", apps = top), onAppClick = onAppClick)
                }
            }
            packs.forEach { (title, apps) ->
                item(key = "h_pack_$title") { SectionHeader(title = title) }
                item(key = "r_pack_$title") {
                    ClusterRow(cluster = StreamCluster(id = "pack_$title", apps = apps), onAppClick = onAppClick)
                }
            }
            OssCategory.entries.forEach { category ->
                val apps = viewModel.appsIn(category)
                if (apps.isNotEmpty()) {
                    item(key = "h_${category.id}") {
                        SectionHeader(title = stringResource(category.titleRes()))
                    }
                    item(key = "r_${category.id}") {
                        ClusterRow(
                            cluster = StreamCluster(id = category.id, apps = apps),
                            onAppClick = onAppClick
                        )
                    }
                }
            }

            item(key = "h_tracked") {
                SectionHeader(
                    title = stringResource(R.string.oss_row_tracked),
                    subtitle = stringResource(R.string.oss_add_repo_hint_short),
                    trailing = {
                        TextButton(
                            modifier = Modifier.tvFocusHighlight(),
                            onClick = { onNavigateTo(Destination.OssAddRepo) }
                        ) { Text(stringResource(R.string.oss_add_repo)) }
                    }
                )
            }
            if (trackedApps.isNotEmpty()) {
                item(key = "r_tracked") {
                    ClusterRow(
                        cluster = StreamCluster(id = OssRows.TRACKED, apps = trackedApps),
                        onAppClick = onAppClick
                    )
                }
            }

            item(key = "h_trending") {
                SectionHeader(
                    title = stringResource(R.string.oss_row_trending),
                    subtitle = stringResource(R.string.oss_row_trending_desc)
                )
            }
            item(key = "r_trending") {
                when {
                    !trendingLoaded -> ShimmerCarouselSection()
                    trending.isEmpty() -> Text(
                        modifier = Modifier.padding(horizontal = dimensionResource(R.dimen.spacing_large)),
                        text = stringResource(
                            if (viewModel.repository.isRateLimited) {
                                R.string.oss_trending_rate_limited
                            } else {
                                R.string.oss_trending_empty
                            }
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    else -> ClusterRow(
                        cluster = StreamCluster(id = OssRows.TRENDING, apps = trending),
                        onAppClick = onAppClick
                    )
                }
            }
            rooms.forEach { (room, apps) ->
                item(key = "h_room_$room") { SectionHeader(title = room) }
                item(key = "r_room_$room") {
                    ClusterRow(cluster = StreamCluster(id = "room_$room", apps = apps), onAppClick = onAppClick)
                }
            }
        }
    }
}

/** Obtainium-style: track any GitHub or GitLab repo that publishes APKs in its releases. */
@Composable
fun OssAddRepoScreen(
    onNavigateTo: (Destination) -> Unit,
    viewModel: OssAddRepoViewModel = hiltViewModel()
) {
    val context = LocalContext.current
    val status by viewModel.status.collectAsStateWithLifecycle()
    val tracked by viewModel.tracked.collectAsStateWithLifecycle()
    var input by rememberSaveable { mutableStateOf("") }

    LaunchedEffect(status) {
        if (status is OssAddRepoViewModel.Status.Added) input = ""
    }

    Scaffold(
        topBar = { TopAppBar(title = stringResource(R.string.oss_add_repo)) }
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .padding(padding)
                .fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(dimensionResource(R.dimen.spacing_small))
        ) {
            item(key = "form") {
                Column(
                    modifier = Modifier.padding(horizontal = dimensionResource(R.dimen.spacing_large)),
                    verticalArrangement = Arrangement.spacedBy(dimensionResource(R.dimen.spacing_small))
                ) {
                    Text(
                        text = stringResource(R.string.oss_add_repo_desc),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(dimensionResource(R.dimen.spacing_small))
                    ) {
                        OutlinedTextField(
                            modifier = Modifier.weight(1f),
                            value = input,
                            onValueChange = { input = it },
                            singleLine = true,
                            label = { Text(stringResource(R.string.oss_repo_url)) },
                            placeholder = { Text("github.com/owner/repo") },
                            keyboardOptions = KeyboardOptions(
                                keyboardType = KeyboardType.Uri,
                                imeAction = ImeAction.Done
                            ),
                            keyboardActions = KeyboardActions(onDone = { viewModel.add(input) })
                        )
                        Button(
                            modifier = Modifier.tvFocusHighlight(),
                            enabled = input.isNotBlank() && status != OssAddRepoViewModel.Status.Checking,
                            onClick = { viewModel.add(input) }
                        ) { Text(stringResource(R.string.oss_add)) }
                    }
                    when (val current = status) {
                        OssAddRepoViewModel.Status.Checking -> Row(
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            CircularProgressIndicator(modifier = Modifier.padding(4.dp))
                            Spacer(Modifier.width(8.dp))
                            Text(stringResource(R.string.oss_checking_repo))
                        }

                        is OssAddRepoViewModel.Status.Added -> Notice(
                            text = stringResource(R.string.oss_repo_added, current.ref.name)
                        )

                        is OssAddRepoViewModel.Status.Failed -> Notice(
                            isError = true,
                            text = stringResource(
                                when (current.reason) {
                                    OssAddRepoViewModel.Status.Reason.INVALID_URL -> R.string.oss_add_invalid
                                    OssAddRepoViewModel.Status.Reason.NOT_FOUND -> R.string.oss_repo_not_found
                                    OssAddRepoViewModel.Status.Reason.NO_APK -> R.string.oss_no_apk_release
                                    OssAddRepoViewModel.Status.Reason.NO_COMPATIBLE_APK -> R.string.oss_no_compatible_apk
                                    OssAddRepoViewModel.Status.Reason.RATE_LIMIT -> R.string.oss_rate_limited_short
                                    OssAddRepoViewModel.Status.Reason.NETWORK -> R.string.oss_network_error
                                }
                            )
                        )

                        OssAddRepoViewModel.Status.Idle -> Unit
                    }
                }
            }

            if (tracked.isNotEmpty()) {
                item(key = "tracked_header") {
                    SectionHeader(title = stringResource(R.string.oss_row_tracked))
                }
                items(items = tracked, key = { it.source.name + it.repo }) { repo ->
                    AuroraListItem(
                        headline = repo.name.ifBlank { repo.repo },
                        supporting = "${repo.source.label} • ${repo.repo}",
                        tertiary = repo.packageName.ifBlank { null },
                        onClick = { onNavigateTo(Destination.AppDetails(viewModel.keyOf(repo))) },
                        leading = {
                            AsyncImage(
                                modifier = Modifier
                                    .padding(4.dp)
                                    .width(dimensionResource(R.dimen.icon_size_small)),
                                model = ImageRequest.Builder(context)
                                    .data(
                                        if (repo.source.name == "GITHUB") {
                                            "https://github.com/${repo.repo.substringBefore('/')}.png?size=96"
                                        } else {
                                            null
                                        }
                                    )
                                    .build(),
                                contentDescription = null
                            )
                        },
                        trailing = {
                            TextButton(
                                modifier = Modifier.tvFocusHighlight(),
                                onClick = { viewModel.remove(repo.repo) }
                            ) { Text(stringResource(R.string.oss_remove)) }
                        }
                    )
                }
            }

            item(key = "examples") {
                Text(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(dimensionResource(R.dimen.spacing_large)),
                    text = stringResource(R.string.oss_add_repo_examples),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}
