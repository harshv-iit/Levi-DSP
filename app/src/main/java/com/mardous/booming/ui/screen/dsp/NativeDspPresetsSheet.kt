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

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mardous.booming.R
import com.mardous.booming.playback.dsp.NativeDspAutoSwitchConfig
import com.mardous.booming.playback.dsp.NativeDspPreset
import com.mardous.booming.playback.dsp.OutputRoute
import kotlinx.coroutines.delay
import java.util.Locale
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Reusable keyboard numeric editor dialog triggered by long-pressing a mutable numeric readout.
 *
 * Includes a compact "±" sign-toggle pill whenever [range.start] < 0f so users on API 27 MIUI
 * soft keyboards without a minus key can reliably enter negative values.
 */
@Composable
fun NumericValueEditorDialog(
    label: String,
    currentValue: Float,
    range: ClosedFloatingPointRange<Float>,
    unit: String,
    decimals: Int,
    preserveTypedInteger: Boolean = false,
    onApply: (Float) -> Unit,
    onDismiss: () -> Unit
) {
    val initialRaw = remember(currentValue, decimals) {
        formatRawNumeric(currentValue.coerceIn(range.start, range.endInclusive), decimals)
    }
    var fieldValue by remember(initialRaw) {
        mutableStateOf(
            TextFieldValue(
                text = initialRaw,
                selection = TextRange(0, initialRaw.length)
            )
        )
    }
    val focusRequester = remember { FocusRequester() }

    LaunchedEffect(Unit) {
        delay(50)
        runCatching { focusRequester.requestFocus() }
    }

    val parsedValue = remember(fieldValue.text, range, decimals, unit, preserveTypedInteger) {
        parseNumericEditorInput(
            raw = fieldValue.text,
            range = range,
            decimals = decimals,
            unit = unit,
            preserveTypedInteger = preserveTypedInteger
        )
    }
    val showError = fieldValue.text.isNotBlank() && parsedValue == null
    val canApply = parsedValue != null

    val rangeHint = remember(range, unit, decimals) {
        buildRangeHint(range, unit, decimals)
    }

    val attemptApply = {
        val result = parsedValue
        if (result != null) {
            onApply(result)
            onDismiss()
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = label,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "Valid range: $rangeHint",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    if (range.start < 0f) {
                        val isNegative = fieldValue.text.trimStart().startsWith("-") ||
                            fieldValue.text.trimStart().startsWith("\u2212")
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = if (isNegative) {
                                MaterialTheme.colorScheme.primaryContainer
                            } else {
                                MaterialTheme.colorScheme.surfaceContainerHigh
                            },
                            modifier = Modifier
                                .height(52.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .border(
                                    width = 1.dp,
                                    color = if (isNegative) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        MaterialTheme.colorScheme.outlineVariant
                                    },
                                    shape = RoundedCornerShape(12.dp)
                                )
                                .clickable {
                                    val toggled = toggleLeadingSign(fieldValue.text)
                                    fieldValue = TextFieldValue(
                                        text = toggled,
                                        selection = TextRange(toggled.length)
                                    )
                                }
                        ) {
                            Box(
                                contentAlignment = Alignment.Center,
                                modifier = Modifier.padding(horizontal = 14.dp)
                            ) {
                                Text(
                                    text = "±",
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Bold,
                                    color = if (isNegative) {
                                        MaterialTheme.colorScheme.onPrimaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.onSurface
                                    }
                                )
                            }
                        }
                    }

                    OutlinedTextField(
                        value = fieldValue,
                        onValueChange = { fieldValue = it },
                        singleLine = true,
                        isError = showError,
                        label = {
                            Text(if (unit.isNotBlank()) "Value ($unit)" else "Value")
                        },
                        suffix = if (unit.isNotBlank()) {
                            { Text(unit) }
                        } else {
                            null
                        },
                        keyboardOptions = KeyboardOptions(
                            keyboardType = KeyboardType.Decimal,
                            imeAction = ImeAction.Done
                        ),
                        keyboardActions = KeyboardActions(
                            onDone = { attemptApply() }
                        ),
                        modifier = Modifier
                            .weight(1f)
                            .focusRequester(focusRequester)
                    )
                }

                if (showError) {
                    Text(
                        text = "Enter a valid number between $rangeHint",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        },
        confirmButton = {
            FilledTonalButton(
                onClick = attemptApply,
                enabled = canApply
            ) {
                Text("Apply")
            }
        }
    )
}

internal fun parseNumericEditorInput(
    raw: String,
    range: ClosedFloatingPointRange<Float>,
    decimals: Int,
    unit: String,
    preserveTypedInteger: Boolean
): Float? {
    var cleaned = raw
        .trim()
        .replace('\u2212', '-')
        .replace(',', '.')
    if (cleaned.isEmpty()) return null

    if (unit.isNotBlank()) {
        val unitClean = unit.trim()
        if (cleaned.endsWith(unitClean, ignoreCase = true)) {
            cleaned = cleaned.dropLast(unitClean.length).trim()
        }
    }
    // Strip common trailing unit tokens if user typed them manually.
    for (suffix in listOf("hz", "db", "phon")) {
        if (cleaned.endsWith(suffix, ignoreCase = true)) {
            cleaned = cleaned.dropLast(suffix.length).trim()
            break
        }
    }
    if (cleaned.startsWith("+")) {
        cleaned = cleaned.drop(1).trim()
    }
    if (cleaned.isEmpty() || cleaned == "-" || cleaned == "." || cleaned == "-.") {
        return null
    }

    val parsed = cleaned.toFloatOrNull() ?: return null
    if (!parsed.isFinite()) return null

    val clamped = parsed.coerceIn(range.start, range.endInclusive)
    val isTypedInteger = !cleaned.contains('.')
    return if (preserveTypedInteger && isTypedInteger) {
        clamped.roundToInt().toFloat().coerceIn(range.start, range.endInclusive)
    } else if (decimals <= 0) {
        clamped.roundToInt().toFloat().coerceIn(range.start, range.endInclusive)
    } else {
        val factor = 10.0.pow(decimals.toDouble())
        ((clamped.toDouble() * factor).roundToInt() / factor)
            .toFloat()
            .coerceIn(range.start, range.endInclusive)
    }
}

private fun toggleLeadingSign(text: String): String {
    val trimmed = text.trimStart().replace('\u2212', '-')
    return when {
        trimmed.startsWith("-") -> trimmed.drop(1)
        trimmed.startsWith("+") -> "-${trimmed.drop(1)}"
        else -> "-$trimmed"
    }
}

private fun formatRawNumeric(value: Float, decimals: Int): String {
    if (!value.isFinite()) return "0"
    val normalized = if (abs(value) < 1e-6f) 0f else value
    return if (decimals <= 0) {
        normalized.roundToInt().toString()
    } else {
        "%.${decimals}f".format(Locale.ROOT, normalized)
    }
}

private fun buildRangeHint(
    range: ClosedFloatingPointRange<Float>,
    unit: String,
    decimals: Int
): String {
    val startStr = if (range.start < 0f && decimals > 0) {
        "%+.${decimals}f".format(Locale.ROOT, range.start)
    } else {
        formatRawNumeric(range.start, decimals)
    }
    val endStr = if (range.start < 0f && decimals > 0) {
        "%+.${decimals}f".format(Locale.ROOT, range.endInclusive)
    } else {
        formatRawNumeric(range.endInclusive, decimals)
    }
    return if (unit.isNotBlank()) "$startStr – $endStr $unit" else "$startStr – $endStr"
}

/**
 * Returns the drawable resource matching an [OutputRoute].
 */
fun outputRouteIconRes(route: OutputRoute): Int = when (route) {
    OutputRoute.USB -> R.drawable.ic_usb_24dp
    OutputRoute.WIRED -> R.drawable.ic_headphones_24dp
    OutputRoute.BLUETOOTH -> R.drawable.ic_bluetooth_connected_24dp
    OutputRoute.SPEAKER -> R.drawable.ic_speaker_24dp
}

/**
 * Compact solid/tonal ModalBottomSheet managing full DSP presets, Wired sub-profiles,
 * JSON Export/Import/Share, and Output-Device Auto-Switching rules. Zero RenderEffect blur.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NativeDspPresetsSheet(
    presets: List<NativeDspPreset>,
    activePresetId: String?,
    currentRoute: OutputRoute,
    autoSwitchConfig: NativeDspAutoSwitchConfig,
    onLoadPreset: (NativeDspPreset) -> Unit,
    onSaveCurrentPreset: (name: String, deviceTag: String?, pinToWired: Boolean, overwriteId: String?) -> Unit,
    onRenamePreset: (preset: NativeDspPreset, newName: String, newDeviceTag: String?) -> Unit,
    onDeletePreset: (NativeDspPreset) -> Unit,
    onExportPreset: (NativeDspPreset) -> Unit,
    onSharePreset: (NativeDspPreset) -> Unit,
    onImportPreset: () -> Unit,
    onAutoSwitchEnabledChange: (Boolean) -> Unit,
    onRoutePresetChange: (OutputRoute, String?) -> Unit,
    onToggleWiredPin: (NativeDspPreset, Boolean) -> Unit,
    onSelectWiredSubProfile: (NativeDspPreset) -> Unit,
    onDismiss: () -> Unit
) {
    var showSaveDialog by remember { mutableStateOf(false) }
    var renameTarget by remember { mutableStateOf<NativeDspPreset?>(null) }
    var deleteTarget by remember { mutableStateOf<NativeDspPreset?>(null) }

    val wiredSubProfiles = remember(presets, autoSwitchConfig.wiredSubProfileIds) {
        val byId = presets.associateBy { it.id }
        autoSwitchConfig.wiredSubProfileIds.mapNotNull { byId[it] }
    }
    val activePresetName = remember(presets, activePresetId) {
        presets.firstOrNull { it.id == activePresetId }?.name
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow
    ) {
        LazyColumn(
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            // Sheet Header
            item {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = "Presets & Devices",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.weight(1f)
                    )
                    IconButton(onClick = onDismiss) {
                        Icon(
                            painter = painterResource(R.drawable.ic_close_24dp),
                            contentDescription = "Close presets"
                        )
                    }
                }
            }

            // Current Output Route Card + quick Wired sub-profile pills
            item {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    modifier = Modifier
                        .fillMaxWidth()
                        .border(
                            width = 1.dp,
                            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f),
                            shape = RoundedCornerShape(16.dp)
                        )
                ) {
                    Column(
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier.padding(14.dp)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Box(
                                contentAlignment = Alignment.Center,
                                modifier = Modifier
                                    .size(36.dp)
                                    .clip(CircleShape)
                                    .background(MaterialTheme.colorScheme.primaryContainer)
                            ) {
                                Icon(
                                    painter = painterResource(outputRouteIconRes(currentRoute)),
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = currentRoute.displayLabel,
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = buildString {
                                        append(if (autoSwitchConfig.autoSwitchEnabled) "Auto-switch ON" else "Auto-switch OFF")
                                        if (activePresetName != null) {
                                            append(" • ")
                                            append(activePresetName)
                                        }
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }

                        if (currentRoute == OutputRoute.WIRED && wiredSubProfiles.isNotEmpty()) {
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(
                                    text = "Wired Quick Profiles",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    items(wiredSubProfiles, key = { it.id }) { subProfile ->
                                        val isSelected = subProfile.id == autoSwitchConfig.activeWiredPresetId ||
                                            subProfile.id == activePresetId
                                        FilterChip(
                                            selected = isSelected,
                                            onClick = { onSelectWiredSubProfile(subProfile) },
                                            label = {
                                                Text(
                                                    text = subProfile.name,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                            }
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Saved Presets header + Save / Import buttons
            item {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = "Saved Presets (${presets.size})",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedButton(
                        onClick = onImportPreset,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_file_open_24dp),
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(Modifier.width(4.dp))
                        Text("Import", maxLines = 1)
                    }
                    FilledTonalButton(
                        onClick = { showSaveDialog = true },
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_save_24dp),
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(Modifier.width(4.dp))
                        Text("Save", maxLines = 1)
                    }
                }
            }

            if (presets.isEmpty()) {
                item {
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = MaterialTheme.colorScheme.surfaceContainer,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = "No saved presets yet. Save your current EQ, Stereo, ISO 226, and Reverb tuning or import a JSON preset.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(14.dp)
                        )
                    }
                }
            } else {
                items(presets, key = { it.id }) { preset ->
                    val isActive = preset.id == activePresetId
                    val isPinnedWired = preset.id in autoSwitchConfig.wiredSubProfileIds
                    PresetItemCard(
                        preset = preset,
                        isActive = isActive,
                        isPinnedWired = isPinnedWired,
                        onLoad = { onLoadPreset(preset) },
                        onToggleWiredPin = { onToggleWiredPin(preset, !isPinnedWired) },
                        onRename = { renameTarget = preset },
                        onExport = { onExportPreset(preset) },
                        onShare = { onSharePreset(preset) },
                        onDelete = { deleteTarget = preset }
                    )
                }
            }

            // Auto-Switch section
            item {
                HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Output Auto-Switch",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                text = "Automatically loads mapped tuning on route change (never changes volume or DSP bypass).",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Spacer(Modifier.width(12.dp))
                        Switch(
                            checked = autoSwitchConfig.autoSwitchEnabled,
                            onCheckedChange = onAutoSwitchEnabledChange
                        )
                    }

                    val orderedRoutes = remember {
                        listOf(OutputRoute.WIRED, OutputRoute.USB, OutputRoute.BLUETOOTH, OutputRoute.SPEAKER)
                    }
                    orderedRoutes.forEach { route ->
                        RoutePresetPickerRow(
                            route = route,
                            presets = presets,
                            selectedPresetId = autoSwitchConfig.presetIdFor(route),
                            enabled = presets.isNotEmpty(),
                            helperNote = if (route == OutputRoute.WIRED && wiredSubProfiles.size > 1) {
                                "Uses last active Wired quick profile, else fallback"
                            } else {
                                null
                            },
                            onSelectPreset = { id -> onRoutePresetChange(route, id) }
                        )
                    }
                }
            }
        }
    }

    if (showSaveDialog) {
        SavePresetDialog(
            existingPresets = presets,
            defaultPinWired = currentRoute == OutputRoute.WIRED,
            onSave = { name, tag, pinWired, overwriteId ->
                onSaveCurrentPreset(name, tag, pinWired, overwriteId)
                showSaveDialog = false
            },
            onDismiss = { showSaveDialog = false }
        )
    }

    renameTarget?.let { target ->
        RenamePresetDialog(
            preset = target,
            onConfirm = { newName, newTag ->
                onRenamePreset(target, newName, newTag)
                renameTarget = null
            },
            onDismiss = { renameTarget = null }
        )
    }

    deleteTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { deleteTarget = null },
            title = { Text("Delete preset?") },
            text = {
                Text("Remove \"${target.name}\"? Any auto-switch route mapped to it will be cleared.")
            },
            dismissButton = {
                TextButton(onClick = { deleteTarget = null }) {
                    Text("Cancel")
                }
            },
            confirmButton = {
                FilledTonalButton(
                    colors = ButtonDefaults.filledTonalButtonColors(
                        containerColor = MaterialTheme.colorScheme.errorContainer,
                        contentColor = MaterialTheme.colorScheme.onErrorContainer
                    ),
                    onClick = {
                        onDeletePreset(target)
                        deleteTarget = null
                    }
                ) {
                    Text("Delete")
                }
            }
        )
    }
}

@Composable
private fun PresetItemCard(
    preset: NativeDspPreset,
    isActive: Boolean,
    isPinnedWired: Boolean,
    onLoad: () -> Unit,
    onToggleWiredPin: () -> Unit,
    onRename: () -> Unit,
    onExport: () -> Unit,
    onShare: () -> Unit,
    onDelete: () -> Unit
) {
    val shape = RoundedCornerShape(14.dp)
    val borderColor = if (isActive) {
        MaterialTheme.colorScheme.primary
    } else {
        MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)
    }
    val bgColor = if (isActive) {
        MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f)
    } else {
        MaterialTheme.colorScheme.surfaceContainer
    }

    Surface(
        shape = shape,
        color = bgColor,
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .border(width = if (isActive) 1.5.dp else 1.dp, color = borderColor, shape = shape)
            .clickable(onClick = onLoad)
    ) {
        Column(
            verticalArrangement = Arrangement.spacedBy(4.dp),
            modifier = Modifier.padding(start = 12.dp, end = 6.dp, top = 10.dp, bottom = 6.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                if (isActive) {
                    Icon(
                        painter = painterResource(R.drawable.ic_check_24dp),
                        contentDescription = "Active preset",
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(16.dp)
                    )
                }
                Text(
                    text = preset.name,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = if (isActive) FontWeight.Bold else FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                preset.deviceTag?.let { tag ->
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = MaterialTheme.colorScheme.secondaryContainer
                    ) {
                        Text(
                            text = tag,
                            style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                            maxLines = 1,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                        )
                    }
                }
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
                modifier = Modifier.fillMaxWidth()
            ) {
                FilterChip(
                    selected = isPinnedWired,
                    onClick = onToggleWiredPin,
                    leadingIcon = {
                        Icon(
                            painter = painterResource(R.drawable.ic_headphones_24dp),
                            contentDescription = null,
                            modifier = Modifier.size(14.dp)
                        )
                    },
                    label = {
                        Text(
                            text = if (isPinnedWired) "Wired" else "Pin Wired",
                            style = MaterialTheme.typography.labelSmall,
                            maxLines = 1
                        )
                    }
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.End
                ) {
                    IconButton(onClick = onRename, modifier = Modifier.size(36.dp)) {
                        Icon(
                            painter = painterResource(R.drawable.ic_edit_24dp),
                            contentDescription = "Rename ${preset.name}",
                            modifier = Modifier.size(18.dp)
                        )
                    }
                    IconButton(onClick = onExport, modifier = Modifier.size(36.dp)) {
                        Icon(
                            painter = painterResource(R.drawable.ic_file_export_24dp),
                            contentDescription = "Export ${preset.name}",
                            modifier = Modifier.size(18.dp)
                        )
                    }
                    IconButton(onClick = onShare, modifier = Modifier.size(36.dp)) {
                        Icon(
                            painter = painterResource(R.drawable.ic_share_24dp),
                            contentDescription = "Share ${preset.name}",
                            modifier = Modifier.size(18.dp)
                        )
                    }
                    IconButton(onClick = onDelete, modifier = Modifier.size(36.dp)) {
                        Icon(
                            painter = painterResource(R.drawable.ic_delete_24dp),
                            contentDescription = "Delete ${preset.name}",
                            tint = MaterialTheme.colorScheme.error,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun RoutePresetPickerRow(
    route: OutputRoute,
    presets: List<NativeDspPreset>,
    selectedPresetId: String?,
    enabled: Boolean,
    helperNote: String?,
    onSelectPreset: (String?) -> Unit
) {
    var expanded by remember { mutableStateOf(false) }
    val selectedPreset = remember(presets, selectedPresetId) {
        presets.firstOrNull { it.id == selectedPresetId }
    }

    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Icon(
            painter = painterResource(outputRouteIconRes(route)),
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(20.dp)
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = route.shortLabel,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                maxLines = 1
            )
            if (helperNote != null) {
                Text(
                    text = helperNote,
                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        Box {
            OutlinedButton(
                onClick = { expanded = true },
                enabled = enabled,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
            ) {
                Text(
                    text = selectedPreset?.name ?: "None",
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(end = 2.dp)
                )
                Icon(
                    painter = painterResource(R.drawable.ic_arrow_drop_down_24dp),
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
            }
            DropdownMenu(
                expanded = expanded,
                onDismissRequest = { expanded = false }
            ) {
                DropdownMenuItem(
                    text = { Text("None (keep current)") },
                    onClick = {
                        expanded = false
                        onSelectPreset(null)
                    }
                )
                presets.forEach { preset ->
                    val label = if (preset.deviceTag != null) {
                        "${preset.name} (${preset.deviceTag})"
                    } else {
                        preset.name
                    }
                    DropdownMenuItem(
                        text = { Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        onClick = {
                            expanded = false
                            onSelectPreset(preset.id)
                        }
                    )
                }
            }
        }
    }
}

@Composable
private fun SavePresetDialog(
    existingPresets: List<NativeDspPreset>,
    defaultPinWired: Boolean,
    onSave: (name: String, deviceTag: String?, pinToWired: Boolean, overwriteId: String?) -> Unit,
    onDismiss: () -> Unit
) {
    var name by remember { mutableStateOf("") }
    var deviceTag by remember { mutableStateOf("") }
    var pinToWired by remember { mutableStateOf(defaultPinWired) }
    val trimmedName = name.trim()
    val matchingPreset = remember(trimmedName, existingPresets) {
        if (trimmedName.isEmpty()) null
        else existingPresets.firstOrNull { it.name.equals(trimmedName, ignoreCase = true) }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Save Current Preset") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { if (it.length <= NativeDspPreset.MAX_NAME_LENGTH) name = it },
                    label = { Text("Preset name") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = deviceTag,
                    onValueChange = { if (it.length <= NativeDspPreset.MAX_TAG_LENGTH) deviceTag = it },
                    label = { Text("Device tag (optional)") },
                    placeholder = { Text("e.g. Moondrop LAN, BT") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { pinToWired = !pinToWired }
                ) {
                    Checkbox(
                        checked = pinToWired,
                        onCheckedChange = { pinToWired = it }
                    )
                    Text(
                        text = "Pin to Wired quick profiles",
                        style = MaterialTheme.typography.bodySmall
                    )
                }
                if (matchingPreset != null) {
                    Text(
                        text = "A preset named \"${matchingPreset.name}\" already exists. Overwrite it?",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (matchingPreset != null) {
                    TextButton(
                        enabled = trimmedName.isNotEmpty(),
                        onClick = { onSave(trimmedName, deviceTag, pinToWired, null) }
                    ) {
                        Text("Save Copy")
                    }
                    FilledTonalButton(
                        enabled = trimmedName.isNotEmpty(),
                        onClick = { onSave(trimmedName, deviceTag, pinToWired, matchingPreset.id) }
                    ) {
                        Text("Overwrite")
                    }
                } else {
                    FilledTonalButton(
                        enabled = trimmedName.isNotEmpty(),
                        onClick = { onSave(trimmedName, deviceTag, pinToWired, null) }
                    ) {
                        Text("Save")
                    }
                }
            }
        }
    )
}

@Composable
private fun RenamePresetDialog(
    preset: NativeDspPreset,
    onConfirm: (newName: String, newDeviceTag: String?) -> Unit,
    onDismiss: () -> Unit
) {
    var name by remember(preset.id) { mutableStateOf(preset.name) }
    var deviceTag by remember(preset.id) { mutableStateOf(preset.deviceTag.orEmpty()) }
    val trimmed = name.trim()

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Rename Preset") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { if (it.length <= NativeDspPreset.MAX_NAME_LENGTH) name = it },
                    label = { Text("Preset name") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = deviceTag,
                    onValueChange = { if (it.length <= NativeDspPreset.MAX_TAG_LENGTH) deviceTag = it },
                    label = { Text("Device tag (optional)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        },
        confirmButton = {
            FilledTonalButton(
                enabled = trimmed.isNotEmpty(),
                onClick = { onConfirm(trimmed, deviceTag.trim().ifEmpty { null }) }
            ) {
                Text("Save")
            }
        }
    )
}
