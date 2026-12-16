/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.aurora.store.compose.ui.oss

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.dimensionResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import coil3.request.crossfade
import com.aurora.store.R
import com.aurora.store.compose.composable.AuroraListItem
import com.aurora.store.compose.composable.tvFocusHighlight
import com.aurora.store.data.oss.OssTask
import com.aurora.store.data.oss.OssUpdate
import com.aurora.store.util.CommonUtil

/** One open-source update in the Updates screen, next to Play's updates. */
@Composable
fun OssUpdateItem(
    update: OssUpdate,
    task: OssTask?,
    onClick: () -> Unit,
    onUpdate: () -> Unit,
    onCancel: () -> Unit
) {
    val context = LocalContext.current
    val tertiary = buildList {
        add(update.ref.source.label)
        if (update.asset.size > 0) add(CommonUtil.addSiPrefix(update.asset.size))
        if (task?.status == OssTask.Status.FAILED) add(stringResource(R.string.oss_update_failed))
        if (task?.status == OssTask.Status.INSTALLING) add(stringResource(R.string.oss_waiting_install))
    }.joinToString("  •  ")

    AuroraListItem(
        headline = update.ref.name,
        supporting = "${update.installedVersion}  →  ${update.latestVersion}",
        tertiary = tertiary,
        headlineStyle = MaterialTheme.typography.bodyMedium,
        onClick = onClick,
        verticalPadding = dimensionResource(R.dimen.spacing_small),
        leading = {
            AsyncImage(
                modifier = Modifier
                    .requiredSize(dimensionResource(R.dimen.icon_size_medium))
                    .clip(RoundedCornerShape(dimensionResource(R.dimen.radius_medium))),
                model = ImageRequest.Builder(context)
                    .data(update.ref.icon.ifBlank { update.ref.fallbackIcon })
                    .crossfade(true)
                    .build(),
                contentDescription = null,
                contentScale = ContentScale.Crop
            )
        },
        trailing = {
            val active = task != null &&
                (task.status == OssTask.Status.DOWNLOADING || task.status == OssTask.Status.VERIFYING)
            if (active) {
                Box(contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(
                        progress = { task!!.progress / 100f },
                        modifier = Modifier.size(40.dp)
                    )
                    IconButton(modifier = Modifier.tvFocusHighlight(), onClick = onCancel) {
                        Icon(
                            painter = painterResource(R.drawable.ic_cancel),
                            contentDescription = stringResource(R.string.action_cancel)
                        )
                    }
                }
            } else {
                FilledTonalButton(modifier = Modifier.tvFocusHighlight(), onClick = onUpdate) {
                    Text(stringResource(R.string.action_update))
                }
            }
        }
    )
}
