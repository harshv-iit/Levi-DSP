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

import android.net.Uri
import android.os.SystemClock
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.CreateDocument
import androidx.activity.result.contract.ActivityResultContracts.OpenDocument
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberSliderState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.livedata.observeAsState
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.mardous.booming.R
import com.mardous.booming.core.model.LibraryMargin
import com.mardous.booming.core.model.equalizer.ReplayGainState
import com.mardous.booming.data.model.replaygain.ReplayGainMode
import com.mardous.booming.extensions.isLandscape
import com.mardous.booming.playback.dsp.NativeDspAudioProcessor
import com.mardous.booming.playback.dsp.NativeDspBiquadCoeffs
import com.mardous.booming.playback.dsp.NativeDspBiquadMath
import com.mardous.booming.playback.dsp.NativeDspChannelRouting
import com.mardous.booming.playback.dsp.NativeDspFilterType
import com.mardous.booming.playback.dsp.NativeDspIso226Mode
import com.mardous.booming.playback.dsp.NativeDspPeqBand
import com.mardous.booming.playback.dsp.NativeDspPreset
import com.mardous.booming.playback.dsp.NativeDspPresetJson
import com.mardous.booming.playback.dsp.NativeDspReverbPreset
import com.mardous.booming.playback.dsp.NativeDspSettings
import com.mardous.booming.playback.dsp.NativeDspTelemetry
import com.mardous.booming.playback.dsp.OutputRoute
import com.mardous.booming.playback.dsp.TransitionSettings
import com.mardous.booming.ui.component.compose.ButtonGroup
import com.mardous.booming.ui.component.compose.CollapsibleAppBarScaffold
import com.mardous.booming.ui.component.compose.SwitchCard
import com.mardous.booming.ui.component.compose.TitledCard
import com.mardous.booming.ui.screen.library.LibraryViewModel
import com.mardous.booming.util.Preferences
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.koin.compose.viewmodel.koinActivityViewModel
import org.koin.compose.viewmodel.koinViewModel
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

private const val TELEMETRY_POLL_INTERVAL_MS = 150L
private val DSP_TABS = listOf("EQ", "Stereo", "Reverb")
private val PAGE_TOP_PADDING = 12.dp
private val PAGE_BOTTOM_PADDING = 24.dp

@Composable
fun NativeDspScreen(
    onBackClick: () -> Unit,
    libraryViewModel: LibraryViewModel = koinActivityViewModel(),
    viewModel: NativeDspViewModel = koinViewModel()
) {
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    val coroutineScope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }
    val miniPlayerMargin by libraryViewModel.getMiniPlayerMargin().observeAsState(LibraryMargin(0))

    val settings by viewModel.settings.collectAsState()
    val presets by viewModel.presets.collectAsState()
    val autoSwitchConfig by viewModel.autoSwitchConfig.collectAsState()
    val activePresetId by viewModel.activePresetId.collectAsState()
    val currentOutputRoute by viewModel.currentOutputRoute.collectAsState()
    val transitionSettings by viewModel.transitionSettings.collectAsState()
    val abBypassActive by viewModel.abBypassActive.collectAsState()
    val abBypassCompDb by viewModel.abBypassCompDb.collectAsState()
    val replayGain by viewModel.replayGainState.collectAsState()
    val telemetry by viewModel.telemetry.collectAsState()
    val trackGainDb by viewModel.trackGainDb.collectAsState()
    val preampDb by viewModel.preampDb.collectAsState()

    val pagerState = rememberPagerState(initialPage = 0, pageCount = { DSP_TABS.size })
    var showPresetsSheet by remember { mutableStateOf(false) }
    var showTransitionsSheet by remember { mutableStateOf(false) }
    var pendingExportPreset by remember { mutableStateOf<NativeDspPreset?>(null) }

    val showMessage: (String) -> Unit = { msg ->
        coroutineScope.launch {
            snackbarHostState.showSnackbar(msg)
        }
    }

    val importPeqLauncher = rememberLauncherForActivityResult(OpenDocument()) { uri: Uri? ->
        if (uri != null) {
            viewModel.importPeqPreset(context, uri, showMessage)
        }
    }

    val importPresetLauncher = rememberLauncherForActivityResult(OpenDocument()) { uri: Uri? ->
        if (uri != null) {
            viewModel.importPresetFromUri(context, uri, showMessage)
        }
    }

    val exportPresetLauncher = rememberLauncherForActivityResult(
        CreateDocument("application/json")
    ) { uri: Uri? ->
        val preset = pendingExportPreset
        pendingExportPreset = null
        if (uri != null && preset != null) {
            viewModel.exportPresetToUri(context, uri, preset, showMessage)
        }
    }

    // Pause telemetry polling whenever lifecycle drops below STARTED (zero work when backgrounded).
    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            viewModel.refreshOutputRoute()
            while (true) {
                viewModel.pollLiveMetrics()
                delay(TELEMETRY_POLL_INTERVAL_MS)
            }
        }
    }

    val activePresetName = remember(presets, activePresetId) {
        presets.firstOrNull { it.id == activePresetId }?.name
    }

    val horizontalPadding = if (configuration.isLandscape) 64.dp else 16.dp

    CollapsibleAppBarScaffold(
        title = "Native DSP",
        headerMode = Preferences.appBarMode,
        actions = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.padding(end = 8.dp)
            ) {
                AbComparePill(
                    isBypassed = abBypassActive,
                    compDb = abBypassCompDb,
                    enabled = settings.dspEnabled,
                    onToggle = { viewModel.toggleAbBypass() }
                )
                Text(
                    text = "DSP",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = if (settings.dspEnabled) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    }
                )
                Switch(
                    checked = settings.dspEnabled,
                    onCheckedChange = { viewModel.setDspEnabled(it) }
                )
            }
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
        miniPlayerMargin = miniPlayerMargin.totalMargin,
        onBackClick = onBackClick
    ) { contentPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(contentPadding)
        ) {
            // Pinned crisp surface telemetry bar + compact route/presets bar (zero RenderEffect blur).
            Surface(
                color = MaterialTheme.colorScheme.surface,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    TelemetryHeaderBar(
                        telemetry = telemetry,
                        totalGainDb = trackGainDb + preampDb,
                        modifier = Modifier.padding(
                            start = horizontalPadding,
                            end = horizontalPadding,
                            top = 6.dp,
                            bottom = 6.dp
                        )
                    )
                    RouteAndPresetBar(
                        route = currentOutputRoute,
                        activePresetName = activePresetName,
                        autoSwitchEnabled = autoSwitchConfig.autoSwitchEnabled,
                        transitionsActive = transitionSettings.masterTransitionsEnabled &&
                            transitionSettings.autoCrossfadeEnabled,
                        onOpenTransitions = { showTransitionsSheet = true },
                        onOpenSheet = { showPresetsSheet = true },
                        modifier = Modifier.padding(
                            start = horizontalPadding,
                            end = horizontalPadding,
                            bottom = 8.dp
                        )
                    )
                }
            }

            // Strictly clipped pager between pinned header and opaque bottom navigator (zero overlap).
            HorizontalPager(
                state = pagerState,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .clipToBounds()
            ) { page ->
                when (page) {
                    0 -> EqPage(
                        settings = settings,
                        replayGain = replayGain,
                        trackGainDb = trackGainDb,
                        horizontalPadding = horizontalPadding,
                        viewModel = viewModel,
                        onImportPeqClick = {
                            importPeqLauncher.launch(arrayOf("text/plain", "application/json", "*/*"))
                        }
                    )

                    1 -> StereoPage(
                        settings = settings,
                        horizontalPadding = horizontalPadding,
                        viewModel = viewModel
                    )

                    2 -> ReverbPage(
                        settings = settings,
                        transitionSettings = transitionSettings,
                        horizontalPadding = horizontalPadding,
                        viewModel = viewModel,
                        onOpenTransitions = { showTransitionsSheet = true }
                    )
                }
            }

            // Opaque bottom navigator bar (zero bleed-through from scrolled cards).
            Surface(
                color = MaterialTheme.colorScheme.surface,
                tonalElevation = 2.dp,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    HorizontalDivider(
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)
                    )
                    PowerampBottomNavigator(
                        tabs = DSP_TABS,
                        currentPage = pagerState.currentPage,
                        pageOffsetFraction = pagerState.currentPageOffsetFraction,
                        onSelectTab = { index ->
                            coroutineScope.launch {
                                pagerState.animateScrollToPage(index)
                            }
                        },
                        modifier = Modifier.padding(
                            horizontal = horizontalPadding,
                            vertical = 10.dp
                        )
                    )
                }
            }
        }
    }

    if (showPresetsSheet) {
        NativeDspPresetsSheet(
            presets = presets,
            activePresetId = activePresetId,
            currentRoute = currentOutputRoute,
            autoSwitchConfig = autoSwitchConfig,
            onLoadPreset = { preset ->
                if (viewModel.loadPreset(preset.id)) {
                    showMessage("Loaded \"${preset.name}\"")
                }
            },
            onSaveCurrentPreset = { name, tag, pinToWired, overwriteId ->
                val saved = viewModel.saveCurrentAsPreset(
                    name = name,
                    deviceTag = tag,
                    pinToWired = pinToWired,
                    overwritePresetId = overwriteId
                )
                val verb = if (overwriteId != null) "Updated" else "Saved"
                showMessage("$verb \"${saved.name}\"")
            },
            onRenamePreset = { preset, newName, newTag ->
                if (viewModel.renamePreset(preset.id, newName, newTag)) {
                    showMessage("Renamed to \"$newName\"")
                }
            },
            onDeletePreset = { preset ->
                if (viewModel.deletePreset(preset.id)) {
                    showMessage("Deleted \"${preset.name}\"")
                }
            },
            onExportPreset = { preset ->
                pendingExportPreset = preset
                exportPresetLauncher.launch(NativeDspPresetJson.buildExportFileName(preset.name))
            },
            onSharePreset = { preset ->
                viewModel.sharePreset(
                    context = context,
                    preset = preset,
                    onLaunchShare = { chooser ->
                        runCatching { context.startActivity(chooser) }
                            .onFailure { showMessage("No app available to share JSON.") }
                    },
                    onFeedback = showMessage
                )
            },
            onImportPreset = {
                importPresetLauncher.launch(arrayOf("application/json", "text/plain", "*/*"))
            },
            onAutoSwitchEnabledChange = { enabled ->
                viewModel.setAutoSwitchEnabled(enabled)
            },
            onRoutePresetChange = { route, presetId ->
                viewModel.setRoutePreset(route, presetId)
            },
            onToggleWiredPin = { preset, pinned ->
                viewModel.toggleWiredSubProfile(preset.id, pinned)
            },
            onSelectWiredSubProfile = { preset ->
                if (viewModel.selectWiredSubProfile(preset.id)) {
                    showMessage("Wired profile: \"${preset.name}\"")
                }
            },
            onDismiss = { showPresetsSheet = false }
        )
    }

    if (showTransitionsSheet) {
        NativeDspTransitionsSheet(
            settings = transitionSettings,
            onUpdate = { viewModel.setTransitionSettings(it) },
            onResetDefaults = {
                viewModel.resetTransitionDefaults()
                showMessage("Transition defaults restored")
            },
            onDismiss = { showTransitionsSheet = false }
        )
    }
}

@Composable
private fun AbComparePill(
    isBypassed: Boolean,
    compDb: Float,
    enabled: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier
) {
    val pillShape = RoundedCornerShape(15.dp)
    val a11yText = when {
        !enabled -> "A/B compare unavailable while DSP is off"
        isBypassed -> "A/B compare: B bypass active, matched ${"%+.1f".format(Locale.ROOT, compDb)} dB. Tap for A DSP active."
        else -> "A/B compare: A DSP active. Tap for B loudness-matched bypass."
    }
    val activeBg = if (isBypassed) {
        MaterialTheme.colorScheme.tertiaryContainer
    } else {
        MaterialTheme.colorScheme.primaryContainer
    }
    val activeFg = if (isBypassed) {
        MaterialTheme.colorScheme.onTertiaryContainer
    } else {
        MaterialTheme.colorScheme.onPrimaryContainer
    }
    val inactiveFg = MaterialTheme.colorScheme.onSurfaceVariant

    Surface(
        shape = pillShape,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = modifier
            .width(56.dp)
            .height(30.dp)
            .alpha(if (enabled) 1f else 0.38f)
            .clip(pillShape)
            .border(
                width = 1.dp,
                color = if (isBypassed && enabled) {
                    MaterialTheme.colorScheme.tertiary.copy(alpha = 0.7f)
                } else {
                    MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.7f)
                },
                shape = pillShape
            )
            .semantics { contentDescription = a11yText }
            .clickable(enabled = enabled, onClick = onToggle)
    ) {
        Row(modifier = Modifier.fillMaxSize()) {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .background(if (!isBypassed) activeBg else Color.Transparent)
            ) {
                Text(
                    text = "A",
                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp),
                    fontWeight = if (!isBypassed) FontWeight.Bold else FontWeight.Medium,
                    color = if (!isBypassed) activeFg else inactiveFg,
                    maxLines = 1,
                    softWrap = false
                )
            }
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .background(if (isBypassed) activeBg else Color.Transparent)
            ) {
                Text(
                    text = "B",
                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp),
                    fontWeight = if (isBypassed) FontWeight.Bold else FontWeight.Medium,
                    color = if (isBypassed) activeFg else inactiveFg,
                    maxLines = 1,
                    softWrap = false
                )
            }
        }
    }
}

@Composable
private fun RouteAndPresetBar(
    route: OutputRoute,
    activePresetName: String?,
    autoSwitchEnabled: Boolean,
    transitionsActive: Boolean,
    onOpenTransitions: () -> Unit,
    onOpenSheet: () -> Unit,
    modifier: Modifier = Modifier
) {
    val pillShape = RoundedCornerShape(14.dp)
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        modifier = modifier
            .fillMaxWidth()
            .height(34.dp)
    ) {
        // Active Output Route chip
        Surface(
            shape = pillShape,
            color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.7f),
            modifier = Modifier
                .clip(pillShape)
                .clickable(onClick = onOpenSheet)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp)
            ) {
                Icon(
                    painter = painterResource(outputRouteIconRes(route)),
                    contentDescription = route.displayLabel,
                    tint = MaterialTheme.colorScheme.onSecondaryContainer,
                    modifier = Modifier.size(14.dp)
                )
                Text(
                    text = route.shortLabel,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                    maxLines = 1,
                    softWrap = false
                )
                if (autoSwitchEnabled) {
                    Box(
                        modifier = Modifier
                            .size(5.dp)
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.primary)
                    )
                }
            }
        }

        // Active preset badge (truncates cleanly at 360dp)
        Text(
            text = activePresetName ?: "Custom tuning",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .weight(1f)
                .clickable(onClick = onOpenSheet)
        )

        // Compact Fade / Transitions trigger chip
        Surface(
            shape = pillShape,
            color = if (transitionsActive) {
                MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.85f)
            } else {
                MaterialTheme.colorScheme.surfaceContainerHigh
            },
            modifier = Modifier
                .clip(pillShape)
                .border(
                    width = 1.dp,
                    color = if (transitionsActive) {
                        MaterialTheme.colorScheme.primary.copy(alpha = 0.6f)
                    } else {
                        MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f)
                    },
                    shape = pillShape
                )
                .clickable(onClick = onOpenTransitions)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(3.dp),
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp)
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_speed_24dp),
                    contentDescription = "Transitions",
                    tint = if (transitionsActive) {
                        MaterialTheme.colorScheme.onPrimaryContainer
                    } else {
                        MaterialTheme.colorScheme.primary
                    },
                    modifier = Modifier.size(14.dp)
                )
                Text(
                    text = "Fade",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = if (transitionsActive) {
                        MaterialTheme.colorScheme.onPrimaryContainer
                    } else {
                        MaterialTheme.colorScheme.primary
                    },
                    maxLines = 1,
                    softWrap = false
                )
            }
        }

        // Presets trigger pill
        Surface(
            shape = pillShape,
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            modifier = Modifier
                .clip(pillShape)
                .border(
                    width = 1.dp,
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f),
                    shape = pillShape
                )
                .clickable(onClick = onOpenSheet)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(3.dp),
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp)
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_tune_24dp),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(14.dp)
                )
                Text(
                    text = "Presets",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.primary,
                    maxLines = 1,
                    softWrap = false
                )
            }
        }
    }
}

@Composable
private fun TelemetryHeaderBar(
    telemetry: NativeDspTelemetry,
    totalGainDb: Float,
    modifier: Modifier = Modifier
) {
    // UI-side peak-hold for Stage 11 limiter GR (~1000 ms hold, smooth decay back to 0.0 dB).
    var heldGrDb by remember { mutableFloatStateOf(0f) }
    var lastPeakTimeMs by remember { mutableLongStateOf(0L) }
    val rawGrDb = if (telemetry.valid && telemetry.limiterGainReductionDb.isFinite()) {
        telemetry.limiterGainReductionDb.coerceAtMost(0f)
    } else {
        0f
    }

    LaunchedEffect(rawGrDb) {
        if (rawGrDb < heldGrDb - 0.01f) {
            heldGrDb = rawGrDb
            lastPeakTimeMs = SystemClock.elapsedRealtime()
        }
    }

    val isGrActive = heldGrDb < -0.05f
    LaunchedEffect(isGrActive) {
        if (!isGrActive) return@LaunchedEffect
        while (heldGrDb < -0.05f) {
            val elapsed = SystemClock.elapsedRealtime() - lastPeakTimeMs
            if (elapsed >= GR_PEAK_HOLD_MS) {
                val next = heldGrDb + GR_DECAY_DB_PER_TICK
                heldGrDb = if (next >= -0.05f) 0f else next
            }
            delay(GR_DECAY_TICK_MS)
        }
    }

    val displayGrDb = if (abs(heldGrDb) < 0.05f) 0f else heldGrDb
    val grClamping = displayGrDb < -0.05f

    val pillShape = RoundedCornerShape(20.dp)
    Surface(
        shape = pillShape,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        tonalElevation = 2.dp,
        modifier = modifier
            .fillMaxWidth()
            .height(54.dp)
            .border(
                width = 1.dp,
                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f),
                shape = pillShape
            )
    ) {
        Row(
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 8.dp)
        ) {
            TelemetryReadout(
                label = "Correlation",
                value = if (telemetry.valid) {
                    "%+.2f".format(Locale.ROOT, telemetry.correlation)
                } else {
                    "—"
                },
                modifier = Modifier.weight(1f)
            )
            TelemetryReadout(
                label = "Side/Mid",
                value = if (telemetry.valid) {
                    "%+.1f dB".format(Locale.ROOT, telemetry.sideMidDb)
                } else {
                    "—"
                },
                modifier = Modifier.weight(1f)
            )
            TelemetryReadout(
                label = "Track+Pre",
                value = "%+.1f dB".format(Locale.ROOT, totalGainDb),
                modifier = Modifier.weight(1f)
            )
            TelemetryReadout(
                label = "GR",
                value = "%.1f dB".format(Locale.ROOT, displayGrDb),
                valueColor = if (grClamping) {
                    MaterialTheme.colorScheme.error
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
                modifier = Modifier.weight(0.9f)
            )
        }
    }
}

@Composable
private fun PowerampBottomNavigator(
    tabs: List<String>,
    currentPage: Int,
    pageOffsetFraction: Float,
    onSelectTab: (Int) -> Unit,
    modifier: Modifier = Modifier
) {
    val containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
    val knobColor = MaterialTheme.colorScheme.primaryContainer
    val borderColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f)

    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .height(48.dp)
            .clip(CircleShape)
            .background(containerColor)
            .border(1.dp, borderColor, CircleShape)
            .padding(4.dp)
    ) {
        val tabWidthPx = constraints.maxWidth.toFloat() / tabs.size.coerceAtLeast(1)
        val fraction = (currentPage + pageOffsetFraction).coerceIn(0f, (tabs.size - 1).toFloat())
        val knobOffsetX = (fraction * tabWidthPx).roundToInt()

        // Sliding pill/knob indicator synced to HorizontalPager scroll fraction
        Box(
            modifier = Modifier
                .offset { IntOffset(knobOffsetX, 0) }
                .width(maxWidth / tabs.size)
                .fillMaxHeight()
                .clip(CircleShape)
                .background(knobColor)
        )

        Row(modifier = Modifier.fillMaxSize()) {
            tabs.forEachIndexed { index, label ->
                val isSelected = currentPage == index
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .clip(CircleShape)
                        .clickable { onSelectTab(index) }
                ) {
                    Text(
                        text = label,
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                        color = if (isSelected) {
                            MaterialTheme.colorScheme.onPrimaryContainer
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        maxLines = 1
                    )
                }
            }
        }
    }
}

@Composable
private fun EqPage(
    settings: NativeDspSettings,
    replayGain: ReplayGainState,
    trackGainDb: Float,
    horizontalPadding: androidx.compose.ui.unit.Dp,
    viewModel: NativeDspViewModel,
    onImportPeqClick: () -> Unit
) {
    LazyColumn(
        contentPadding = PaddingValues(
            start = horizontalPadding,
            end = horizontalPadding,
            top = PAGE_TOP_PADDING,
            bottom = PAGE_BOTTOM_PADDING
        ),
        verticalArrangement = Arrangement.spacedBy(16.dp),
        modifier = Modifier.fillMaxSize()
    ) {
        // 1. Tone settings FIRST
        item {
            SwitchCard(
                title = "Tone Shelves (Bass / Treble)",
                icon = painterResource(R.drawable.ic_edit_audio_24dp),
                checked = settings.toneEnabled && settings.dspEnabled,
                enabled = settings.dspEnabled,
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                onCheckedChange = { viewModel.setToneEnabled(it) }
            ) { cardPadding ->
                Column(
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.padding(cardPadding)
                ) {
                    DspSliderRow(
                        label = "Bass Shelf (100 Hz)",
                        value = settings.bassDb,
                        range = -12f..12f,
                        format = "%+.1f dB",
                        enabled = settings.dspEnabled && settings.toneEnabled,
                        onValueChangeFinished = { viewModel.setBassDb(it) },
                        onReset = { viewModel.setBassDb(0f) }
                    )
                    DspSliderRow(
                        label = "Treble Shelf (10 kHz)",
                        value = settings.trebleDb,
                        range = -12f..12f,
                        format = "%+.1f dB",
                        enabled = settings.dspEnabled && settings.toneEnabled,
                        onValueChangeFinished = { viewModel.setTrebleDb(it) },
                        onReset = { viewModel.setTrebleDb(0f) }
                    )
                }
            }
        }

        // 2. Parametric M/S EQ + Import PEQ Preset button
        item {
            SwitchCard(
                title = "Parametric M/S EQ",
                icon = painterResource(R.drawable.ic_graphic_eq_24dp),
                checked = settings.eqEnabled && settings.dspEnabled,
                enabled = settings.dspEnabled,
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                onCheckedChange = { viewModel.setEqEnabled(it) }
            ) { cardPadding ->
                Column(
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    modifier = Modifier.padding(cardPadding)
                ) {
                    OutlinedButton(
                        onClick = onImportPeqClick,
                        enabled = settings.dspEnabled,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_file_open_24dp),
                            contentDescription = null
                        )
                        Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                        Text("Import PEQ Preset (.txt / .json)")
                    }

                    PeqResponseCurve(
                        settings = settings,
                        modifier = Modifier.fillMaxWidth()
                    )

                    DspSliderRow(
                        label = "EQ Preamp",
                        value = settings.eqPreampDb,
                        range = -24f..12f,
                        format = "%+.1f dB",
                        enabled = settings.dspEnabled && settings.eqEnabled,
                        onValueChangeFinished = { viewModel.setEqPreampDb(it) },
                        onReset = { viewModel.setEqPreampDb(0f) }
                    )

                    settings.peqBands.forEachIndexed { index, band ->
                        if (index > 0) HorizontalDivider()
                        PeqBandEditor(
                            band = band,
                            index = index,
                            enabled = settings.dspEnabled && settings.eqEnabled,
                            onUpdate = { viewModel.updatePeqBand(it) },
                            onRemove = { viewModel.removePeqBand(band.id) }
                        )
                    }

                    OutlinedButton(
                        onClick = { viewModel.addPeqBand() },
                        enabled = settings.dspEnabled && settings.peqBands.size < 32,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Add PEQ Band (${settings.peqBands.size}/32)")
                    }
                }
            }
        }

        // 3. ReplayGain Preamp & Auto Preamp (single source of truth via EqualizerManager)
        item {
            TitledCard(
                title = "ReplayGain Preamp & Auto Headroom",
                icon = painterResource(R.drawable.ic_sound_sampler_24dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                modifier = Modifier.fillMaxWidth()
            ) { cardPadding ->
                Column(
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.padding(cardPadding)
                ) {
                    Text(
                        text = "Mode: ${replayGain.mode.name}  •  Track Gain: %+.2f dB  •  Trim: %+.1f dB  •  Total: %+.2f dB".format(
                            Locale.ROOT,
                            trackGainDb,
                            settings.preampDb,
                            trackGainDb + settings.preampDb
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        listOf(
                            ReplayGainMode.Off to "Off",
                            ReplayGainMode.Track to "Track",
                            ReplayGainMode.Album to "Album"
                        ).forEach { (mode, label) ->
                            FilterChip(
                                selected = replayGain.mode == mode,
                                enabled = settings.dspEnabled,
                                onClick = { viewModel.setReplayGainMode(mode) },
                                label = { Text(label) },
                                modifier = Modifier.weight(1f)
                            )
                        }
                    }

                    if (replayGain != ReplayGainState.Unspecified) {
                        DspSliderRow(
                            label = "RG Preamp (with tag)",
                            value = replayGain.preamp,
                            range = -15f..15f,
                            format = "%+.1f dB",
                            enabled = settings.dspEnabled,
                            onValueChangeFinished = { viewModel.setReplayGainPreamp(it) },
                            onReset = { viewModel.setReplayGainPreamp(0f) }
                        )
                        DspSliderRow(
                            label = "RG Preamp (no tag)",
                            value = replayGain.preampWithoutGain,
                            range = -15f..15f,
                            format = "%+.1f dB",
                            enabled = settings.dspEnabled,
                            onValueChangeFinished = { viewModel.setReplayGainPreampWithoutTag(it) },
                            onReset = { viewModel.setReplayGainPreampWithoutTag(0f) }
                        )
                    }

                    DspSliderRow(
                        label = "Native Stage Trim",
                        value = settings.preampDb,
                        range = -15f..15f,
                        format = "%+.1f dB",
                        enabled = settings.dspEnabled,
                        onValueChangeFinished = { viewModel.setPreampDb(it) },
                        onReset = { viewModel.setPreampDb(0f) }
                    )

                    HorizontalDivider()

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "ISO 226 Auto-Headroom",
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Medium
                            )
                            Text(
                                text = "Shares headroom budget with ReplayGain/PEQ to avoid double-attenuation.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Spacer(Modifier.width(12.dp))
                        Switch(
                            checked = settings.iso226AutoHeadroom,
                            enabled = settings.dspEnabled,
                            onCheckedChange = { viewModel.setIso226AutoHeadroom(it) }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun StereoPage(
    settings: NativeDspSettings,
    horizontalPadding: androidx.compose.ui.unit.Dp,
    viewModel: NativeDspViewModel
) {
    LazyColumn(
        contentPadding = PaddingValues(
            start = horizontalPadding,
            end = horizontalPadding,
            top = PAGE_TOP_PADDING,
            bottom = PAGE_BOTTOM_PADDING
        ),
        verticalArrangement = Arrangement.spacedBy(16.dp),
        modifier = Modifier.fillMaxSize()
    ) {
        // 1. Stereo Widener FIRST
        item {
            TitledCard(
                title = "Stereo Widener (M/S)",
                icon = painterResource(R.drawable.ic_equalizer_24dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                modifier = Modifier.fillMaxWidth()
            ) { cardPadding ->
                Column(
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.padding(cardPadding)
                ) {
                    DspSliderRow(
                        label = "Width (-0.90 mono-ish to +0.90 wide)",
                        value = settings.stereoWidth,
                        range = -0.90f..0.90f,
                        format = "%+.2f",
                        enabled = settings.dspEnabled,
                        onValueChangeFinished = { viewModel.setStereoWidth(it) },
                        onReset = { viewModel.setStereoWidth(0f) }
                    )
                }
            }
        }

        // 2. ISO 226:2023 Adaptive Loudness
        item {
            SwitchCard(
                title = "ISO 226:2023 Loudness",
                icon = painterResource(R.drawable.ic_volume_up_24dp),
                checked = settings.iso226Enabled && settings.dspEnabled,
                enabled = settings.dspEnabled,
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                onCheckedChange = { viewModel.setIso226Enabled(it) }
            ) { cardPadding ->
                Column(
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.padding(cardPadding)
                ) {
                    Text(
                        text = "Compensation Mode",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    ButtonGroup(
                        onSelected = { mode -> viewModel.setIso226Mode(mode) },
                        buttonItems = NativeDspIso226Mode.entries,
                        buttonTextResolver = { it.label },
                        buttonStateResolver = { it == settings.iso226Mode },
                        modifier = Modifier.fillMaxWidth()
                    )
                    DspSliderRow(
                        label = "Reference Phon",
                        value = settings.iso226ReferencePhon,
                        range = 60f..95f,
                        format = "%.0f phon",
                        preserveTypedInteger = true,
                        enabled = settings.dspEnabled && settings.iso226Enabled,
                        onValueChangeFinished = { viewModel.setIso226ReferencePhon(it) }
                    )
                    DspSliderRow(
                        label = "Listening SPL",
                        value = settings.iso226ManualSpl,
                        range = 40f..110f,
                        format = "%.0f dB",
                        preserveTypedInteger = true,
                        enabled = settings.dspEnabled && settings.iso226Enabled,
                        onValueChangeFinished = { viewModel.setIso226ManualSpl(it) }
                    )
                }
            }
        }

        // 3. L/R Balance
        item {
            TitledCard(
                title = "L / R Balance",
                icon = painterResource(R.drawable.ic_instant_mix_24dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                modifier = Modifier.fillMaxWidth()
            ) { cardPadding ->
                Column(
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.padding(cardPadding)
                ) {
                    DspSliderRow(
                        label = "Balance (attenuation-only)",
                        value = settings.balance,
                        range = -1.00f..1.00f,
                        format = "%+.2f",
                        enabled = settings.dspEnabled,
                        onValueChangeFinished = { viewModel.setBalance(it) },
                        onReset = { viewModel.setBalance(0f) }
                    )
                }
            }
        }
    }
}

@Composable
private fun ReverbPage(
    settings: NativeDspSettings,
    transitionSettings: TransitionSettings,
    horizontalPadding: androidx.compose.ui.unit.Dp,
    viewModel: NativeDspViewModel,
    onOpenTransitions: () -> Unit
) {
    LazyColumn(
        contentPadding = PaddingValues(
            start = horizontalPadding,
            end = horizontalPadding,
            top = PAGE_TOP_PADDING,
            bottom = PAGE_BOTTOM_PADDING
        ),
        verticalArrangement = Arrangement.spacedBy(16.dp),
        modifier = Modifier.fillMaxSize()
    ) {
        // 1. Reverb FIRST
        item {
            SwitchCard(
                title = "Plate Reverb",
                icon = painterResource(R.drawable.ic_headphones_24dp),
                checked = settings.reverbEnabled && settings.dspEnabled,
                enabled = settings.dspEnabled,
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                onCheckedChange = { viewModel.setReverbEnabled(it) }
            ) { cardPadding ->
                Column(
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.padding(cardPadding)
                ) {
                    LazyRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        items(NativeDspReverbPreset.entries) { preset ->
                            FilterChip(
                                selected = settings.reverbPreset == preset,
                                onClick = { viewModel.applyReverbPreset(preset) },
                                enabled = settings.dspEnabled,
                                label = { Text(preset.label) }
                            )
                        }
                    }

                    DspSliderRow(
                        label = "Mix",
                        value = settings.reverbMix,
                        range = 0f..1f,
                        format = "%.2f",
                        enabled = settings.dspEnabled && settings.reverbEnabled,
                        onValueChangeFinished = { viewModel.setReverbMix(it) }
                    )
                    DspSliderRow(
                        label = "Size",
                        value = settings.reverbSize,
                        range = 0f..1f,
                        format = "%.2f",
                        enabled = settings.dspEnabled && settings.reverbEnabled,
                        onValueChangeFinished = { viewModel.setReverbSize(it) }
                    )
                    DspSliderRow(
                        label = "Fade",
                        value = settings.reverbFade,
                        range = 0f..1f,
                        format = "%.2f",
                        enabled = settings.dspEnabled && settings.reverbEnabled,
                        onValueChangeFinished = { viewModel.setReverbFade(it) }
                    )
                    DspSliderRow(
                        label = "Damp",
                        value = settings.reverbDamp,
                        range = 0f..1f,
                        format = "%.2f",
                        enabled = settings.dspEnabled && settings.reverbEnabled,
                        onValueChangeFinished = { viewModel.setReverbDamp(it) }
                    )
                    DspSliderRow(
                        label = "Filter",
                        value = settings.reverbFilter,
                        range = 0f..1f,
                        format = "%.2f",
                        enabled = settings.dspEnabled && settings.reverbEnabled,
                        onValueChangeFinished = { viewModel.setReverbFilter(it) }
                    )
                    DspSliderRow(
                        label = "Pre-delay",
                        value = settings.reverbPreDelay,
                        range = 0f..1f,
                        format = "%.2f",
                        enabled = settings.dspEnabled && settings.reverbEnabled,
                        onValueChangeFinished = { viewModel.setReverbPreDelay(it) }
                    )
                    DspSliderRow(
                        label = "Pre-delay Mix",
                        value = settings.reverbPreDelayMix,
                        range = 0f..1f,
                        format = "%.2f",
                        enabled = settings.dspEnabled && settings.reverbEnabled,
                        onValueChangeFinished = { viewModel.setReverbPreDelayMix(it) }
                    )
                    DspSliderRow(
                        label = "Wet HPF (0 = bypass)",
                        value = settings.reverbWetHpfHz,
                        range = 0f..400f,
                        format = "%.0f Hz",
                        preserveTypedInteger = true,
                        enabled = settings.dspEnabled && settings.reverbEnabled,
                        onValueChangeFinished = { viewModel.setReverbWetHpfHz(it) }
                    )

                    Row(
                        horizontalArrangement = Arrangement.Center,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        TextButton(
                            onClick = { viewModel.applyReverbPreset(settings.reverbPreset) },
                            enabled = settings.dspEnabled
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_restart_alt_24dp),
                                contentDescription = null
                            )
                            Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                            Text("Reset to ${settings.reverbPreset.label}")
                        }
                    }
                }
            }
        }

        // 2. Engine controls
        item {
            TitledCard(
                title = "Engine & Output",
                icon = painterResource(R.drawable.ic_instant_mix_24dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                modifier = Modifier.fillMaxWidth()
            ) { cardPadding ->
                Column(
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    modifier = Modifier.padding(cardPadding)
                ) {
                    Text(
                        text = "Resampler Quality",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    ButtonGroup(
                        onSelected = { quality -> viewModel.setSoxrQuality(quality) },
                        buttonItems = listOf(
                            NativeDspAudioProcessor.QUALITY_HQ,
                            NativeDspAudioProcessor.QUALITY_VHQ
                        ),
                        buttonTextResolver = { quality ->
                            if (quality == NativeDspAudioProcessor.QUALITY_VHQ) {
                                "SOXR_VHQ"
                            } else {
                                "SOXR_HQ"
                            }
                        },
                        buttonStateResolver = { quality -> quality == settings.soxrQuality },
                        modifier = Modifier.fillMaxWidth()
                    )

                    HorizontalDivider()

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Float32 Output",
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Medium
                            )
                            Text(
                                text = "Default off — clamped 16-bit PCM is safest on the default audio sink.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Spacer(Modifier.width(12.dp))
                        Switch(
                            checked = settings.floatOutputEnabled,
                            onCheckedChange = { viewModel.setFloatOutputEnabled(it) }
                        )
                    }
                }
            }
        }

        // 3. Fade & Crossfade live status + tap-to-open link to Transitions sheet
        item {
            val statusSummary = remember(transitionSettings) {
                if (!transitionSettings.masterTransitionsEnabled) {
                    "Off — instant cuts on skip, seek, and play/pause"
                } else {
                    val autoLabel = if (transitionSettings.autoCrossfadeEnabled) {
                        "Auto ${transitionSettings.autoCrossfadeMs} ms"
                    } else {
                        "Auto gapless"
                    }
                    "$autoLabel • ${transitionSettings.curve.label} • Manual ${transitionSettings.manualFadeOutMs}/${transitionSettings.manualFadeInMs} ms • Seek ${transitionSettings.seekFadeOutMs}/${transitionSettings.seekFadeInMs} ms • Play/Pause ${transitionSettings.pauseFadeOutMs}/${transitionSettings.playFadeInMs} ms"
                }
            }
            TitledCard(
                title = "Fade & Crossfade",
                icon = painterResource(R.drawable.ic_speed_24dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onOpenTransitions)
            ) { cardPadding ->
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(cardPadding)
                ) {
                    Text(
                        text = statusSummary,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f)
                    )
                    TextButton(onClick = onOpenTransitions) {
                        Text("Configure")
                    }
                }
            }
        }
    }
}

private const val GR_PEAK_HOLD_MS = 1000L
private const val GR_DECAY_TICK_MS = 50L
private const val GR_DECAY_DB_PER_TICK = 0.35f
private const val PEQ_CURVE_MIN_FREQ = 20.0
private const val PEQ_CURVE_MAX_FREQ = 20000.0
private const val PEQ_MIN_Q = 0.1
private const val PEQ_MAX_Q = 20.0

private fun freqToX(
    freqHz: Double,
    width: Float,
    minHz: Double = PEQ_CURVE_MIN_FREQ,
    maxHz: Double = PEQ_CURVE_MAX_FREQ
): Float {
    val logMin = log10(minHz)
    val logSpan = log10(maxHz) - logMin
    return (((log10(freqHz.coerceIn(minHz, maxHz)) - logMin) / logSpan) * width).toFloat()
}

private fun freqToSlider(
    freqHz: Float,
    minHz: Double = PEQ_CURVE_MIN_FREQ,
    maxHz: Double = PEQ_CURVE_MAX_FREQ
): Float {
    val clamped = freqHz.toDouble().coerceIn(minHz, maxHz)
    return (ln(clamped / minHz) / ln(maxHz / minHz)).toFloat()
}

private fun sliderToFreq(
    t: Float,
    minHz: Double = PEQ_CURVE_MIN_FREQ,
    maxHz: Double = PEQ_CURVE_MAX_FREQ
): Float {
    val raw = minHz * (maxHz / minHz).pow(t.coerceIn(0f, 1f).toDouble())
    val rounded = if (raw < 1000.0) {
        raw.roundToInt().toDouble()
    } else {
        (raw / 10.0).roundToInt() * 10.0
    }
    return rounded.coerceIn(minHz, maxHz).toFloat()
}

private fun qToSlider(
    q: Float,
    minQ: Double = PEQ_MIN_Q,
    maxQ: Double = PEQ_MAX_Q
): Float {
    val clamped = q.toDouble().coerceIn(minQ, maxQ)
    return (ln(clamped / minQ) / ln(maxQ / minQ)).toFloat()
}

private fun sliderToQ(
    t: Float,
    minQ: Double = PEQ_MIN_Q,
    maxQ: Double = PEQ_MAX_Q
): Float {
    val raw = minQ * (maxQ / minQ).pow(t.coerceIn(0f, 1f).toDouble())
    val rounded = (raw * 100.0).roundToInt() / 100.0
    return rounded.coerceIn(minQ, maxQ).toFloat()
}

@Composable
private fun TelemetryReadout(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
    valueColor: Color = MaterialTheme.colorScheme.primary
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = modifier.padding(horizontal = 2.dp)
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Clip
        )
        Text(
            text = value,
            style = MaterialTheme.typography.labelLarge.copy(fontSize = 12.5.sp),
            fontWeight = FontWeight.Bold,
            color = valueColor,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Clip
        )
    }
}

private data class PeqCurveData(
    val freqs: DoubleArray,
    val midDb: FloatArray,
    val sideDb: FloatArray,
    val hasDistinctSide: Boolean,
    val maxRangeDb: Float
)

@Composable
private fun PeqResponseCurve(
    settings: NativeDspSettings,
    modifier: Modifier = Modifier
) {
    val curveData = remember(
        settings.eqEnabled,
        settings.toneEnabled,
        settings.bassDb,
        settings.trebleDb,
        settings.peqBands
    ) {
        val sampleCount = 128
        val freqs = DoubleArray(sampleCount)
        val midDb = FloatArray(sampleCount)
        val sideDb = FloatArray(sampleCount)

        val midFilters = ArrayList<NativeDspBiquadCoeffs>()
        val sideFilters = ArrayList<NativeDspBiquadCoeffs>()
        var hasDistinctMs = false

        if (settings.eqEnabled) {
            for (band in settings.peqBands) {
                if (!band.enabled) continue
                val c = NativeDspBiquadCoeffs.compute(
                    type = band.filterType,
                    freqHz = band.freqHz.toDouble(),
                    gainDb = band.gainDb.toDouble(),
                    q = band.q.toDouble(),
                    sampleRate = NativeDspBiquadMath.SAMPLE_RATE_HZ,
                    enabled = true
                )
                if (c.isBypassed) continue
                when (band.routing) {
                    NativeDspChannelRouting.STEREO -> {
                        midFilters.add(c)
                        sideFilters.add(c)
                    }
                    NativeDspChannelRouting.MID -> {
                        midFilters.add(c)
                        hasDistinctMs = true
                    }
                    NativeDspChannelRouting.SIDE -> {
                        sideFilters.add(c)
                        hasDistinctMs = true
                    }
                    NativeDspChannelRouting.LEFT,
                    NativeDspChannelRouting.RIGHT -> {
                        midFilters.add(c)
                        sideFilters.add(c)
                    }
                }
            }
        }

        if (settings.toneEnabled) {
            val bass = NativeDspBiquadCoeffs.compute(
                type = NativeDspFilterType.LOW_SHELF,
                freqHz = NativeDspBiquadMath.BASS_SHELF_HZ,
                gainDb = settings.bassDb.toDouble(),
                q = NativeDspBiquadMath.TONE_SHELF_Q,
                sampleRate = NativeDspBiquadMath.SAMPLE_RATE_HZ,
                enabled = abs(settings.bassDb) > 1.0e-5f
            )
            if (!bass.isBypassed) {
                midFilters.add(bass)
                sideFilters.add(bass)
            }
            val treble = NativeDspBiquadCoeffs.compute(
                type = NativeDspFilterType.HIGH_SHELF,
                freqHz = NativeDspBiquadMath.TREBLE_SHELF_HZ,
                gainDb = settings.trebleDb.toDouble(),
                q = NativeDspBiquadMath.TONE_SHELF_Q,
                sampleRate = NativeDspBiquadMath.SAMPLE_RATE_HZ,
                enabled = abs(settings.trebleDb) > 1.0e-5f
            )
            if (!treble.isBypassed) {
                midFilters.add(treble)
                sideFilters.add(treble)
            }
        }

        val logRatio = PEQ_CURVE_MAX_FREQ / PEQ_CURVE_MIN_FREQ
        var peakAbsDb = 0f
        for (i in 0 until sampleCount) {
            val frac = i.toDouble() / (sampleCount - 1)
            val freq = PEQ_CURVE_MIN_FREQ * logRatio.pow(frac)
            freqs[i] = freq
            var mDb = 0.0
            for (c in midFilters) {
                mDb += 20.0 * log10(max(1.0e-6, c.magnitudeAt(freq, NativeDspBiquadMath.SAMPLE_RATE_HZ)))
            }
            var sDb = 0.0
            for (c in sideFilters) {
                sDb += 20.0 * log10(max(1.0e-6, c.magnitudeAt(freq, NativeDspBiquadMath.SAMPLE_RATE_HZ)))
            }
            val mf = if (mDb.isFinite()) mDb.toFloat() else 0f
            val sf = if (sDb.isFinite()) sDb.toFloat() else 0f
            midDb[i] = mf
            sideDb[i] = sf
            peakAbsDb = max(peakAbsDb, max(abs(mf), abs(sf)))
        }

        // Default ±12 dB; auto-range cleanly up to ±15/±18/±24 dB to fit larger boosts/cuts.
        val rangeDb = when {
            peakAbsDb <= 12f -> 12f
            peakAbsDb <= 15f -> 15f
            peakAbsDb <= 18f -> 18f
            else -> min(30f, (ceil(peakAbsDb / 6f) * 6f))
        }

        PeqCurveData(
            freqs = freqs,
            midDb = midDb,
            sideDb = sideDb,
            hasDistinctSide = hasDistinctMs,
            maxRangeDb = rangeDb
        )
    }

    val isActive = settings.dspEnabled && (settings.eqEnabled || settings.toneEnabled)
    val midColor = if (isActive) {
        MaterialTheme.colorScheme.primary
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f)
    }
    val sideColor = if (isActive) {
        MaterialTheme.colorScheme.tertiary
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.30f)
    }
    val gridColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.40f)
    val zeroLineColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.85f)
    val surfaceBg = MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.55f)
    val labelColor = MaterialTheme.colorScheme.onSurfaceVariant
    val textMeasurer = rememberTextMeasurer()
    val tickLabelStyle: TextStyle = MaterialTheme.typography.labelSmall.copy(
        fontSize = 9.5.sp,
        color = labelColor.copy(alpha = 0.8f)
    )
    val tickDefs = remember {
        listOf(
            20.0 to "20",
            100.0 to "100",
            1000.0 to "1k",
            3000.0 to "3k",
            10000.0 to "10k",
            20000.0 to "20k"
        )
    }

    Column(
        verticalArrangement = Arrangement.spacedBy(4.dp),
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(surfaceBg)
            .border(
                width = 1.dp,
                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f),
                shape = RoundedCornerShape(12.dp)
            )
            .padding(horizontal = 10.dp, vertical = 8.dp)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                LegendChip(
                    color = midColor,
                    label = if (curveData.hasDistinctSide) "Mid" else "Response"
                )
                if (curveData.hasDistinctSide) {
                    LegendChip(color = sideColor, label = "Side")
                }
            }
            Text(
                text = if (isActive) {
                    "±%.0f dB".format(Locale.ROOT, curveData.maxRangeDb)
                } else {
                    "Bypassed"
                },
                style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                color = labelColor,
                maxLines = 1
            )
        }

        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(104.dp)
                .clipToBounds()
        ) {
            val w = size.width
            val h = size.height
            val midY = h * 0.5f
            val yScale = (h * 0.44f) / curveData.maxRangeDb

            // Faint horizontal dB guide lines (±6 dB on ±12/±15 dB scales)
            val dbStep = if (curveData.maxRangeDb <= 15f) 6f else 12f
            var guideDb = dbStep
            while (guideDb < curveData.maxRangeDb) {
                val yUp = midY - guideDb * yScale
                val yDn = midY + guideDb * yScale
                drawLine(gridColor, Offset(0f, yUp), Offset(w, yUp), strokeWidth = 1f)
                drawLine(gridColor, Offset(0f, yDn), Offset(w, yDn), strokeWidth = 1f)
                guideDb += dbStep
            }

            // Clear 0 dB baseline
            drawLine(zeroLineColor, Offset(0f, midY), Offset(w, midY), strokeWidth = 1.5f)

            // Logarithmic vertical frequency guides at 100 Hz, 1 kHz, 3 kHz, 10 kHz
            val guideFreqs = doubleArrayOf(100.0, 1000.0, 3000.0, 10000.0)
            for (f in guideFreqs) {
                val x = freqToX(f, w)
                drawLine(gridColor, Offset(x, 0f), Offset(x, h), strokeWidth = 1f)
            }

            val n = curveData.midDb.size
            val midPath = Path()
            val fillPath = Path()
            for (i in 0 until n) {
                val x = freqToX(curveData.freqs[i], w)
                val clamped = curveData.midDb[i].coerceIn(-curveData.maxRangeDb, curveData.maxRangeDb)
                val y = midY - clamped * yScale
                if (i == 0) {
                    midPath.moveTo(x, y)
                    fillPath.moveTo(x, midY)
                    fillPath.lineTo(x, y)
                } else {
                    midPath.lineTo(x, y)
                    fillPath.lineTo(x, y)
                }
            }
            fillPath.lineTo(w, midY)
            fillPath.close()

            drawPath(
                path = fillPath,
                color = midColor.copy(alpha = if (isActive) 0.14f else 0.05f)
            )
            drawPath(
                path = midPath,
                color = midColor,
                style = Stroke(
                    width = if (isActive) 2.5f else 1.5f,
                    cap = StrokeCap.Round,
                    join = StrokeJoin.Round
                )
            )

            if (curveData.hasDistinctSide) {
                val sidePath = Path()
                for (i in 0 until n) {
                    val x = freqToX(curveData.freqs[i], w)
                    val clamped = curveData.sideDb[i].coerceIn(-curveData.maxRangeDb, curveData.maxRangeDb)
                    val y = midY - clamped * yScale
                    if (i == 0) sidePath.moveTo(x, y) else sidePath.lineTo(x, y)
                }
                drawPath(
                    path = sidePath,
                    color = sideColor,
                    style = Stroke(
                        width = if (isActive) 2f else 1.25f,
                        cap = StrokeCap.Round,
                        join = StrokeJoin.Round,
                        pathEffect = PathEffect.dashPathEffect(floatArrayOf(8f, 6f), 0f)
                    )
                )
            }
        }

        // Exact log10-aligned X-axis labels driven by the same freqToX() helper as the curve & guides
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(14.dp)
        ) {
            val w = size.width
            val minGapPx = 4.dp.toPx()
            val measured = tickDefs.map { (freq, text) ->
                freq to textMeasurer.measure(
                    text = text,
                    style = tickLabelStyle,
                    maxLines = 1,
                    softWrap = false
                )
            }
            val positions = FloatArray(measured.size)
            positions[0] = 0f
            positions[measured.lastIndex] = (w - measured.last().second.size.width).coerceAtLeast(0f)

            for (i in 1 until measured.lastIndex) {
                val (freq, result) = measured[i]
                val tw = result.size.width.toFloat()
                val centeredX = freqToX(freq, w) - tw * 0.5f
                val minAllowed = positions[i - 1] + measured[i - 1].second.size.width + minGapPx
                positions[i] = centeredX.coerceAtLeast(minAllowed)
            }
            // Pull labels left if needed so 10k (at 90%) never overlaps right-aligned 20k on narrow screens
            for (i in measured.lastIndex - 1 downTo 1) {
                val tw = measured[i].second.size.width.toFloat()
                val maxAllowed = positions[i + 1] - tw - minGapPx
                if (positions[i] > maxAllowed) {
                    positions[i] = maxAllowed.coerceAtLeast(0f)
                }
            }
            for (i in measured.indices) {
                drawText(
                    textLayoutResult = measured[i].second,
                    topLeft = Offset(positions[i], 0f)
                )
            }
        }
    }
}

@Composable
private fun LegendChip(
    color: Color,
    label: String
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Box(
            modifier = Modifier
                .size(8.dp)
                .clip(CircleShape)
                .background(color)
        )
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DspSliderRow(
    label: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    format: String,
    enabled: Boolean,
    onValueChangeFinished: (Float) -> Unit,
    onReset: (() -> Unit)? = null,
    sliderRange: ClosedFloatingPointRange<Float> = range,
    toSlider: (Float) -> Float = { it },
    fromSlider: (Float) -> Float = { it },
    editorUnit: String? = null,
    editorDecimals: Int? = null,
    preserveTypedInteger: Boolean = false
) {
    val haptics = LocalHapticFeedback.current
    val sliderState = rememberSliderState(
        value = toSlider(value).coerceIn(sliderRange.start, sliderRange.endInclusive),
        trackRange = sliderRange
    )
    var isDragging by remember { mutableStateOf(false) }
    var showNumericEditor by remember { mutableStateOf(false) }

    LaunchedEffect(value) {
        if (!isDragging) {
            sliderState.value = toSlider(value).coerceIn(sliderRange.start, sliderRange.endInclusive)
        }
    }
    val displayValue = if (isDragging) {
        fromSlider(sliderState.value).coerceIn(range.start, range.endInclusive)
    } else {
        value.coerceIn(range.start, range.endInclusive)
    }

    val (inferredDecimals, inferredUnit) = remember(format) { inferNumericEditorMeta(format) }
    val resolvedDecimals = editorDecimals ?: inferredDecimals
    val resolvedUnit = editorUnit ?: inferredUnit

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
            if (onReset != null) {
                IconButton(
                    onClick = onReset,
                    enabled = enabled,
                    modifier = Modifier.height(28.dp)
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_restart_alt_24dp),
                        contentDescription = "Reset $label"
                    )
                }
            }
            Text(
                text = format.format(Locale.ROOT, displayValue),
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
                        onLongClickLabel = "Enter value",
                        onLongClick = {
                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                            showNumericEditor = true
                        }
                    )
                    .padding(horizontal = 4.dp, vertical = 2.dp)
                    .width(70.dp)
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
                onValueChangeFinished(fromSlider(sliderState.value).coerceIn(range.start, range.endInclusive))
            },
            enabled = enabled,
            modifier = Modifier.fillMaxWidth()
        )
    }

    if (showNumericEditor) {
        NumericValueEditorDialog(
            label = label,
            currentValue = value,
            range = range,
            unit = resolvedUnit,
            decimals = resolvedDecimals,
            preserveTypedInteger = preserveTypedInteger,
            onApply = { typedValue ->
                isDragging = false
                sliderState.value = toSlider(typedValue).coerceIn(sliderRange.start, sliderRange.endInclusive)
                onValueChangeFinished(typedValue)
            },
            onDismiss = { showNumericEditor = false }
        )
    }
}

private fun inferNumericEditorMeta(format: String): Pair<Int, String> {
    val decimals = Regex("\\.(\\d+)f").find(format)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 2
    val unit = format.replace(Regex("%[+\\-0 #]*\\d*(\\.\\d+)?f"), "").trim()
    return decimals to unit
}

@Composable
private fun PeqBandEditor(
    band: NativeDspPeqBand,
    index: Int,
    enabled: Boolean,
    onUpdate: (NativeDspPeqBand) -> Unit,
    onRemove: () -> Unit
) {
    Column(
        verticalArrangement = Arrangement.spacedBy(6.dp),
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(
                text = "Band ${index + 1}",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f)
            )
            Switch(
                checked = band.enabled,
                enabled = enabled,
                onCheckedChange = { onUpdate(band.copy(enabled = it)) }
            )
            IconButton(
                onClick = onRemove,
                enabled = enabled
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_delete_24dp),
                    contentDescription = "Remove band ${index + 1}"
                )
            }
        }

        LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            items(NativeDspFilterType.entries) { filterType ->
                FilterChip(
                    selected = band.typeId == filterType.nativeId,
                    enabled = enabled && band.enabled,
                    onClick = { onUpdate(band.copy(typeId = filterType.nativeId)) },
                    label = { Text(filterType.label) }
                )
            }
        }

        LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            items(NativeDspChannelRouting.entries) { routing ->
                FilterChip(
                    selected = band.routingId == routing.nativeId,
                    enabled = enabled && band.enabled,
                    onClick = { onUpdate(band.copy(routingId = routing.nativeId)) },
                    label = { Text(routing.label) }
                )
            }
        }

        DspSliderRow(
            label = "Frequency",
            value = band.freqHz,
            range = 20f..20000f,
            format = "%.0f Hz",
            preserveTypedInteger = true,
            enabled = enabled && band.enabled,
            sliderRange = 0f..1f,
            toSlider = ::freqToSlider,
            fromSlider = ::sliderToFreq,
            onValueChangeFinished = { onUpdate(band.copy(freqHz = it)) }
        )
        DspSliderRow(
            label = "Gain",
            value = band.gainDb,
            range = -24f..24f,
            format = "%+.1f dB",
            enabled = enabled && band.enabled,
            onValueChangeFinished = { onUpdate(band.copy(gainDb = it)) }
        )
        DspSliderRow(
            label = "Q",
            value = band.q,
            range = 0.1f..20f,
            format = "%.2f",
            enabled = enabled && band.enabled,
            sliderRange = 0f..1f,
            toSlider = ::qToSlider,
            fromSlider = ::sliderToQ,
            onValueChangeFinished = { onUpdate(band.copy(q = it)) }
        )
    }
}
