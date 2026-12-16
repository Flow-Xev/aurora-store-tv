/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.aurora.store.compose.ui.details

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.dimensionResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aurora.store.R
import com.aurora.store.compose.composable.tvFocusHighlight
import com.aurora.store.compose.navigation.Destination
import com.aurora.store.compose.ui.oss.OssDetailsContent
import com.aurora.store.data.oss.InstalledSource
import com.aurora.store.data.oss.OssSource
import com.aurora.store.viewmodel.oss.OssDetailsViewModel

private const val SOURCE_PLAY = "play"
private const val SOURCE_OSS = "oss"

/**
 * The app details page. Apps that are only on Play open Aurora's normal page. Apps that also
 * (or only) live on GitHub/GitLab get a source chooser on top, with the installed source
 * marked, so one app is always one page no matter where it comes from.
 */
@Composable
fun AppDetailsScreen(
    packageName: String,
    onNavigateTo: (Destination) -> Unit,
    forceSinglePane: Boolean = false
) {
    val ossViewModel: OssDetailsViewModel = hiltViewModel(key = "oss_$packageName")
    val ref = remember(packageName) { ossViewModel.resolve(packageName) }

    if (ref == null) {
        PlayAppDetailsScreen(
            packageName = packageName,
            onNavigateTo = onNavigateTo,
            forceSinglePane = forceSinglePane
        )
        return
    }

    LaunchedEffect(ref) { ossViewModel.bind(ref) }
    val installed by ossViewModel.installed.collectAsStateWithLifecycle()
    ossViewModel.packageTick.collectAsStateWithLifecycle().value
    val playPackage = remember(ref, installed) { ossViewModel.packageOf(ref) }

    var selected by rememberSaveable(packageName) {
        mutableStateOf(
            when {
                playPackage == null -> SOURCE_OSS
                ossViewModel.repository.installedSource(playPackage) == InstalledSource.Play ->
                    SOURCE_PLAY
                else -> SOURCE_OSS
            }
        )
    }
    val current = if (playPackage == null) SOURCE_OSS else selected

    Column(modifier = Modifier.fillMaxSize()) {
        if (playPackage != null) {
            SourceChooser(
                ossSource = ref.source,
                installed = installed,
                selected = current,
                onSelect = { selected = it }
            )
        }
        Box(modifier = Modifier.weight(1f)) {
            if (current == SOURCE_PLAY && playPackage != null) {
                PlayAppDetailsScreen(
                    packageName = playPackage,
                    onNavigateTo = onNavigateTo,
                    forceSinglePane = forceSinglePane
                )
            } else {
                OssDetailsContent(
                    ref = ref,
                    viewModel = ossViewModel,
                    showTopBar = playPackage == null,
                    onNavigateTo = onNavigateTo
                )
            }
        }
    }
}

@Composable
private fun SourceChooser(
    ossSource: OssSource,
    installed: InstalledSource?,
    selected: String,
    onSelect: (String) -> Unit
) {
    Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .statusBarsPadding()
                .padding(
                    horizontal = dimensionResource(R.dimen.spacing_large),
                    vertical = dimensionResource(R.dimen.spacing_xsmall)
                ),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(dimensionResource(R.dimen.spacing_small))
        ) {
            Text(
                text = stringResource(R.string.oss_source_title),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            SourceChip(
                label = stringResource(R.string.oss_source_play),
                isInstalled = installed == InstalledSource.Play,
                selected = selected == SOURCE_PLAY,
                onClick = { onSelect(SOURCE_PLAY) }
            )
            SourceChip(
                label = stringResource(
                    if (ossSource == OssSource.GITHUB) R.string.oss_source_github else R.string.oss_source_gitlab
                ),
                isInstalled = installed is InstalledSource.Oss,
                selected = selected == SOURCE_OSS,
                onClick = { onSelect(SOURCE_OSS) }
            )
            if (installed == InstalledSource.Other) {
                Text(
                    text = stringResource(R.string.oss_installed_other_source),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun SourceChip(label: String, isInstalled: Boolean, selected: Boolean, onClick: () -> Unit) {
    FilterChip(
        modifier = Modifier.tvFocusHighlight(),
        selected = selected,
        onClick = onClick,
        label = {
            Text(
                if (isInstalled) {
                    stringResource(R.string.oss_source_installed, label)
                } else {
                    label
                }
            )
        },
        leadingIcon = if (selected) {
            {
                Icon(
                    modifier = Modifier.size(FilterChipDefaults.IconSize),
                    painter = painterResource(R.drawable.ic_check),
                    contentDescription = null
                )
            }
        } else {
            null
        },
        shape = androidx.compose.foundation.shape.RoundedCornerShape(50)
    )
}
