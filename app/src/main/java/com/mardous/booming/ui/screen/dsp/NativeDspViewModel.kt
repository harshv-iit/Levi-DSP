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

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.mardous.booming.core.model.equalizer.ReplayGainState
import com.mardous.booming.data.model.replaygain.ReplayGainMode
import com.mardous.booming.extensions.files.getFileProviderUri
import com.mardous.booming.playback.dsp.NativeDspAutoSwitchConfig
import com.mardous.booming.playback.dsp.NativeDspIso226Mode
import com.mardous.booming.playback.dsp.NativeDspPeqBand
import com.mardous.booming.playback.dsp.NativeDspPeqPresetParser
import com.mardous.booming.playback.dsp.NativeDspPreset
import com.mardous.booming.playback.dsp.NativeDspPresetJson
import com.mardous.booming.playback.dsp.NativeDspRepository
import com.mardous.booming.playback.dsp.NativeDspReverbPreset
import com.mardous.booming.playback.dsp.NativeDspSettings
import com.mardous.booming.playback.dsp.NativeDspTelemetry
import com.mardous.booming.playback.dsp.OutputRoute
import com.mardous.booming.playback.dsp.PresetImportResult
import com.mardous.booming.playback.dsp.TransitionSettings
import com.mardous.booming.playback.equalizer.EqualizerManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

class NativeDspViewModel(
    private val repository: NativeDspRepository,
    private val equalizerManager: EqualizerManager
) : ViewModel() {

    val settings: StateFlow<NativeDspSettings> = repository.settings
    val presets: StateFlow<List<NativeDspPreset>> = repository.presets
    val autoSwitchConfig: StateFlow<NativeDspAutoSwitchConfig> = repository.autoSwitchConfig
    val activePresetId: StateFlow<String?> = repository.activePresetId
    val currentOutputRoute: StateFlow<OutputRoute> = repository.currentOutputRoute
    val transitionSettings: StateFlow<TransitionSettings> = repository.transitionSettings
    val abBypassActive: StateFlow<Boolean> = repository.abBypassActive
    val abEstimatedDeltaDb: StateFlow<Float> = repository.abEstimatedDeltaDb
    val abBypassCompDb: StateFlow<Float> = repository.abBypassCompDb

    val replayGainState: StateFlow<ReplayGainState> = equalizerManager.soundSettings
        .map { it.replayGain }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = equalizerManager.soundSettings.value.replayGain
        )

    private val _telemetry = MutableStateFlow(NativeDspTelemetry())
    val telemetry: StateFlow<NativeDspTelemetry> = _telemetry.asStateFlow()

    private val _trackGainDb = MutableStateFlow(repository.currentTrackReplayGainDb)
    val trackGainDb: StateFlow<Float> = _trackGainDb.asStateFlow()

    private val _preampDb = MutableStateFlow(repository.currentPreampDb)
    val preampDb: StateFlow<Float> = _preampDb.asStateFlow()

    fun pollLiveMetrics() {
        _telemetry.value = repository.readTelemetry()
        _trackGainDb.value = repository.currentTrackReplayGainDb
        _preampDb.value = repository.currentPreampDb
    }

    fun setDspEnabled(enabled: Boolean) = repository.setDspEnabled(enabled)
    fun toggleAbBypass() = repository.toggleAbBypass()
    fun setAbBypass(bypass: Boolean) = repository.setAbBypass(bypass)
    fun clearAbBypass() = repository.clearAbBypass()
    fun setSoxrQuality(quality: Int) = repository.setSoxrQuality(quality)
    fun setFloatOutputEnabled(enabled: Boolean) = repository.setFloatOutputEnabled(enabled)

    fun setReverbEnabled(enabled: Boolean) = repository.setReverbEnabled(enabled)
    fun applyReverbPreset(preset: NativeDspReverbPreset) = repository.applyReverbPreset(preset)
    fun setReverbMix(value: Float) = repository.setReverbMix(value)
    fun setReverbSize(value: Float) = repository.setReverbSize(value)
    fun setReverbFade(value: Float) = repository.setReverbFade(value)
    fun setReverbDamp(value: Float) = repository.setReverbDamp(value)
    fun setReverbFilter(value: Float) = repository.setReverbFilter(value)
    fun setReverbPreDelay(value: Float) = repository.setReverbPreDelay(value)
    fun setReverbPreDelayMix(value: Float) = repository.setReverbPreDelayMix(value)
    fun setReverbWetHpfHz(value: Float) = repository.setReverbWetHpfHz(value)

    fun setStereoWidth(width: Float) = repository.setStereoWidth(width)
    fun setBalance(balance: Float) = repository.setBalance(balance)
    fun setPreampDb(gainDb: Float) = repository.setPreampDb(gainDb)

    fun setReplayGainMode(mode: ReplayGainMode) {
        val current = equalizerManager.soundSettings.value.replayGain
        val base = if (current == ReplayGainState.Unspecified) {
            ReplayGainState(mode = mode, preamp = 0f, preampWithoutGain = 0f)
        } else {
            current.copy(mode = mode)
        }
        viewModelScope.launch {
            equalizerManager.setReplayGain(base)
        }
    }

    fun setReplayGainPreamp(preamp: Float) {
        val current = equalizerManager.soundSettings.value.replayGain
        if (current == ReplayGainState.Unspecified) return
        viewModelScope.launch {
            equalizerManager.setReplayGain(current.copy(preamp = preamp.coerceIn(-15f, 15f)))
        }
    }

    fun setReplayGainPreampWithoutTag(preampWithoutGain: Float) {
        val current = equalizerManager.soundSettings.value.replayGain
        if (current == ReplayGainState.Unspecified) return
        viewModelScope.launch {
            equalizerManager.setReplayGain(
                current.copy(preampWithoutGain = preampWithoutGain.coerceIn(-15f, 15f))
            )
        }
    }

    fun setIso226Enabled(enabled: Boolean) = repository.setIso226Enabled(enabled)
    fun setIso226Mode(mode: NativeDspIso226Mode) = repository.setIso226Mode(mode)
    fun setIso226ReferencePhon(phon: Float) = repository.setIso226ReferencePhon(phon)
    fun setIso226ManualSpl(spl: Float) = repository.setIso226ManualSpl(spl)
    fun setIso226AutoHeadroom(enabled: Boolean) = repository.setIso226AutoHeadroom(enabled)

    fun setTransitionSettings(settings: TransitionSettings) = repository.setTransitionSettings(settings)
    fun resetTransitionDefaults() = repository.setTransitionSettings(TransitionSettings())

    fun setToneEnabled(enabled: Boolean) = repository.setToneEnabled(enabled)
    fun setBassDb(db: Float) = repository.setBassDb(db)
    fun setTrebleDb(db: Float) = repository.setTrebleDb(db)
    fun setEqEnabled(enabled: Boolean) = repository.setEqEnabled(enabled)
    fun setEqPreampDb(db: Float) = repository.setEqPreampDb(db)
    fun addPeqBand() = repository.addPeqBand()
    fun updatePeqBand(band: NativeDspPeqBand) = repository.updatePeqBand(band)
    fun removePeqBand(bandId: Int) = repository.removePeqBand(bandId)

    fun importPeqPreset(
        context: Context,
        uri: Uri,
        onResult: (String) -> Unit
    ) {
        val appContext = context.applicationContext
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { NativeDspPeqPresetParser.parse(appContext, uri) }.getOrNull()
            }
            if (result == null) {
                onResult("Could not parse PEQ preset (.txt APO/AutoEQ or .json).")
                return@launch
            }
            repository.applyImportedPeqPreset(result)
            val preampInfo = result.preampDb?.let { " • Preamp ${"%+.1f".format(Locale.ROOT, it)} dB" }.orEmpty()
            val warnInfo = if (result.warnings.isNotEmpty()) " (${result.warnings.size} warning(s))" else ""
            onResult("Imported ${result.bands.size} band(s) from ${result.presetName}$preampInfo$warnInfo")
        }
    }

    // ---- Full DSP Presets & Output-Device Auto-Switching ----

    fun refreshOutputRoute() = repository.refreshOutputRoute(autoApply = false)

    fun saveCurrentAsPreset(
        name: String,
        deviceTag: String? = null,
        pinToWired: Boolean = false,
        overwritePresetId: String? = null
    ): NativeDspPreset = repository.saveCurrentAsPreset(
        name = name,
        deviceTag = deviceTag,
        pinToWired = pinToWired,
        overwritePresetId = overwritePresetId
    )

    fun loadPreset(presetId: String): Boolean = repository.loadPreset(presetId)

    fun renamePreset(presetId: String, newName: String, newDeviceTag: String? = null): Boolean =
        repository.renamePreset(presetId, newName, newDeviceTag)

    fun deletePreset(presetId: String): Boolean = repository.deletePreset(presetId)

    fun setAutoSwitchEnabled(enabled: Boolean) = repository.setAutoSwitchEnabled(enabled)

    fun setRoutePreset(route: OutputRoute, presetId: String?) =
        repository.setRoutePreset(route, presetId)

    fun toggleWiredSubProfile(presetId: String, pinned: Boolean) =
        repository.toggleWiredSubProfile(presetId, pinned)

    fun selectWiredSubProfile(presetId: String): Boolean =
        repository.selectWiredSubProfile(presetId)

    fun exportPresetToUri(
        context: Context,
        uri: Uri,
        preset: NativeDspPreset,
        onResult: (String) -> Unit
    ) {
        val appContext = context.applicationContext
        val jsonPayload = repository.exportPresetJson(preset)
        viewModelScope.launch {
            val error = withContext(Dispatchers.IO) {
                try {
                    val stream = appContext.contentResolver.openOutputStream(uri)
                        ?: return@withContext "Could not open destination file for writing."
                    stream.use { out ->
                        out.write(jsonPayload.toByteArray(Charsets.UTF_8))
                        out.flush()
                    }
                    null
                } catch (e: Exception) {
                    e.message?.takeIf { it.isNotBlank() } ?: "Failed to export preset JSON."
                }
            }
            if (error == null) {
                onResult("Exported \"${preset.name}\"")
            } else {
                onResult("Export failed: $error")
            }
        }
    }

    fun importPresetFromUri(
        context: Context,
        uri: Uri,
        onResult: (String) -> Unit
    ) {
        val appContext = context.applicationContext
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                try {
                    val stream = appContext.contentResolver.openInputStream(uri)
                        ?: return@withContext PresetImportResult.Error("Could not open selected file.")
                    val text = stream.bufferedReader(Charsets.UTF_8).use { reader ->
                        val buffer = CharArray(8192)
                        val sb = StringBuilder()
                        var total = 0
                        while (true) {
                            val read = reader.read(buffer)
                            if (read < 0) break
                            total += read
                            if (total > MAX_PRESET_FILE_CHARS) {
                                return@withContext PresetImportResult.Error("Preset file is too large (max 512 KB).")
                            }
                            sb.append(buffer, 0, read)
                        }
                        sb.toString()
                    }
                    repository.importPresetJson(text)
                } catch (e: Exception) {
                    PresetImportResult.Error(
                        e.message?.takeIf { it.isNotBlank() } ?: "Failed to read preset file."
                    )
                }
            }
            when (result) {
                is PresetImportResult.Success -> onResult("Imported preset \"${result.preset.name}\"")
                is PresetImportResult.Error -> onResult("Import failed: ${result.message}")
            }
        }
    }

    fun sharePreset(
        context: Context,
        preset: NativeDspPreset,
        onLaunchShare: (Intent) -> Unit,
        onFeedback: (String) -> Unit
    ) {
        val appContext = context.applicationContext
        val jsonPayload = repository.exportPresetJson(preset)
        val fileName = NativeDspPresetJson.buildExportFileName(preset.name)
        viewModelScope.launch {
            val (shareIntent, isTextFallback) = withContext(Dispatchers.IO) {
                runCatching {
                    val exportDir = File(appContext.cacheDir, DSP_EXPORTS_DIR)
                    if (!exportDir.exists() && !exportDir.mkdirs()) {
                        error("Unable to create export cache directory.")
                    }
                    val exportFile = File(exportDir, fileName)
                    exportFile.writeText(jsonPayload, Charsets.UTF_8)
                    val uri = exportFile.getFileProviderUri(appContext)
                    Intent(Intent.ACTION_SEND).apply {
                        type = "application/json"
                        putExtra(Intent.EXTRA_STREAM, uri)
                        putExtra(Intent.EXTRA_SUBJECT, preset.name)
                        putExtra(Intent.EXTRA_TITLE, fileName)
                        clipData = ClipData.newRawUri(preset.name, uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    } to false
                }.getOrElse {
                    // Fallback to plain EXTRA_TEXT JSON if FileProvider cannot resolve.
                    Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_SUBJECT, preset.name)
                        putExtra(Intent.EXTRA_TEXT, jsonPayload)
                    } to true
                }
            }
            if (isTextFallback) {
                onFeedback("Sharing \"${preset.name}\" as JSON text")
            }
            onLaunchShare(Intent.createChooser(shareIntent, "Share ${preset.name}"))
        }
    }

    companion object {
        private const val DSP_EXPORTS_DIR = "dsp_exports"
        private const val MAX_PRESET_FILE_CHARS = 512 * 1024
    }
}
