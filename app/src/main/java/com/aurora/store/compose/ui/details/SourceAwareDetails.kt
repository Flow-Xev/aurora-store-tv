/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.aurora.store.compose.ui.details

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.unit.dp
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

    if (current == SOURCE_PLAY && playPackage != null) {
        Box(modifier = Modifier.fillMaxSize()) {
            PlayAppDetailsScreen(
                packageName = playPackage,
                onNavigateTo = onNavigateTo,
                forceSinglePane = forceSinglePane
            )
            SwitchPill(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .navigationBarsPadding()
                    .padding(dimensionResource(R.dimen.spacing_large)),
                label = stringResource(R.string.oss_oss_version, ref.source.label),
                onClick = { selected = SOURCE_OSS }
            )
        }
    } else {
        OssDetailsContent(
            ref = ref,
            viewModel = ossViewModel,
            showTopBar = true,
            onNavigateTo = onNavigateTo,
            onPlayVersion = if (playPackage != null) {
                { selected = SOURCE_PLAY }
            } else {
                null
            }
        )
    }
}

/** Small pill to hop back to the open-source build from Play's page. */
@Composable
private fun SwitchPill(modifier: Modifier, label: String, onClick: () -> Unit) {
    Surface(
        modifier = modifier.tvFocusHighlight(),
        onClick = onClick,
        shape = RoundedCornerShape(50),
        color = MaterialTheme.colorScheme.secondaryContainer,
        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
        tonalElevation = 3.dp,
        shadowElevation = 4.dp
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Icon(
                modifier = Modifier.size(16.dp),
                painter = painterResource(R.drawable.ic_code),
                contentDescription = null
            )
            Text(text = label, style = MaterialTheme.typography.labelLarge)
        }
    }
}
