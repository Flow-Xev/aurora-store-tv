/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.aurora.store.compose.ui.oss

import android.content.ActivityNotFoundException
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.background
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import com.aurora.gplayapi.model.StreamCluster
import com.aurora.store.compose.composable.ClusterRow
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.dimensionResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import coil3.request.crossfade
import com.aurora.extensions.toast
import com.aurora.store.R
import com.aurora.store.compose.composable.ContainedLoadingIndicator
import com.aurora.store.compose.composable.Placeholder
import com.aurora.store.compose.composable.SectionHeader
import com.aurora.store.compose.composable.SourceLabel
import com.aurora.store.compose.composable.TopAppBar
import com.aurora.store.compose.composable.tvFocusHighlight
import com.aurora.store.compose.navigation.Destination
import com.aurora.store.data.oss.InstalledSource
import com.aurora.store.data.oss.OssApp
import com.aurora.store.data.oss.OssError
import com.aurora.store.data.oss.OssRef
import com.aurora.store.data.oss.OssSource
import com.aurora.store.data.oss.OssTask
import com.aurora.store.data.oss.OssText
import com.aurora.store.util.CommonUtil
import com.aurora.store.util.PackageUtil
import com.aurora.store.viewmodel.oss.OssAction
import com.aurora.store.viewmodel.oss.OssDetailsState
import com.aurora.store.viewmodel.oss.OssDetailsViewModel
import java.text.DateFormat
import java.util.Date

/** Topics that say nothing about what an app does. */
private val BORING_TOPICS = setOf(
    "android", "android-tv", "androidtv", "android-app", "android-application", "kotlin", "java",
    "apk", "tv", "app", "open-source", "opensource", "foss", "hacktoberfest", "jetpack-compose"
)

/** Details of an app built from its GitHub/GitLab releases. */
@Composable
fun OssDetailsContent(
    ref: OssRef,
    viewModel: OssDetailsViewModel,
    showTopBar: Boolean = true,
    onNavigateTo: (Destination) -> Unit = {},
    onPlayVersion: (() -> Unit)? = null
) {
    val state by viewModel.state.collectAsStateWithLifecycle()

    Scaffold(
        topBar = { if (showTopBar) TopAppBar(title = ref.name) }
    ) { padding ->
        when (val current = state) {
            OssDetailsState.Loading -> ContainedLoadingIndicator(Modifier.padding(padding))

            is OssDetailsState.Error -> Placeholder(
                modifier = Modifier.padding(padding),
                painter = painterResource(R.drawable.ic_refresh),
                message = when (current.kind) {
                    OssDetailsState.Error.Kind.RATE_LIMIT -> stringResource(
                        R.string.oss_rate_limited,
                        DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(current.resetAtMillis))
                    )
                    OssDetailsState.Error.Kind.NOT_FOUND -> stringResource(R.string.oss_repo_not_found)
                    OssDetailsState.Error.Kind.NETWORK -> stringResource(R.string.oss_network_error)
                },
                actionLabel = stringResource(R.string.action_retry),
                onAction = { viewModel.load() }
            )

            is OssDetailsState.Loaded -> LoadedContent(
                modifier = Modifier.padding(padding),
                app = current.app,
                viewModel = viewModel,
                onNavigateTo = onNavigateTo,
                onPlayVersion = onPlayVersion
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LoadedContent(
    modifier: Modifier,
    app: OssApp,
    viewModel: OssDetailsViewModel,
    onNavigateTo: (Destination) -> Unit,
    onPlayVersion: (() -> Unit)?
) {
    val context = LocalContext.current
    val tasks by viewModel.tasks.collectAsStateWithLifecycle()
    val installed by viewModel.installed.collectAsStateWithLifecycle()
    val selectedAsset by viewModel.selectedAsset.collectAsStateWithLifecycle()
    viewModel.packageTick.collectAsStateWithLifecycle().value
    val task = tasks[app.ref.key]
    val packageName = viewModel.packageOf(app.ref)
    val installedVersion = viewModel.installedVersion(packageName)
    val action = viewModel.actionFor(app)
    val release = app.release
    val spacing = dimensionResource(R.dimen.spacing_large)
    val related by viewModel.related.collectAsStateWithLifecycle()
    val fromMaker by viewModel.fromMaker.collectAsStateWithLifecycle()
    val shelfApp = remember(app.ref) { viewModel.shelfApp(app.ref) }
    val art = shelfApp?.art
    val banner = art?.feature?.ifBlank { null } ?: art?.banner?.ifBlank { null }
    val shots = art?.shots.orEmpty().filter { it.isNotBlank() }
    val stars = app.info?.stars?.takeIf { it > 0 } ?: shelfApp?.stars?.takeIf { it > 0 }
    val topics = (app.info?.topics.orEmpty() + shelfApp?.topics.orEmpty())
        .map { it.lowercase() }
        .filterNot { it in BORING_TOPICS }
        .distinct()
        .take(8)
    val maker = shelfApp?.maker?.ifBlank { null } ?: app.ref.owner.substringAfterLast('/')
    val openApp: (com.aurora.gplayapi.model.App) -> Unit = {
        onNavigateTo(Destination.AppDetails(it.packageName))
    }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(dimensionResource(R.dimen.spacing_small))
    ) {
        if (banner != null) {
            item(key = "banner") {
                AsyncImage(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = spacing)
                        .aspectRatio(16f / 6f)
                        .clip(RoundedCornerShape(dimensionResource(R.dimen.radius_large))),
                    model = ImageRequest.Builder(context).data(banner).crossfade(true).build(),
                    contentDescription = null,
                    contentScale = ContentScale.Crop
                )
            }
        }

        item(key = "header") {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = spacing, vertical = dimensionResource(R.dimen.spacing_small)),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(spacing)
            ) {
                AsyncImage(
                    modifier = Modifier
                        .requiredSize(dimensionResource(R.dimen.icon_size_avatar))
                        .clip(RoundedCornerShape(dimensionResource(R.dimen.radius_large))),
                    model = ImageRequest.Builder(context).data(app.iconUrl).crossfade(true).build(),
                    contentDescription = null,
                    contentScale = ContentScale.Crop
                )
                Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(
                        text = app.ref.name,
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = maker,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.primary,
                        maxLines = 1
                    )
                    shelfApp?.description?.takeIf { it.isNotBlank() && it.length < 140 }?.let {
                        Text(
                            text = it,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        SourceLabel(text = stringResource(R.string.oss_tag, app.ref.source.label))
                        stars?.let {
                            Text(
                                text = "★ " + OssText.compact(it),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        }

        item(key = "actions") {
            Column(
                modifier = Modifier.padding(horizontal = spacing),
                verticalArrangement = Arrangement.spacedBy(dimensionResource(R.dimen.spacing_small))
            ) {
                ActionRow(
                    app = app,
                    task = task,
                    action = action,
                    installedVersion = installedVersion,
                    installedSource = installed,
                    onInstall = { viewModel.install(app) },
                    onCancel = { viewModel.cancel(app) },
                    onDismiss = { viewModel.dismissTask(app) },
                    onInstallAgain = {
                        if (!viewModel.installAgain(app)) viewModel.install(app)
                    },
                    onOpen = {
                        try {
                            val intent = PackageUtil.getLaunchIntent(context, packageName)
                            if (intent == null) {
                                context.toast(R.string.unable_to_open)
                            } else {
                                context.startActivity(intent)
                            }
                        } catch (_: ActivityNotFoundException) {
                            context.toast(R.string.unable_to_open)
                        }
                    }
                )
                if (onPlayVersion != null && task == null) {
                    TextButton(modifier = Modifier.tvFocusHighlight(), onClick = onPlayVersion) {
                        Icon(
                            modifier = Modifier.size(18.dp),
                            painter = painterResource(R.drawable.ic_apps),
                            contentDescription = null
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.oss_play_version))
                    }
                }
                if (installed != null && installed !is InstalledSource.Oss && task == null) {
                    Notice(text = stringResource(R.string.oss_other_source_notice, app.ref.source.label))
                }
                if (app.info?.archived == true) {
                    Notice(text = stringResource(R.string.oss_archived_notice))
                }
            }
        }

        item(key = "facts") {
            LazyRow(
                contentPadding = PaddingValues(horizontal = spacing),
                horizontalArrangement = Arrangement.spacedBy(dimensionResource(R.dimen.spacing_xlarge))
            ) {
                stars?.let { item { Fact(stringResource(R.string.oss_stars), "★ " + OssText.compact(it)) } }
                item { Fact(stringResource(R.string.oss_latest_version), release?.tag ?: "—") }
                if (release != null && release.publishedAt.isNotBlank()) {
                    item { Fact(stringResource(R.string.oss_released), OssText.date(release.publishedAt)) }
                }
                selectedAsset?.size?.takeIf { it > 0 }?.let {
                    item { Fact(stringResource(R.string.oss_download_size), CommonUtil.addSiPrefix(it)) }
                }
                shelfApp?.downloads?.takeIf { it > 0 }?.let {
                    item { Fact(stringResource(R.string.oss_downloads), OssText.compact(it.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())) }
                }
                shelfApp?.licence?.takeIf { it.isNotBlank() && it != "NOASSERTION" }?.let {
                    item { Fact(stringResource(R.string.oss_licence), it) }
                }
                installedVersion?.let { item { Fact(stringResource(R.string.oss_installed_version), it) } }
            }
        }

        if (shots.isNotEmpty()) {
            item(key = "shots") {
                LazyRow(
                    contentPadding = PaddingValues(horizontal = spacing),
                    horizontalArrangement = Arrangement.spacedBy(dimensionResource(R.dimen.spacing_small))
                ) {
                    items(shots.take(10)) { shot ->
                        AsyncImage(
                            modifier = Modifier
                                .height(170.dp)
                                .aspectRatio(16f / 9f)
                                .clip(RoundedCornerShape(dimensionResource(R.dimen.radius_medium))),
                            model = ImageRequest.Builder(context).data(shot).crossfade(true).build(),
                            contentDescription = null,
                            contentScale = ContentScale.Crop
                        )
                    }
                }
            }
        }

        if (topics.isNotEmpty()) {
            item(key = "topics") {
                FlowRow(
                    modifier = Modifier.padding(horizontal = spacing),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    topics.forEach { topic ->
                        Text(
                            modifier = Modifier
                                .clip(RoundedCornerShape(50))
                                .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                                .padding(horizontal = 10.dp, vertical = 4.dp),
                            text = topic.replace('-', ' '),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }

        val about = app.ref.description.ifBlank { app.info?.description.orEmpty() }
            .ifBlank { app.readme }
        if (about.isNotBlank()) {
            item(key = "about_header") { SectionHeader(title = stringResource(R.string.oss_about)) }
            item(key = "about") {
                Text(
                    modifier = Modifier.padding(horizontal = spacing),
                    text = about,
                    style = MaterialTheme.typography.bodyMedium
                )
                if (app.readme.isNotBlank() && about != app.readme) {
                    Spacer(Modifier.size(4.dp))
                }
            }
        }

        if (release != null && release.notes.isNotBlank()) {
            item(key = "changelog_header") {
                SectionHeader(title = stringResource(R.string.oss_whats_new, release.tag))
            }
            item(key = "changelog") { Changelog(text = OssText.plain(release.notes)) }
        }

        val assets = viewModel.compatibleAssets(app)
        if (assets.size > 1) {
            item(key = "files_header") {
                SectionHeader(
                    title = stringResource(R.string.oss_files),
                    subtitle = stringResource(R.string.oss_files_desc)
                )
            }
            assets.forEach { asset ->
                item(key = "file_${asset.name}") {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { viewModel.selectAsset(asset) }
                            .padding(horizontal = spacing, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RadioButton(selected = asset == selectedAsset, onClick = null)
                        Spacer(Modifier.width(dimensionResource(R.dimen.spacing_small)))
                        Column(Modifier.weight(1f)) {
                            Text(asset.name, style = MaterialTheme.typography.bodyMedium)
                            if (asset.size > 0) {
                                Text(
                                    CommonUtil.addSiPrefix(asset.size),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            }
        }

        if (release == null) {
            item(key = "no_release") { Notice(text = stringResource(R.string.oss_no_apk_release)) }
        } else if (assets.isEmpty()) {
            item(key = "no_asset") { Notice(text = stringResource(R.string.oss_no_compatible_apk)) }
        }

        if (related.size > 1) {
            item(key = "related_header") {
                SectionHeader(
                    title = stringResource(R.string.oss_related),
                    subtitle = stringResource(R.string.oss_related_desc)
                )
            }
            item(key = "related") {
                ClusterRow(
                    cluster = StreamCluster(id = "related_${app.ref.key}", apps = related),
                    onAppClick = openApp
                )
            }
        }

        if (fromMaker.isNotEmpty()) {
            item(key = "maker_header") {
                SectionHeader(title = stringResource(R.string.oss_more_from, maker))
            }
            item(key = "maker") {
                ClusterRow(
                    cluster = StreamCluster(id = "maker_${app.ref.key}", apps = fromMaker),
                    onAppClick = openApp
                )
            }
        }

        item(key = "source") {
            Text(
                modifier = Modifier.padding(horizontal = spacing, vertical = spacing),
                text = stringResource(
                    R.string.oss_code_link,
                    (app.info?.webUrl ?: app.ref.webUrl).removePrefix("https://")
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun ActionRow(
    app: OssApp,
    task: OssTask?,
    action: OssAction,
    installedVersion: String?,
    installedSource: InstalledSource?,
    onInstall: () -> Unit,
    onCancel: () -> Unit,
    onDismiss: () -> Unit,
    onInstallAgain: () -> Unit,
    onOpen: () -> Unit
) {
    if (task != null) {
        when (task.status) {
            OssTask.Status.DOWNLOADING, OssTask.Status.VERIFYING -> {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = if (task.status == OssTask.Status.VERIFYING) {
                            stringResource(R.string.oss_verifying)
                        } else if (task.total > 0) {
                            stringResource(
                                R.string.oss_downloading_progress,
                                task.progress,
                                CommonUtil.addSiPrefix(task.downloaded),
                                CommonUtil.addSiPrefix(task.total)
                            )
                        } else {
                            stringResource(R.string.oss_downloading)
                        },
                        style = MaterialTheme.typography.bodyMedium
                    )
                    LinearProgressIndicator(
                        progress = { task.progress / 100f },
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedButton(modifier = Modifier.tvFocusHighlight(), onClick = onCancel) {
                        Text(stringResource(R.string.action_cancel))
                    }
                }
            }

            OssTask.Status.INSTALLING -> Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(stringResource(R.string.oss_waiting_install), style = MaterialTheme.typography.bodyMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(dimensionResource(R.dimen.spacing_small))) {
                    Button(modifier = Modifier.tvFocusHighlight(), onClick = onInstallAgain) {
                        Text(stringResource(R.string.oss_install_again))
                    }
                    TextButton(modifier = Modifier.tvFocusHighlight(), onClick = onDismiss) {
                        Text(stringResource(R.string.action_close))
                    }
                }
            }

            OssTask.Status.FAILED -> Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Notice(
                    text = errorText(task.error, app.ref.source),
                    isError = true
                )
                Row(horizontalArrangement = Arrangement.spacedBy(dimensionResource(R.dimen.spacing_small))) {
                    if (task.error != OssError.SIGNATURE_MISMATCH && task.error != OssError.DOWNGRADE &&
                        task.error != OssError.WRONG_PACKAGE
                    ) {
                        Button(modifier = Modifier.tvFocusHighlight(), onClick = onInstall) {
                            Text(stringResource(R.string.action_retry))
                        }
                    }
                    TextButton(modifier = Modifier.tvFocusHighlight(), onClick = onDismiss) {
                        Text(stringResource(R.string.action_close))
                    }
                    if (action == OssAction.Open || action == OssAction.Update) {
                        OutlinedButton(modifier = Modifier.tvFocusHighlight(), onClick = onOpen) {
                            Text(stringResource(R.string.action_open))
                        }
                    }
                }
            }
        }
        return
    }

    Row(
        horizontalArrangement = Arrangement.spacedBy(dimensionResource(R.dimen.spacing_small)),
        verticalAlignment = Alignment.CenterVertically
    ) {
        when (action) {
            OssAction.Install -> Button(modifier = Modifier.tvFocusHighlight(), onClick = onInstall) {
                Icon(painterResource(R.drawable.ic_install), contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.oss_install_from, app.ref.source.label))
            }

            OssAction.Update -> {
                Button(modifier = Modifier.tvFocusHighlight(), onClick = onInstall) {
                    Icon(painterResource(R.drawable.ic_updates), contentDescription = null)
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.oss_update_from, app.ref.source.label))
                }
                OutlinedButton(modifier = Modifier.tvFocusHighlight(), onClick = onOpen) {
                    Text(stringResource(R.string.action_open))
                }
            }

            OssAction.Open -> Button(modifier = Modifier.tvFocusHighlight(), onClick = onOpen) {
                Text(stringResource(R.string.action_open))
            }

            OssAction.Unavailable -> Text(
                text = stringResource(R.string.oss_not_installable),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        if (installedVersion != null && installedSource is InstalledSource.Oss) {
            Text(
                text = stringResource(R.string.oss_installed_from, installedSource.source.label),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun errorText(error: OssError?, source: OssSource): String = when (error) {
    OssError.SIGNATURE_MISMATCH -> stringResource(R.string.oss_error_signature, source.label)
    OssError.DOWNGRADE -> stringResource(R.string.oss_error_downgrade)
    OssError.WRONG_PACKAGE -> stringResource(R.string.oss_error_wrong_package)
    OssError.CHECKSUM -> stringResource(R.string.oss_error_checksum)
    OssError.NOT_AN_APK -> stringResource(R.string.oss_error_not_apk)
    OssError.INSTALLER -> stringResource(R.string.oss_error_installer)
    OssError.NETWORK, null -> stringResource(R.string.oss_error_network)
}

@Composable
private fun Fact(label: String, value: String) {
    Column {
        Text(
            text = value,
            style = MaterialTheme.typography.titleSmall,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
internal fun Notice(text: String, isError: Boolean = false) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = if (isError) {
                MaterialTheme.colorScheme.errorContainer
            } else {
                MaterialTheme.colorScheme.secondaryContainer
            }
        ),
        shape = RoundedCornerShape(dimensionResource(R.dimen.radius_medium))
    ) {
        Text(
            modifier = Modifier.padding(dimensionResource(R.dimen.spacing_medium)),
            text = text,
            style = MaterialTheme.typography.bodyMedium,
            color = if (isError) {
                MaterialTheme.colorScheme.onErrorContainer
            } else {
                MaterialTheme.colorScheme.onSecondaryContainer
            }
        )
    }
}

@Composable
private fun Changelog(text: String) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    val long = remember(text) { text.length > 600 || text.lines().size > 12 }
    Column(modifier = Modifier.padding(horizontal = dimensionResource(R.dimen.spacing_large))) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodyMedium,
            maxLines = if (expanded || !long) Int.MAX_VALUE else 12,
            overflow = TextOverflow.Ellipsis
        )
        if (long) {
            TextButton(modifier = Modifier.tvFocusHighlight(), onClick = { expanded = !expanded }) {
                Text(stringResource(if (expanded) R.string.oss_show_less else R.string.oss_show_more))
            }
        }
    }
}
