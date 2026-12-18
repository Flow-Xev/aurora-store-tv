/*
 * SPDX-FileCopyrightText: 2026 Aurora OSS
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.aurora.store.compose.ui.search

import android.Manifest
import android.content.pm.PackageManager
import android.speech.RecognizerIntent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AssistChipDefaults
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.aurora.gplayapi.api.SearchSuggestion
import com.aurora.store.R
import com.aurora.store.compose.composable.SearchSuggestionListItem
import com.aurora.store.util.Preferences
import com.aurora.store.util.save
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest

private const val RECENT_SEARCHES = "TV_RECENT_SEARCHES"
private val PillShape = RoundedCornerShape(percent = 50)

/**
 * TV search: one pill bar with a mic, live voice transcription, recent searches and suggestions.
 *
 * Voice is handled by [TvVoiceSearch]: each installed RecognitionService picked explicitly,
 * then a RECOGNIZE_SPEECH app, then a mic level test, with the exact error shown on screen. Remote keys: OK opens the keyboard, Up/Down always leave the field,
 * and the remote's Search / Assistant key starts voice when the system passes it through.
 */
@Composable
internal fun TvSearchBar(
    state: TextFieldState,
    suggestions: List<SearchSuggestion>,
    onSearch: (String) -> Unit
) {
    val context = LocalContext.current
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val fieldFocus = remember { FocusRequester() }
    var fieldFocused by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        if (state.text.isEmpty()) runCatching { fieldFocus.requestFocus() }
    }

    var recents by remember {
        mutableStateOf(
            Preferences.getString(context, RECENT_SEARCHES).lines().filter { it.isNotBlank() }
        )
    }

    fun search(query: String) {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return
        state.setTextAndPlaceCursorAtEnd(trimmed)
        recents = (listOf(trimmed) + recents.filterNot { it.equals(trimmed, true) }).take(8)
        context.save(RECENT_SEARCHES, recents.joinToString("\n"))
        keyboard?.hide()
        onSearch(trimmed)
    }

    // ---- Voice ----
    val voice = remember { TvVoiceSearch(context) }
    voice.onText = { text -> search(text) }

    val activityLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val text = result.data
            ?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
            ?.firstOrNull()
        voice.onActivityResult(text, result.resultCode)
    }
    voice.startPlain = { intent ->
        runCatching { context.startActivity(intent) }.isSuccess
    }
    // Mic Bridge types the spoken words into this field; submit them once they settle
    LaunchedEffect(voice, state) {
        snapshotFlow { state.text.toString() }
            .collectLatest { text ->
                if (voice.awaitingBridge && text.isNotBlank()) {
                    delay(700)
                    voice.bridgeDelivered()
                    search(text)
                }
            }
    }
    voice.launchActivity = { intent ->
        intent.resolveActivity(context.packageManager) != null &&
            runCatching { activityLauncher.launch(intent) }.isSuccess
    }
    DisposableEffect(voice) {
        onDispose { voice.dispose() }
    }

    val micPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) voice.begin() else voice.permissionDenied()
    }

    fun startVoice() {
        if (voice.busy) {
            voice.toggle()
            return
        }
        keyboard?.hide()
        if (voice.engine == VoiceEngine.MicBridge || voice.engine == VoiceEngine.Auto) {
            // Mic Bridge types into the field: start empty and focused
            state.setTextAndPlaceCursorAtEnd("")
            runCatching { fieldFocus.requestFocus() }
        }
        val granted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (granted) voice.begin() else micPermission.launch(Manifest.permission.RECORD_AUDIO)
    }

    // ---- UI ----
    val colors = MaterialTheme.colorScheme
    val listening = voice.busy

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 48.dp, end = 48.dp, top = 12.dp, bottom = 4.dp)
            .onPreviewKeyEvent {
                if (it.type == KeyEventType.KeyUp &&
                    (it.key == Key.Search || it.key == Key.VoiceAssist || it.key == Key.Assist)
                ) {
                    startVoice(); true
                } else {
                    false
                }
            },
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Text(
            text = stringResource(R.string.search_tv_title),
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.SemiBold,
            color = colors.onSurface
        )

        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            OutlinedTextField(
                state = state,
                modifier = Modifier
                    .weight(1f)
                    .scale(if (fieldFocused) 1.02f else 1f)
                    .focusRequester(fieldFocus)
                    .onFocusChanged { fieldFocused = it.isFocused }
                    .onPreviewKeyEvent {
                        val down = it.type == KeyEventType.KeyDown
                        when (it.key) {
                            Key.DirectionDown -> {
                                if (down) focusManager.moveFocus(FocusDirection.Down)
                                true
                            }
                            Key.DirectionUp -> {
                                if (down) focusManager.moveFocus(FocusDirection.Up)
                                true
                            }
                            Key.DirectionRight -> {
                                if (state.selection.end < state.text.length) {
                                    false
                                } else {
                                    if (down) focusManager.moveFocus(FocusDirection.Right)
                                    true
                                }
                            }
                            Key.DirectionCenter, Key.Enter, Key.NumPadEnter -> {
                                if (!down) keyboard?.show()
                                true
                            }
                            else -> false
                        }
                    },
                shape = PillShape,
                lineLimits = TextFieldLineLimits.SingleLine,
                textStyle = MaterialTheme.typography.titleMedium,
                placeholder = {
                    Text(
                        text = if (listening) {
                            voice.partial.ifBlank { stringResource(R.string.search_voice_listening) }
                        } else {
                            stringResource(R.string.search_hint)
                        },
                        style = MaterialTheme.typography.titleMedium
                    )
                },
                leadingIcon = {
                    Icon(
                        painter = painterResource(R.drawable.ic_round_search),
                        contentDescription = null,
                        tint = if (fieldFocused) colors.primary else colors.onSurfaceVariant
                    )
                },
                trailingIcon = {
                    if (state.text.isNotEmpty()) {
                        IconButton(
                            onClick = {
                                state.setTextAndPlaceCursorAtEnd("")
                                runCatching { fieldFocus.requestFocus() }
                            }
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_cancel),
                                contentDescription = stringResource(R.string.search_clear)
                            )
                        }
                    }
                },
                colors = OutlinedTextFieldDefaults.colors(
                    focusedContainerColor = colors.surfaceContainerHighest,
                    unfocusedContainerColor = colors.surfaceContainerHigh,
                    focusedBorderColor = colors.primary,
                    unfocusedBorderColor = colors.surfaceContainerHigh
                ),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                onKeyboardAction = {
                    search(state.text.toString())
                    focusManager.moveFocus(FocusDirection.Down)
                }
            )

            MicButton(listening = listening, onClick = { startVoice() })
        }

        // Live voice status line: partial transcript, engine status or the exact error
        val status = if (voice.listening && voice.partial.isNotBlank()) voice.partial else voice.status
        AnimatedVisibility(visible = status.isNotEmpty() || voice.busy) {
            Column(
                modifier = Modifier.padding(start = 20.dp, end = 20.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                if (status.isNotEmpty()) {
                    Text(
                        text = status,
                        style = MaterialTheme.typography.titleSmall,
                        color = if (voice.isError) colors.error else colors.primary
                    )
                }
                val level = voice.level
                if (voice.busy && level >= 0f) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth(0.5f)
                            .height(8.dp)
                            .background(colors.surfaceContainerHighest, PillShape)
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth(level.coerceIn(0.02f, 1f))
                                .height(8.dp)
                                .background(colors.primary, PillShape)
                        )
                    }
                }
            }
        }

        // Voice engine setting: Auto picks the built-in offline engine when no Google recognizer exists
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = "Voice engine",
                style = MaterialTheme.typography.labelLarge,
                color = colors.onSurfaceVariant,
                modifier = Modifier.padding(end = 12.dp)
            )
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                VoiceEngine.entries.forEach { option ->
                    FilterChip(
                        selected = voice.engine == option,
                        onClick = { voice.selectEngine(option) },
                        label = { Text(option.label) },
                        shape = PillShape
                    )
                }
            }
        }

        if (state.text.isEmpty() && recents.isNotEmpty()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = stringResource(R.string.search_recent),
                    style = MaterialTheme.typography.labelLarge,
                    color = colors.onSurfaceVariant,
                    modifier = Modifier.padding(end = 12.dp)
                )
                LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    items(recents) { recent ->
                        AssistChip(
                            onClick = { search(recent) },
                            label = { Text(recent) },
                            shape = PillShape,
                            leadingIcon = {
                                Icon(
                                    painter = painterResource(R.drawable.ic_history),
                                    contentDescription = null,
                                    modifier = Modifier.size(AssistChipDefaults.IconSize)
                                )
                            }
                        )
                    }
                    item {
                        TextButton(
                            onClick = {
                                recents = emptyList()
                                context.save(RECENT_SEARCHES, "")
                                runCatching { fieldFocus.requestFocus() }
                            }
                        ) { Text(stringResource(R.string.search_clear_history)) }
                    }
                }
            }
        }

        if (suggestions.isNotEmpty()) {
            Surface(
                shape = RoundedCornerShape(24.dp),
                color = colors.surfaceContainer,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(vertical = 6.dp)) {
                    suggestions.forEach { suggestion ->
                        SearchSuggestionListItem(
                            searchSuggestion = suggestion,
                            onClick = { query -> search(query) },
                            onAction = { query -> state.setTextAndPlaceCursorAtEnd(query.trim()) }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun MicButton(listening: Boolean, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    var focused by remember { mutableStateOf(false) }
    val pulse = rememberInfiniteTransition(label = "mic")
    val ring by pulse.animateFloat(
        initialValue = 1f,
        targetValue = 1.35f,
        animationSpec = infiniteRepeatable(tween(700), RepeatMode.Reverse),
        label = "ring"
    )
    Box(contentAlignment = Alignment.Center, modifier = Modifier.size(72.dp)) {
        if (listening) {
            Box(
                modifier = Modifier
                    .size(56.dp)
                    .scale(ring)
                    .background(colors.primary.copy(alpha = 0.25f), CircleShape)
            )
        }
        FilledIconButton(
            onClick = onClick,
            modifier = Modifier
                .size(56.dp)
                .scale(if (focused) 1.12f else 1f)
                .onFocusChanged { focused = it.isFocused }
                .then(
                    if (focused) Modifier.border(BorderStroke(3.dp, colors.onPrimaryContainer), CircleShape)
                    else Modifier
                ),
            shape = CircleShape,
            colors = IconButtonDefaults.filledIconButtonColors(
                containerColor = if (listening) colors.error else colors.primary,
                contentColor = if (listening) colors.onError else colors.onPrimary
            )
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_mic),
                contentDescription = stringResource(R.string.search_voice)
            )
        }
    }
}
