/*
 * Copyright (c) 2026 BoomingMusicDSP Contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */

package com.mardous.booming.ui.screen.dsp

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberSliderState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.mardous.booming.R
import com.mardous.booming.playback.dsp.TransitionCurve
import com.mardous.booming.playback.dsp.TransitionMath
import com.mardous.booming.playback.dsp.TransitionSettings
import com.mardous.booming.ui.component.compose.ButtonGroup
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Solid/tonal ModalBottomSheet configuring Fade & Crossfade transitions for Auto Song Change,
 * Manual Skip, Seek, and Play / Pause. Zero RenderEffect blur (API 26-35 safe).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NativeDspTransitionsSheet(
    settings: TransitionSettings,
    onUpdate: (TransitionSettings) -> Unit,
    onResetDefaults: () -> Unit,
    onDismiss: () -> Unit
) {
    var autoExpanded by remember { mutableStateOf(true) }
    var manualExpanded by remember { mutableStateOf(false) }
    var seekExpanded by remember { mutableStateOf(false) }
    var playPauseExpanded by remember { mutableStateOf(false) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        tonalElevation = 2.dp
    ) {
        LazyColumn(
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            // Sheet Header + Master Toggle
            item {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Fade & Crossfade",
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = "Long-press any ms value to type an exact number",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Spacer(Modifier.width(12.dp))
                    Switch(
                        checked = settings.masterTransitionsEnabled,
                        onCheckedChange = {
                            onUpdate(settings.copy(masterTransitionsEnabled = it))
                        }
                    )
                }
            }

            // Curve Picker
            item {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = "Crossfade Curve",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    ButtonGroup(
                        onSelected = { curve ->
                            onUpdate(settings.copy(curve = curve))
                        },
                        buttonItems = TransitionCurve.entries,
                        buttonTextResolver = { it.label },
                        buttonStateResolver = { it == settings.curve },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }

            // 1. Auto Song Change
            item {
                TransitionSectionCard(
                    title = "Auto Song Change",
                    summary = if (settings.autoCrossfadeEnabled) {
                        "${settings.autoCrossfadeMs} ms" + if (settings.gaplessSameAlbum) " • Gapless album" else ""
                    } else {
                        "Gapless"
                    },
                    checked = settings.autoCrossfadeEnabled,
                    masterEnabled = settings.masterTransitionsEnabled,
                    expanded = autoExpanded,
                    onToggleExpanded = { autoExpanded = !autoExpanded },
                    onCheckedChange = {
                        onUpdate(settings.copy(autoCrossfadeEnabled = it))
                    }
                ) {
                    TransitionMsSliderRow(
                        label = "Crossfade Duration",
                        valueMs = settings.autoCrossfadeMs,
                        minMs = TransitionSettings.AUTO_CROSSFADE_MIN_MS,
                        maxMs = TransitionSettings.AUTO_CROSSFADE_MAX_MS,
                        stepMs = TransitionSettings.AUTO_CROSSFADE_STEP_MS,
                        enabled = settings.masterTransitionsEnabled && settings.autoCrossfadeEnabled,
                        onCommit = { onUpdate(settings.copy(autoCrossfadeMs = it)) }
                    )
                    TransitionSwitchRow(
                        title = "Gapless Same Album",
                        subtitle = "Bypass overlap on consecutive tracks from the same album",
                        checked = settings.gaplessSameAlbum,
                        enabled = settings.masterTransitionsEnabled && settings.autoCrossfadeEnabled,
                        onCheckedChange = { onUpdate(settings.copy(gaplessSameAlbum = it)) }
                    )
                    TransitionMsSliderRow(
                        label = "Min Track Duration",
                        valueMs = settings.minTrackDurationMs,
                        minMs = TransitionSettings.MIN_TRACK_FLOOR_MIN_MS,
                        maxMs = TransitionSettings.MIN_TRACK_FLOOR_MAX_MS,
                        stepMs = TransitionSettings.MIN_TRACK_FLOOR_STEP_MS,
                        enabled = settings.masterTransitionsEnabled && settings.autoCrossfadeEnabled,
                        onCommit = { onUpdate(settings.copy(minTrackDurationMs = it)) }
                    )
                    Text(
                        text = "Dual-deck overlap runs only on matching sample rates; otherwise falls back cleanly to sequential fade.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            // 2. Manual Skip
            item {
                TransitionSectionCard(
                    title = "Manual Skip",
                    summary = if (settings.manualFadeEnabled) {
                        "${settings.manualFadeOutMs} / ${settings.manualFadeInMs} ms"
                    } else {
                        "Instant cut"
                    },
                    checked = settings.manualFadeEnabled,
                    masterEnabled = settings.masterTransitionsEnabled,
                    expanded = manualExpanded,
                    onToggleExpanded = { manualExpanded = !manualExpanded },
                    onCheckedChange = {
                        onUpdate(settings.copy(manualFadeEnabled = it))
                    }
                ) {
                    TransitionMsSliderRow(
                        label = "Fade Out",
                        valueMs = settings.manualFadeOutMs,
                        minMs = TransitionSettings.MANUAL_FADE_MIN_MS,
                        maxMs = TransitionSettings.MANUAL_FADE_MAX_MS,
                        stepMs = 10,
                        enabled = settings.masterTransitionsEnabled && settings.manualFadeEnabled,
                        onCommit = { onUpdate(settings.copy(manualFadeOutMs = it)) }
                    )
                    TransitionMsSliderRow(
                        label = "Fade In",
                        valueMs = settings.manualFadeInMs,
                        minMs = TransitionSettings.MANUAL_FADE_MIN_MS,
                        maxMs = TransitionSettings.MANUAL_FADE_MAX_MS,
                        stepMs = 10,
                        enabled = settings.masterTransitionsEnabled && settings.manualFadeEnabled,
                        onCommit = { onUpdate(settings.copy(manualFadeInMs = it)) }
                    )
                    TransitionSwitchRow(
                        title = "Flush Reverb on Skip",
                        subtitle = "Clear reverb tail on manual skips and large seeks (>1.5 s)",
                        checked = settings.flushReverbOnManualSkip,
                        enabled = settings.masterTransitionsEnabled,
                        onCheckedChange = { onUpdate(settings.copy(flushReverbOnManualSkip = it)) }
                    )
                }
            }

            // 3. Seek
            item {
                TransitionSectionCard(
                    title = "Seek",
                    summary = if (settings.seekFadeEnabled) {
                        "${settings.seekFadeOutMs} / ${settings.seekFadeInMs} ms"
                    } else {
                        "Instant"
                    },
                    checked = settings.seekFadeEnabled,
                    masterEnabled = settings.masterTransitionsEnabled,
                    expanded = seekExpanded,
                    onToggleExpanded = { seekExpanded = !seekExpanded },
                    onCheckedChange = {
                        onUpdate(settings.copy(seekFadeEnabled = it))
                    }
                ) {
                    TransitionMsSliderRow(
                        label = "Fade Out",
                        valueMs = settings.seekFadeOutMs,
                        minMs = TransitionSettings.SEEK_FADE_MIN_MS,
                        maxMs = TransitionSettings.SEEK_FADE_MAX_MS,
                        stepMs = 5,
                        enabled = settings.masterTransitionsEnabled && settings.seekFadeEnabled,
                        onCommit = { onUpdate(settings.copy(seekFadeOutMs = it)) }
                    )
                    TransitionMsSliderRow(
                        label = "Fade In",
                        valueMs = settings.seekFadeInMs,
                        minMs = TransitionSettings.SEEK_FADE_MIN_MS,
                        maxMs = TransitionSettings.SEEK_FADE_MAX_MS,
                        stepMs = 5,
                        enabled = settings.masterTransitionsEnabled && settings.seekFadeEnabled,
                        onCommit = { onUpdate(settings.copy(seekFadeInMs = it)) }
                    )
                }
            }

            // 4. Play / Pause
            item {
                TransitionSectionCard(
                    title = "Play / Pause",
                    summary = if (settings.playPauseFadeEnabled) {
                        "${settings.pauseFadeOutMs} / ${settings.playFadeInMs} ms"
                    } else {
                        "Instant"
                    },
                    checked = settings.playPauseFadeEnabled,
                    masterEnabled = settings.masterTransitionsEnabled,
                    expanded = playPauseExpanded,
                    onToggleExpanded = { playPauseExpanded = !playPauseExpanded },
                    onCheckedChange = {
                        onUpdate(settings.copy(playPauseFadeEnabled = it))
                    }
                ) {
                    TransitionMsSliderRow(
                        label = "Pause Fade Out",
                        valueMs = settings.pauseFadeOutMs,
                        minMs = TransitionSettings.PLAY_PAUSE_FADE_MIN_MS,
                        maxMs = TransitionSettings.PLAY_PAUSE_FADE_MAX_MS,
                        stepMs = 10,
                        enabled = settings.masterTransitionsEnabled && settings.playPauseFadeEnabled,
                        onCommit = { onUpdate(settings.copy(pauseFadeOutMs = it)) }
                    )
                    TransitionMsSliderRow(
                        label = "Play Fade In",
                        valueMs = settings.playFadeInMs,
                        minMs = TransitionSettings.PLAY_PAUSE_FADE_MIN_MS,
                        maxMs = TransitionSettings.PLAY_PAUSE_FADE_MAX_MS,
                        stepMs = 10,
                        enabled = settings.masterTransitionsEnabled && settings.playPauseFadeEnabled,
                        onCommit = { onUpdate(settings.copy(playFadeInMs = it)) }
                    )
                }
            }

            // Reset Defaults Action
            item {
                Row(
                    horizontalArrangement = Arrangement.Center,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 4.dp)
                ) {
                    TextButton(onClick = onResetDefaults) {
                        Icon(
                            painter = painterResource(R.drawable.ic_restart_alt_24dp),
                            contentDescription = null
                        )
                        Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                        Text("Reset Transition Defaults")
                    }
                }
            }
        }
    }
}

@Composable
private fun TransitionSectionCard(
    title: String,
    summary: String,
    checked: Boolean,
    masterEnabled: Boolean,
    expanded: Boolean,
    onToggleExpanded: () -> Unit,
    onCheckedChange: (Boolean) -> Unit,
    content: @Composable () -> Unit
) {
    val shape = RoundedCornerShape(16.dp)
    Surface(
        shape = shape,
        color = MaterialTheme.colorScheme.surfaceContainer,
        modifier = Modifier
            .fillMaxWidth()
            .border(
                width = 1.dp,
                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f),
                shape = shape
            )
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(shape)
                    .clickable(onClick = onToggleExpanded)
                    .padding(horizontal = 14.dp, vertical = 10.dp)
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = if (masterEnabled) {
                            MaterialTheme.colorScheme.onSurface
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = summary,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Spacer(Modifier.width(8.dp))
                Switch(
                    checked = checked && masterEnabled,
                    enabled = masterEnabled,
                    onCheckedChange = onCheckedChange
                )
            }

            AnimatedVisibility(visible = expanded) {
                Column(
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 14.dp, end = 14.dp, bottom = 14.dp)
                ) {
                    HorizontalDivider(
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)
                    )
                    Spacer(Modifier.height(2.dp))
                    content()
                }
            }
        }
    }
}

@Composable
private fun TransitionSwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    enabled: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                color = if (enabled) {
                    MaterialTheme.colorScheme.onSurface
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                }
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Spacer(Modifier.width(12.dp))
        Switch(
            checked = checked,
            enabled = enabled,
            onCheckedChange = onCheckedChange
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TransitionMsSliderRow(
    label: String,
    valueMs: Int,
    minMs: Int,
    maxMs: Int,
    stepMs: Int,
    enabled: Boolean,
    onCommit: (Int) -> Unit
) {
    val haptics = LocalHapticFeedback.current
    val range = minMs.toFloat()..maxMs.toFloat()
    val sliderState = rememberSliderState(
        value = valueMs.toFloat().coerceIn(range.start, range.endInclusive),
        trackRange = range
    )
    var isDragging by remember { mutableStateOf(false) }
    var showNumericEditor by remember { mutableStateOf(false) }

    LaunchedEffect(valueMs) {
        if (!isDragging) {
            sliderState.value = valueMs.toFloat().coerceIn(range.start, range.endInclusive)
        }
    }

    val displayMs = if (isDragging) {
        TransitionMath.snapToStep(sliderState.value, minMs, maxMs, stepMs)
    } else {
        valueMs.coerceIn(minMs, maxMs)
    }

    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            Text(
                text = String.format(Locale.ROOT, "%d ms", displayMs),
                style = MaterialTheme.typography.bodySmall,
                fontWeight = FontWeight.Bold,
                color = if (enabled) {
                    MaterialTheme.colorScheme.secondary
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f)
                },
                textAlign = TextAlign.End,
                maxLines = 1,
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .combinedClickable(
                        enabled = enabled,
                        onClick = {},
                        onLongClickLabel = "Enter milliseconds",
                        onLongClick = {
                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                            showNumericEditor = true
                        }
                    )
                    .padding(horizontal = 4.dp, vertical = 2.dp)
                    .width(74.dp)
            )
        }
        Slider(
            state = sliderState,
            onValueChange = {
                isDragging = true
                sliderState.value = it
            },
            onValueChangeFinished = {
                isDragging = false
                onCommit(TransitionMath.snapToStep(sliderState.value, minMs, maxMs, stepMs))
            },
            enabled = enabled,
            modifier = Modifier.fillMaxWidth()
        )
    }

    if (showNumericEditor) {
        NumericValueEditorDialog(
            label = label,
            currentValue = valueMs.toFloat(),
            range = range,
            unit = "ms",
            decimals = 0,
            preserveTypedInteger = true,
            onApply = { typedValue ->
                val clean = typedValue.roundToInt().coerceIn(minMs, maxMs)
                isDragging = false
                sliderState.value = clean.toFloat()
                onCommit(clean)
            },
            onDismiss = { showNumericEditor = false }
        )
    }
}
