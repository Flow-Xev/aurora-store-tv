/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.aurora.store.compose.composable

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aurora.store.R
import com.aurora.store.compose.composition.LocalUI
import com.aurora.store.compose.composition.UI
import com.aurora.store.data.oss.OssBadge
import com.aurora.store.data.oss.OssIndex

/** "Open source" / "GitHub" / "GitLab" label for apps that have an open-source source. */
@Composable
fun OssSourceBadge(packageName: String, modifier: Modifier = Modifier) {
    val badge = OssIndex.badge(packageName) ?: return
    SourceLabel(
        modifier = modifier,
        text = when (badge) {
            OssBadge.OPEN_SOURCE -> stringResource(R.string.oss_badge_open_source)
            OssBadge.GITHUB -> stringResource(R.string.oss_source_github)
            OssBadge.GITLAB -> stringResource(R.string.oss_source_gitlab)
        }
    )
}

@Composable
fun SourceLabel(text: String, modifier: Modifier = Modifier) {
    Text(
        modifier = modifier
            .clip(RoundedCornerShape(50))
            .background(MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.55f))
            .padding(horizontal = 3.dp, vertical = 0.dp),
        text = text,
        style = MaterialTheme.typography.labelSmall.copy(
            fontSize = 7.5.sp,
            lineHeight = 9.sp,
            letterSpacing = 0.1.sp
        ),
        color = MaterialTheme.colorScheme.onTertiaryContainer.copy(alpha = 0.9f),
        maxLines = 1
    )
}

/**
 * On TV, lifts and outlines the focused element so it is easy to follow from the sofa. Material
 * buttons draw their own ripple instead of Aurora's focus indication, hence this helper.
 */
fun Modifier.tvFocusHighlight(scaleTo: Float = 1.06f): Modifier = composed {
    if (LocalUI.current != UI.TV) return@composed this
    var focused by remember { mutableStateOf(false) }
    val scale by animateFloatAsState(
        targetValue = if (focused) scaleTo else 1f,
        animationSpec = tween(durationMillis = 120),
        label = "tvFocusHighlight"
    )
    val color = MaterialTheme.colorScheme.primary
    this
        .onFocusChanged { focused = it.isFocused || it.hasFocus }
        .graphicsLayer {
            scaleX = scale
            scaleY = scale
        }
        .border(
            width = 3.dp,
            color = if (focused) color else Color.Transparent,
            shape = RoundedCornerShape(50)
        )
}
