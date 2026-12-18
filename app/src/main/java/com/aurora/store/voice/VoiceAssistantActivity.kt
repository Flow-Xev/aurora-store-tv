/*
 * SPDX-FileCopyrightText: 2026 Aurora OSS
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.aurora.store.voice

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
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
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material3.AssistChip
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import com.aurora.store.R
import com.aurora.store.compose.theme.AuroraTheme
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest

/**
 * Aurora Voice: a full-screen assistant driven by the remote's mic through Jio voice + Mic Bridge.
 * Mic Bridge types what was heard into this screen's field; [VoiceCommands] acts on it (open
 * apps, YouTube, search inside apps, settings, volume, media keys, "install X" in Aurora).
 */
class VoiceAssistantActivity : ComponentActivity() {

    /** Bumped on every (re)entry so the screen starts listening again. */
    private var listenTick by mutableStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) listenTick++
        setContent { AuroraTheme { AssistantScreen(listenTick) } }
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        listenTick++
    }
}

private data class Turn(val heard: String, val reply: String)

@Composable
private fun AssistantScreen(listenTick: Int) {
    val context = LocalContext.current
    val keyboard = LocalSoftwareKeyboardController.current
    val colors = MaterialTheme.colorScheme
    val field = rememberTextFieldState()
    val fieldFocus = remember { FocusRequester() }
    val voice = remember { com.aurora.store.compose.ui.search.TvVoiceSearch(context) }
    val turns = remember { mutableStateListOf<Turn>() }
    var reply by remember { mutableStateOf("") }

    fun runCommand(spoken: String) {
        val text = spoken.trim()
        if (text.isEmpty()) return
        val outcome = VoiceCommands.run(context, text, allowSearchInAurora = true)
        reply = outcome?.reply ?: "Sorry, I didn't get that."
        turns.add(0, Turn(text, reply))
        if (turns.size > 6) turns.removeAt(turns.lastIndex)
        field.setTextAndPlaceCursorAtEnd("")
    }

    fun listen() {
        if (voice.busy) {
            voice.cancel()
            return
        }
        keyboard?.hide()
        field.setTextAndPlaceCursorAtEnd("")
        reply = ""
        runCatching { fieldFocus.requestFocus() }
        voice.begin()
    }

    // Start listening when opened (and each time it is opened again)
    LaunchedEffect(listenTick) {
        if (listenTick > 0) {
            delay(400)
            listen()
        }
    }

    // Mic Bridge types the words into the field; run them once they settle
    LaunchedEffect(voice, field) {
        snapshotFlow { field.text.toString() }
            .collectLatest { text ->
                if (voice.awaitingBridge && text.isNotBlank()) {
                    delay(700)
                    voice.bridgeDelivered()
                    runCommand(text)
                }
            }
    }
    DisposableEffect(voice) { onDispose { voice.dispose() } }

    Surface(color = colors.surface, modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 64.dp, vertical = 36.dp)
                .onPreviewKeyEvent {
                    if (it.type == KeyEventType.KeyUp &&
                        (it.key == Key.Search || it.key == Key.VoiceAssist || it.key == Key.Assist)
                    ) {
                        listen(); true
                    } else {
                        false
                    }
                },
            verticalArrangement = Arrangement.spacedBy(18.dp)
        ) {
            Text(
                text = stringResource(R.string.voice_assistant_title),
                style = MaterialTheme.typography.headlineMedium,
                fontWeight = FontWeight.SemiBold,
                color = colors.onSurface
            )

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(20.dp)
            ) {
                BigMic(listening = voice.busy, onClick = { listen() })
                OutlinedTextField(
                    state = field,
                    modifier = Modifier
                        .weight(1f)
                        .focusRequester(fieldFocus)
                        .onPreviewKeyEvent {
                            if ((it.key == Key.DirectionCenter || it.key == Key.Enter) &&
                                it.type == KeyEventType.KeyUp
                            ) {
                                if (field.text.isBlank()) keyboard?.show() else runCommand(field.text.toString())
                                true
                            } else {
                                false
                            }
                        },
                    shape = RoundedCornerShape(percent = 50),
                    lineLimits = TextFieldLineLimits.SingleLine,
                    textStyle = MaterialTheme.typography.titleLarge,
                    placeholder = {
                        Text(
                            text = if (voice.busy) "Listening…" else "Say or type a command",
                            style = MaterialTheme.typography.titleLarge
                        )
                    },
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedContainerColor = colors.surfaceContainerHighest,
                        unfocusedContainerColor = colors.surfaceContainerHigh,
                        focusedBorderColor = colors.primary,
                        unfocusedBorderColor = colors.surfaceContainerHigh
                    ),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
                    onKeyboardAction = { runCommand(field.text.toString()) }
                )
            }

            val status = voice.status.ifEmpty { reply }
            if (status.isNotEmpty()) {
                Text(
                    text = status,
                    style = MaterialTheme.typography.headlineSmall,
                    color = if (voice.isError) colors.error else colors.primary
                )
            }

            Text(
                text = "Try",
                style = MaterialTheme.typography.labelLarge,
                color = colors.onSurfaceVariant
            )
            LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                items(VoiceCommands.EXAMPLES) { example ->
                    AssistChip(
                        onClick = { runCommand(example.substringBefore(" /")) },
                        label = { Text(example) },
                        shape = RoundedCornerShape(percent = 50)
                    )
                }
            }

            if (turns.isNotEmpty()) {
                Surface(
                    shape = RoundedCornerShape(24.dp),
                    color = colors.surfaceContainer,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(horizontal = 24.dp, vertical = 14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        turns.forEach { turn ->
                            Text(
                                text = "“${turn.heard}”  →  ${turn.reply}",
                                style = MaterialTheme.typography.bodyLarge,
                                color = colors.onSurface
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun BigMic(listening: Boolean, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    var focused by remember { mutableStateOf(false) }
    val pulse = rememberInfiniteTransition(label = "mic")
    val ring by pulse.animateFloat(
        initialValue = 1f,
        targetValue = 1.3f,
        animationSpec = infiniteRepeatable(tween(700), RepeatMode.Reverse),
        label = "ring"
    )
    Box(contentAlignment = Alignment.Center, modifier = Modifier.size(104.dp)) {
        if (listening) {
            Box(
                modifier = Modifier
                    .size(80.dp)
                    .scale(ring)
                    .background(colors.primary.copy(alpha = 0.25f), CircleShape)
            )
        }
        FilledIconButton(
            onClick = onClick,
            modifier = Modifier
                .size(80.dp)
                .scale(if (focused) 1.1f else 1f)
                .onFocusChanged { focused = it.isFocused }
                .then(
                    if (focused) {
                        Modifier.border(BorderStroke(3.dp, colors.onPrimaryContainer), CircleShape)
                    } else {
                        Modifier
                    }
                ),
            shape = CircleShape,
            colors = IconButtonDefaults.filledIconButtonColors(
                containerColor = if (listening) colors.error else colors.primary,
                contentColor = if (listening) colors.onError else colors.onPrimary
            )
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_mic),
                contentDescription = stringResource(R.string.voice_assistant_open),
                modifier = Modifier.size(40.dp)
            )
        }
    }
}
