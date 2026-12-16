/*
 * SPDX-FileCopyrightText: 2026 Aurora OSS
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.aurora.store.compose.ui.search

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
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

private const val RECENT_SEARCHES = "TV_RECENT_SEARCHES"
private val PillShape = RoundedCornerShape(percent = 50)

private enum class VoiceState { Idle, Listening, Error, Unavailable, NoPermission }

/**
 * TV search: one pill bar with a mic, live voice transcription, recent searches and suggestions.
 *
 * Voice uses the box's own speech engine through [SpeechRecognizer] (Jio boxes ship one as a
 * RecognitionService, not as a RECOGNIZE_SPEECH activity), and falls back to any app that
 * answers RECOGNIZE_SPEECH. Remote keys: OK opens the keyboard, Up/Down always leave the field,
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
    var voiceState by remember { mutableStateOf(VoiceState.Idle) }
    var partial by remember { mutableStateOf("") }

    val speechIntent = remember {
        Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            .putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.packageName)
            .putExtra(RecognizerIntent.EXTRA_PROMPT, context.getString(R.string.search_voice_listening))
    }
    val engineAvailable = remember {
        runCatching { SpeechRecognizer.isRecognitionAvailable(context) }.getOrDefault(false)
    }
    val activityAvailable = remember {
        speechIntent.resolveActivity(context.packageManager) != null
    }

    val activityLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val text = result.data
            ?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
            ?.firstOrNull()
        if (text.isNullOrBlank()) voiceState = VoiceState.Error else {
            voiceState = VoiceState.Idle
            search(text)
        }
    }

    fun launchActivityFallback(): Boolean {
        if (!activityAvailable) return false
        return runCatching { activityLauncher.launch(speechIntent) }.isSuccess
    }

    val recognizer = remember {
        if (engineAvailable) runCatching { SpeechRecognizer.createSpeechRecognizer(context) }.getOrNull()
        else null
    }
    DisposableEffect(recognizer) {
        recognizer?.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                voiceState = VoiceState.Listening
            }
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onEvent(eventType: Int, params: Bundle?) {}

            override fun onPartialResults(partialResults: Bundle?) {
                partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()?.takeIf { it.isNotBlank() }?.let { partial = it }
            }

            override fun onResults(results: Bundle?) {
                val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                partial = ""
                if (text.isNullOrBlank()) {
                    voiceState = VoiceState.Error
                } else {
                    voiceState = VoiceState.Idle
                    search(text)
                }
            }

            override fun onError(error: Int) {
                partial = ""
                // The engine refused us (busy, not allowed, no client): try a voice app instead
                val engineProblem = error == SpeechRecognizer.ERROR_CLIENT ||
                    error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY ||
                    error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ||
                    error == SpeechRecognizer.ERROR_SERVER
                voiceState = if (engineProblem && launchActivityFallback()) {
                    VoiceState.Idle
                } else if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
                    VoiceState.NoPermission
                } else {
                    VoiceState.Error
                }
            }
        })
        onDispose { runCatching { recognizer?.destroy() } }
    }

    fun startEngine() {
        val r = recognizer ?: return
        partial = ""
        voiceState = VoiceState.Listening
        runCatching { r.startListening(speechIntent) }.onFailure {
            voiceState = if (launchActivityFallback()) VoiceState.Idle else VoiceState.Error
        }
    }

    val micPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) startEngine()
        else if (!launchActivityFallback()) voiceState = VoiceState.NoPermission
    }

    fun startVoice() {
        if (voiceState == VoiceState.Listening) {
            runCatching { recognizer?.stopListening() }
            return
        }
        keyboard?.hide()
        when {
            recognizer != null -> {
                val granted = ContextCompat.checkSelfPermission(
                    context, Manifest.permission.RECORD_AUDIO
                ) == PackageManager.PERMISSION_GRANTED
                if (granted) startEngine() else micPermission.launch(Manifest.permission.RECORD_AUDIO)
            }
            launchActivityFallback() -> voiceState = VoiceState.Idle
            else -> voiceState = VoiceState.Unavailable
        }
    }

    // ---- UI ----
    val colors = MaterialTheme.colorScheme
    val listening = voiceState == VoiceState.Listening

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
                            partial.ifBlank { stringResource(R.string.search_voice_listening) }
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

        // Live voice status line
        val status = when (voiceState) {
            VoiceState.Listening -> partial.ifBlank { stringResource(R.string.search_voice_listening) }
            VoiceState.Error -> stringResource(R.string.search_voice_retry)
            VoiceState.Unavailable -> stringResource(R.string.search_voice_none)
            VoiceState.NoPermission -> stringResource(R.string.search_voice_permission)
            VoiceState.Idle -> ""
        }
        AnimatedVisibility(visible = status.isNotEmpty()) {
            Text(
                text = status,
                modifier = Modifier.padding(start = 20.dp),
                style = MaterialTheme.typography.titleSmall,
                color = if (listening) colors.primary else colors.error
            )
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
