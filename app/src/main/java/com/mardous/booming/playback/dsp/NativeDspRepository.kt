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

package com.mardous.booming.playback.dsp

import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import java.io.IOException
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.log10

val Context.nativeDspDataStore by preferencesDataStore(name = "native_dsp")

/**
 * Persists Native DSP settings in a dedicated DataStore ("native_dsp") and pushes
 * changes strictly one-way into the zero-dependency leaf [NativeDspAudioProcessor].
 */
class NativeDspRepository(
    context: Context,
    private val nativeDspProcessor: NativeDspAudioProcessor
) {
    private val appContext = context.applicationContext
    private val dataStore = appContext.nativeDspDataStore
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val deviceCallbackRegistered = AtomicBoolean(false)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val _settings = MutableStateFlow(NativeDspSettings())
    val settings: StateFlow<NativeDspSettings> = _settings.asStateFlow()

    private val _presets = MutableStateFlow<List<NativeDspPreset>>(emptyList())
    val presets: StateFlow<List<NativeDspPreset>> = _presets.asStateFlow()

    private val _autoSwitchConfig = MutableStateFlow(NativeDspAutoSwitchConfig())
    val autoSwitchConfig: StateFlow<NativeDspAutoSwitchConfig> = _autoSwitchConfig.asStateFlow()

    private val _activePresetId = MutableStateFlow<String?>(null)
    val activePresetId: StateFlow<String?> = _activePresetId.asStateFlow()

    private val _currentOutputRoute = MutableStateFlow(OutputRoute.SPEAKER)
    val currentOutputRoute: StateFlow<OutputRoute> = _currentOutputRoute.asStateFlow()

    private val _transitionSettings = MutableStateFlow(TransitionSettings())
    val transitionSettings: StateFlow<TransitionSettings> = _transitionSettings.asStateFlow()

    // Transient, non-persisted loudness-matched A/B bypass state (never saved to DataStore).
    private val _abBypassActive = MutableStateFlow(false)
    val abBypassActive: StateFlow<Boolean> = _abBypassActive.asStateFlow()

    private val _abEstimatedDeltaDb = MutableStateFlow(0f)
    val abEstimatedDeltaDb: StateFlow<Float> = _abEstimatedDeltaDb.asStateFlow()

    private val _abBypassCompDb = MutableStateFlow(0f)
    val abBypassCompDb: StateFlow<Float> = _abBypassCompDb.asStateFlow()

    @Volatile
    private var initialized = false

    private val audioDeviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
            refreshOutputRoute(autoApply = true)
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
            refreshOutputRoute(autoApply = true)
        }
    }

    init {
        _currentOutputRoute.value = detectActiveOutputRoute()
        registerAudioDeviceCallbackIfNeeded()

        scope.launch {
            dataStore.data
                .catch { e ->
                    if (e is IOException) {
                        emit(androidx.datastore.preferences.core.emptyPreferences())
                    } else {
                        throw e
                    }
                }
                .collect { prefs ->
                    val parsedSettings = prefs.toNativeDspSettings()
                    val parsedPresets = prefs.toPresetList()
                    val validIds = parsedPresets.mapTo(HashSet()) { it.id }
                    val parsedAutoSwitch = prefs.toAutoSwitchConfig().pruneMissing(validIds)
                    val parsedActiveId = prefs[KEY_ACTIVE_PRESET_ID]?.takeIf { it in validIds }
                    val parsedTransitions = prefs.toTransitionSettings()

                    _settings.value = parsedSettings
                    _presets.value = parsedPresets
                    _autoSwitchConfig.value = parsedAutoSwitch
                    _activePresetId.value = parsedActiveId
                    _transitionSettings.value = parsedTransitions
                    applyToProcessor(parsedSettings)
                    initialized = true
                }
        }
    }

    private fun registerAudioDeviceCallbackIfNeeded() {
        val manager = audioManager ?: return
        if (deviceCallbackRegistered.compareAndSet(false, true)) {
            runCatching {
                manager.registerAudioDeviceCallback(audioDeviceCallback, mainHandler)
            }.onFailure {
                deviceCallbackRegistered.set(false)
            }
        }
    }

    fun refreshOutputRoute(autoApply: Boolean = false) {
        val detected = detectActiveOutputRoute()
        val previous = _currentOutputRoute.value
        if (detected != previous) {
            _currentOutputRoute.value = detected
            if (autoApply && initialized) {
                maybeAutoSwitchForRoute(detected)
            }
        }
    }

    private fun detectActiveOutputRoute(): OutputRoute {
        val devices = audioManager?.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            ?: return OutputRoute.SPEAKER
        var hasWired = false
        var hasBluetooth = false
        for (device in devices) {
            val type = device.type
            when {
                isUsbOutputType(type) -> return OutputRoute.USB
                isWiredOutputType(type) -> hasWired = true
                isBluetoothOutputType(type) -> hasBluetooth = true
            }
        }
        return when {
            hasWired -> OutputRoute.WIRED
            hasBluetooth -> OutputRoute.BLUETOOTH
            else -> OutputRoute.SPEAKER
        }
    }

    private fun maybeAutoSwitchForRoute(route: OutputRoute) {
        val config = _autoSwitchConfig.value
        if (!config.autoSwitchEnabled) return
        val availableIds = _presets.value.mapTo(HashSet()) { it.id }
        val targetPresetId = when (route) {
            OutputRoute.WIRED -> {
                config.activeWiredPresetId?.takeIf { it in availableIds }
                    ?: config.presetIdFor(OutputRoute.WIRED)?.takeIf { it in availableIds }
            }
            else -> config.presetIdFor(route)?.takeIf { it in availableIds }
        } ?: return
        loadPreset(targetPresetId)
    }

    suspend fun ensureLoaded() {
        if (!initialized) {
            val prefs = dataStore.data.first()
            val parsedSettings = prefs.toNativeDspSettings()
            val parsedPresets = prefs.toPresetList()
            val validIds = parsedPresets.mapTo(HashSet()) { it.id }
            _settings.value = parsedSettings
            _presets.value = parsedPresets
            _autoSwitchConfig.value = prefs.toAutoSwitchConfig().pruneMissing(validIds)
            _activePresetId.value = prefs[KEY_ACTIVE_PRESET_ID]?.takeIf { it in validIds }
            _transitionSettings.value = prefs.toTransitionSettings()
            applyToProcessor(parsedSettings)
            initialized = true
        }
    }

    fun readTelemetry(): NativeDspTelemetry {
        val out = FloatArray(3)
        val ok = nativeDspProcessor.getTelemetry(out)
        return if (ok) {
            NativeDspTelemetry(
                correlation = out[0],
                sideMidDb = out[1],
                limiterGainReductionDb = out[2],
                valid = true
            )
        } else {
            NativeDspTelemetry()
        }
    }

    val currentTrackReplayGainDb: Float
        get() = nativeDspProcessor.currentTrackReplayGainDb

    val currentPreampDb: Float
        get() = nativeDspProcessor.currentPreampDb

    val currentTotalReplayGainDb: Float
        get() = nativeDspProcessor.currentTotalReplayGainDb

    fun setDspEnabled(enabled: Boolean) {
        clearAbBypassStateOnly()
        update { prefs ->
            prefs[KEY_DSP_ENABLED] = enabled
        }
    }

    /**
     * Transient, non-destructive loudness-matched A/B bypass toggle.
     *
     * Never writes to DataStore, never modifies `masterVolumePos`, `STREAM_MUSIC`, or persisted
     * `dspEnabled`. Keeps ReplayGain, Stage 10 master volume, and Stage 11 safety limiter active
     * by bypassing tuning stages inside the native engine rather than disabling the entire engine.
     */
    fun setAbBypass(bypass: Boolean) {
        val current = _settings.value
        if (!bypass || !current.dspEnabled) {
            clearAbBypass()
            return
        }
        val estimate = NativeDspBiquadMath.estimateLoudnessMatch(current)
        _abEstimatedDeltaDb.value = estimate.estimatedDeltaDb
        _abBypassCompDb.value = estimate.bypassCompDb
        _abBypassActive.value = true
        applyBypassToProcessor(current, estimate.bypassCompDb)
    }

    fun toggleAbBypass() {
        setAbBypass(!_abBypassActive.value)
    }

    fun clearAbBypass() {
        if (!_abBypassActive.value && _abBypassCompDb.value == 0f && _abEstimatedDeltaDb.value == 0f) {
            return
        }
        clearAbBypassStateOnly()
        applyToProcessor(_settings.value)
    }

    private fun clearAbBypassStateOnly() {
        _abBypassActive.value = false
        _abEstimatedDeltaDb.value = 0f
        _abBypassCompDb.value = 0f
    }

    fun setSoxrQuality(quality: Int) = update { prefs ->
        prefs[KEY_SOXR_QUALITY] = if (quality == NativeDspAudioProcessor.QUALITY_VHQ) {
            NativeDspAudioProcessor.QUALITY_VHQ
        } else {
            NativeDspAudioProcessor.QUALITY_HQ
        }
    }

    fun setFloatOutputEnabled(enabled: Boolean) = update { prefs ->
        prefs[KEY_FLOAT_OUTPUT] = enabled
    }

    fun setReverbEnabled(enabled: Boolean) = update { prefs ->
        prefs[KEY_REVERB_ENABLED] = enabled
    }

    fun applyReverbPreset(preset: NativeDspReverbPreset) = update { prefs ->
        prefs[KEY_REVERB_PRESET] = preset.id
        prefs[KEY_REVERB_MIX] = preset.mix
        prefs[KEY_REVERB_SIZE] = preset.size
        prefs[KEY_REVERB_FADE] = preset.fade
        prefs[KEY_REVERB_DAMP] = preset.damp
        prefs[KEY_REVERB_FILTER] = preset.filter
        prefs[KEY_REVERB_PRE_DELAY] = preset.preDelay
        prefs[KEY_REVERB_PRE_DELAY_MIX] = preset.preDelayMix
        prefs[KEY_REVERB_WET_HPF_HZ] = preset.wetHpfHz
    }

    fun setReverbMix(value: Float) = update { it[KEY_REVERB_MIX] = value.coerceIn(0f, 1f) }
    fun setReverbSize(value: Float) = update { it[KEY_REVERB_SIZE] = value.coerceIn(0f, 1f) }
    fun setReverbFade(value: Float) = update { it[KEY_REVERB_FADE] = value.coerceIn(0f, 1f) }
    fun setReverbDamp(value: Float) = update { it[KEY_REVERB_DAMP] = value.coerceIn(0f, 1f) }
    fun setReverbFilter(value: Float) = update { it[KEY_REVERB_FILTER] = value.coerceIn(0f, 1f) }
    fun setReverbPreDelay(value: Float) = update { it[KEY_REVERB_PRE_DELAY] = value.coerceIn(0f, 1f) }
    fun setReverbPreDelayMix(value: Float) = update { it[KEY_REVERB_PRE_DELAY_MIX] = value.coerceIn(0f, 1f) }
    fun setReverbWetHpfHz(value: Float) = update { it[KEY_REVERB_WET_HPF_HZ] = value.coerceIn(0f, 400f) }

    fun setStereoWidth(width: Float) = update {
        it[KEY_STEREO_WIDTH] = width.coerceIn(-0.90f, 0.90f)
    }

    fun setBalance(balance: Float) = update {
        it[KEY_BALANCE] = balance.coerceIn(-1.00f, 1.00f)
    }

    fun setPreampDb(gainDb: Float) = update {
        it[KEY_PREAMP_DB] = gainDb.coerceIn(-15f, 15f)
    }

    /** Applies logarithmic Stage 10 master volume immediately during drag (no DataStore churn). */
    fun setMasterVolumePositionImmediate(pos: Float) {
        val clamped = pos.coerceIn(0f, 1f)
        nativeDspProcessor.setMasterVolume(volumePositionToLinear(clamped))
    }

    /** Applies and persists logarithmic Stage 10 master volume position (0..1f). */
    fun setMasterVolumePosition(pos: Float) {
        val clamped = pos.coerceIn(0f, 1f)
        nativeDspProcessor.setMasterVolume(volumePositionToLinear(clamped))
        update { it[KEY_MASTER_VOLUME_POS] = clamped }
    }

    fun setIso226Enabled(enabled: Boolean) = update { it[KEY_ISO226_ENABLED] = enabled }

    fun setIso226Mode(mode: NativeDspIso226Mode) = update {
        it[KEY_ISO226_MODE] = mode.nativeId
    }

    fun setIso226ReferencePhon(phon: Float) = update {
        it[KEY_ISO226_REF_PHON] = phon.coerceIn(60f, 95f)
    }

    fun setIso226ManualSpl(spl: Float) = update {
        it[KEY_ISO226_MANUAL_SPL] = spl.coerceIn(40f, 110f)
    }

    fun setIso226AutoHeadroom(enabled: Boolean) = update {
        it[KEY_ISO226_AUTO_HEADROOM] = enabled
    }

    // ---- Transitions (stored as JSON in existing native_dsp DataStore) ----

    fun setTransitionSettings(settings: TransitionSettings) {
        val clean = settings.sanitized()
        _transitionSettings.value = clean
        update { prefs ->
            prefs[KEY_TRANSITION_SETTINGS_JSON] = json.encodeToString(clean)
        }
    }

    fun updateTransitionSettings(transform: (TransitionSettings) -> TransitionSettings) {
        val next = transform(_transitionSettings.value).sanitized()
        setTransitionSettings(next)
    }

    fun applyImportedPeqPreset(result: PeqPresetImportResult) = update { prefs ->
        val safeBands = result.bands.take(MAX_PEQ_BANDS)
        prefs[KEY_EQ_ENABLED] = true
        prefs[KEY_PEQ_BANDS_JSON] = json.encodeToString(safeBands)
        result.preampDb?.let { preamp ->
            prefs[KEY_EQ_PREAMP_DB] = preamp.coerceIn(-24f, 12f)
        }
    }

    fun setToneEnabled(enabled: Boolean) = update { it[KEY_TONE_ENABLED] = enabled }
    fun setBassDb(db: Float) = update { it[KEY_BASS_DB] = db.coerceIn(-12f, 12f) }
    fun setTrebleDb(db: Float) = update { it[KEY_TREBLE_DB] = db.coerceIn(-12f, 12f) }
    fun setEqEnabled(enabled: Boolean) = update { it[KEY_EQ_ENABLED] = enabled }
    fun setEqPreampDb(db: Float) = update { it[KEY_EQ_PREAMP_DB] = db.coerceIn(-24f, 12f) }

    fun setPeqBands(bands: List<NativeDspPeqBand>) = update { prefs ->
        val safeBands = bands.take(MAX_PEQ_BANDS)
        prefs[KEY_PEQ_BANDS_JSON] = json.encodeToString(safeBands)
    }

    fun addPeqBand() {
        val current = _settings.value.peqBands
        if (current.size >= MAX_PEQ_BANDS) return
        val nextId = (current.maxOfOrNull { it.id } ?: 0) + 1
        setPeqBands(current + NativeDspPeqBand(id = nextId))
    }

    fun updatePeqBand(updated: NativeDspPeqBand) {
        val current = _settings.value.peqBands
        setPeqBands(current.map { if (it.id == updated.id) updated else it })
    }

    fun removePeqBand(bandId: Int) {
        val current = _settings.value.peqBands
        setPeqBands(current.filterNot { it.id == bandId })
    }

    // ---- Presets (DataStore + JSON) ----

    /**
     * Creates a new preset (or overwrites [overwritePresetId]) from the current tuning settings.
     * Never captures `masterVolumePos`, `dspEnabled`, `soxrQuality`, or `floatOutputEnabled`.
     */
    fun saveCurrentAsPreset(
        name: String,
        deviceTag: String? = null,
        pinToWired: Boolean = false,
        overwritePresetId: String? = null
    ): NativeDspPreset {
        val now = System.currentTimeMillis()
        val snapshot = NativeDspPresetSnapshot.fromSettings(_settings.value)
        val cleanName = name.trim().take(NativeDspPreset.MAX_NAME_LENGTH).ifEmpty { "Untitled Preset" }
        val cleanTag = deviceTag?.trim()?.take(NativeDspPreset.MAX_TAG_LENGTH)?.takeIf { it.isNotEmpty() }
        val provisionalId = overwritePresetId?.takeIf { id ->
            _presets.value.any { it.id == id }
        } ?: UUID.randomUUID().toString()
        val savedPreset = NativeDspPreset(
            schemaVersion = NativeDspPreset.CURRENT_SCHEMA_VERSION,
            id = provisionalId,
            name = cleanName,
            updatedAtMs = now,
            deviceTag = cleanTag,
            snapshot = snapshot
        ).sanitized()

        update { prefs ->
            val list = prefs.toPresetList().toMutableList()
            val existingIdx = list.indexOfFirst { it.id == savedPreset.id }
            if (existingIdx >= 0) {
                list[existingIdx] = savedPreset
            } else {
                list.add(savedPreset)
            }
            prefs[KEY_PRESETS_JSON] = json.encodeToString(list)
            prefs[KEY_ACTIVE_PRESET_ID] = savedPreset.id

            if (pinToWired) {
                val cfg = prefs.toAutoSwitchConfig()
                val nextPinned = (cfg.wiredSubProfileIds + savedPreset.id).distinct()
                val nextActiveWired = if (_currentOutputRoute.value == OutputRoute.WIRED || cfg.activeWiredPresetId == null) {
                    savedPreset.id
                } else {
                    cfg.activeWiredPresetId
                }
                prefs[KEY_AUTO_SWITCH_JSON] = json.encodeToString(
                    cfg.copy(
                        wiredSubProfileIds = nextPinned,
                        activeWiredPresetId = nextActiveWired
                    )
                )
            }
        }
        return savedPreset
    }

    /**
     * Loads a preset's tuning snapshot into DataStore (and one-way into the C++ processor).
     * Never modifies `masterVolumePos`, `STREAM_MUSIC`, `dspEnabled`, `soxrQuality`, or `floatOutputEnabled`.
     */
    fun loadPreset(presetId: String): Boolean {
        val target = _presets.value.firstOrNull { it.id == presetId } ?: return false
        clearAbBypassStateOnly()
        update { prefs ->
            val currentList = prefs.toPresetList()
            val freshTarget = currentList.firstOrNull { it.id == presetId } ?: target
            applySnapshotToPrefs(prefs, freshTarget.snapshot.sanitized())
            prefs[KEY_ACTIVE_PRESET_ID] = freshTarget.id
        }
        // Keep in-memory flow updated promptly while DataStore edit persists safely off the audio thread.
        if (_activePresetId.value != target.id) {
            _activePresetId.value = target.id
        }
        return true
    }

    fun renamePreset(presetId: String, newName: String, newDeviceTag: String? = null): Boolean {
        val cleanName = newName.trim().take(NativeDspPreset.MAX_NAME_LENGTH)
        if (cleanName.isEmpty()) return false
        if (_presets.value.none { it.id == presetId }) return false
        val cleanTag = newDeviceTag?.trim()?.take(NativeDspPreset.MAX_TAG_LENGTH)?.takeIf { it.isNotEmpty() }
        update { prefs ->
            val list = prefs.toPresetList().map { preset ->
                if (preset.id == presetId) {
                    preset.copy(
                        name = cleanName,
                        deviceTag = cleanTag,
                        updatedAtMs = System.currentTimeMillis()
                    ).sanitized()
                } else {
                    preset
                }
            }
            prefs[KEY_PRESETS_JSON] = json.encodeToString(list)
        }
        return true
    }

    fun deletePreset(presetId: String): Boolean {
        if (_presets.value.none { it.id == presetId }) return false
        update { prefs ->
            val remaining = prefs.toPresetList().filterNot { it.id == presetId }
            val validIds = remaining.mapTo(HashSet()) { it.id }
            prefs[KEY_PRESETS_JSON] = json.encodeToString(remaining)
            val prunedConfig = prefs.toAutoSwitchConfig().pruneMissing(validIds)
            prefs[KEY_AUTO_SWITCH_JSON] = json.encodeToString(prunedConfig)
            if (prefs[KEY_ACTIVE_PRESET_ID] == presetId) {
                prefs.remove(KEY_ACTIVE_PRESET_ID)
            }
        }
        return true
    }

    fun exportPresetJson(preset: NativeDspPreset): String =
        NativeDspPresetJson.encodePreset(preset)

    fun importPresetJson(rawJson: String): PresetImportResult {
        val parsed = NativeDspPresetJson.decodePreset(rawJson)
        if (parsed !is PresetImportResult.Success) return parsed

        val incoming = parsed.preset
        val existingIds = _presets.value.mapTo(HashSet()) { it.id }
        val uniquePreset = if (incoming.id in existingIds) {
            incoming.copy(id = UUID.randomUUID().toString(), updatedAtMs = System.currentTimeMillis())
        } else {
            incoming
        }.sanitized()

        update { prefs ->
            val list = prefs.toPresetList().toMutableList()
            val finalPreset = if (list.any { it.id == uniquePreset.id }) {
                uniquePreset.copy(id = UUID.randomUUID().toString())
            } else {
                uniquePreset
            }
            list.add(finalPreset)
            prefs[KEY_PRESETS_JSON] = json.encodeToString(list)
        }
        return PresetImportResult.Success(uniquePreset)
    }

    // ---- Output-Device Auto-Switching ----

    fun setAutoSwitchEnabled(enabled: Boolean) = update { prefs ->
        val cfg = prefs.toAutoSwitchConfig()
        prefs[KEY_AUTO_SWITCH_JSON] = json.encodeToString(cfg.copy(autoSwitchEnabled = enabled))
    }

    fun setRoutePreset(route: OutputRoute, presetId: String?) = update { prefs ->
        val validIds = prefs.toPresetList().mapTo(HashSet()) { it.id }
        val safeId = presetId?.takeIf { it in validIds }
        val cfg = prefs.toAutoSwitchConfig().withRoutePreset(route, safeId)
        prefs[KEY_AUTO_SWITCH_JSON] = json.encodeToString(cfg)
    }

    fun toggleWiredSubProfile(presetId: String, pinned: Boolean) = update { prefs ->
        val validIds = prefs.toPresetList().mapTo(HashSet()) { it.id }
        if (presetId !in validIds) return@update
        val cfg = prefs.toAutoSwitchConfig()
        val nextPinned = if (pinned) {
            (cfg.wiredSubProfileIds + presetId).distinct()
        } else {
            cfg.wiredSubProfileIds.filterNot { it == presetId }
        }
        val nextActiveWired = when {
            !pinned && cfg.activeWiredPresetId == presetId -> nextPinned.firstOrNull()
            pinned && cfg.activeWiredPresetId == null -> presetId
            else -> cfg.activeWiredPresetId
        }
        prefs[KEY_AUTO_SWITCH_JSON] = json.encodeToString(
            cfg.copy(
                wiredSubProfileIds = nextPinned,
                activeWiredPresetId = nextActiveWired
            )
        )
    }

    fun selectWiredSubProfile(presetId: String): Boolean {
        val target = _presets.value.firstOrNull { it.id == presetId } ?: return false
        clearAbBypassStateOnly()
        update { prefs ->
            val currentList = prefs.toPresetList()
            val freshTarget = currentList.firstOrNull { it.id == presetId } ?: target
            val cfg = prefs.toAutoSwitchConfig()
            val nextPinned = (cfg.wiredSubProfileIds + freshTarget.id).distinct()
            prefs[KEY_AUTO_SWITCH_JSON] = json.encodeToString(
                cfg.copy(
                    wiredSubProfileIds = nextPinned,
                    activeWiredPresetId = freshTarget.id
                )
            )
            applySnapshotToPrefs(prefs, freshTarget.snapshot.sanitized())
            prefs[KEY_ACTIVE_PRESET_ID] = freshTarget.id
        }
        return true
    }

    private fun applySnapshotToPrefs(prefs: MutablePreferences, s: NativeDspPresetSnapshot) {
        // NOTE: Intentionally NEVER touches KEY_MASTER_VOLUME_POS, KEY_DSP_ENABLED,
        // KEY_SOXR_QUALITY, or KEY_FLOAT_OUTPUT.
        prefs[KEY_EQ_ENABLED] = s.eqEnabled
        prefs[KEY_EQ_PREAMP_DB] = s.eqPreampDb
        prefs[KEY_PEQ_BANDS_JSON] = json.encodeToString(s.peqBands)
        prefs[KEY_TONE_ENABLED] = s.toneEnabled
        prefs[KEY_BASS_DB] = s.bassDb
        prefs[KEY_TREBLE_DB] = s.trebleDb
        prefs[KEY_STEREO_WIDTH] = s.stereoWidth
        prefs[KEY_BALANCE] = s.balance
        prefs[KEY_PREAMP_DB] = s.preampDb
        prefs[KEY_ISO226_ENABLED] = s.iso226Enabled
        prefs[KEY_ISO226_MODE] = s.iso226ModeId
        prefs[KEY_ISO226_REF_PHON] = s.iso226ReferencePhon
        prefs[KEY_ISO226_MANUAL_SPL] = s.iso226ManualSpl
        prefs[KEY_ISO226_USE_MANUAL_SPL] = s.iso226UseManualSpl
        prefs[KEY_ISO226_AUTO_HEADROOM] = s.iso226AutoHeadroom
        prefs[KEY_REVERB_ENABLED] = s.reverbEnabled
        prefs[KEY_REVERB_PRESET] = s.reverbPresetId
        prefs[KEY_REVERB_MIX] = s.reverbMix
        prefs[KEY_REVERB_SIZE] = s.reverbSize
        prefs[KEY_REVERB_FADE] = s.reverbFade
        prefs[KEY_REVERB_DAMP] = s.reverbDamp
        prefs[KEY_REVERB_FILTER] = s.reverbFilter
        prefs[KEY_REVERB_PRE_DELAY] = s.reverbPreDelay
        prefs[KEY_REVERB_PRE_DELAY_MIX] = s.reverbPreDelayMix
        prefs[KEY_REVERB_WET_HPF_HZ] = s.reverbWetHpfHz
    }

    private fun update(block: (MutablePreferences) -> Unit) {
        scope.launch {
            dataStore.edit { prefs -> block(prefs) }
        }
    }

    private fun applyToProcessor(s: NativeDspSettings) {
        if (_abBypassActive.value) {
            if (!s.dspEnabled) {
                clearAbBypassStateOnly()
            } else {
                applyBypassToProcessor(s, _abBypassCompDb.value)
                return
            }
        }
        nativeDspProcessor.setDspEnabled(s.dspEnabled)
        nativeDspProcessor.setSoxrQuality(s.soxrQuality)
        nativeDspProcessor.setFloatOutputEnabled(s.floatOutputEnabled)

        nativeDspProcessor.setReverbParams(
            damp = s.reverbDamp.toDouble(),
            filter = s.reverbFilter.toDouble(),
            fade = s.reverbFade.toDouble(),
            preDelay = s.reverbPreDelay.toDouble(),
            preDelayMix = s.reverbPreDelayMix.toDouble(),
            size = s.reverbSize.toDouble(),
            mix = s.reverbMix.toDouble(),
            wetHpfHz = s.reverbWetHpfHz.toDouble(),
            enabled = s.reverbEnabled
        )

        nativeDspProcessor.setStereoWidth(s.stereoWidth)
        nativeDspProcessor.setBalance(s.balance)
        nativeDspProcessor.setPreampDb(s.preampDb)
        nativeDspProcessor.setMasterVolume(volumePositionToLinear(s.masterVolumePos))

        nativeDspProcessor.setIso226Config(
            enabled = s.iso226Enabled,
            useManualSpl = s.iso226UseManualSpl,
            manualSpl = s.iso226ManualSpl.toDouble(),
            referencePhon = s.iso226ReferencePhon.toDouble(),
            compensationMode = s.iso226Mode.nativeId,
            autoHeadroom = s.iso226AutoHeadroom
        )

        val bands = s.peqBands
        if (bands.isEmpty()) {
            nativeDspProcessor.setToneAndPeq(
                eqEnabled = s.eqEnabled,
                toneEnabled = s.toneEnabled,
                eqPreampDb = s.eqPreampDb.toDouble(),
                bassDb = s.bassDb.toDouble(),
                trebleDb = s.trebleDb.toDouble()
            )
        } else {
            nativeDspProcessor.setToneAndPeq(
                eqEnabled = s.eqEnabled,
                toneEnabled = s.toneEnabled,
                eqPreampDb = s.eqPreampDb.toDouble(),
                bassDb = s.bassDb.toDouble(),
                trebleDb = s.trebleDb.toDouble(),
                freqs = DoubleArray(bands.size) { bands[it].freqHz.toDouble() },
                gains = DoubleArray(bands.size) { bands[it].gainDb.toDouble() },
                qs = DoubleArray(bands.size) { bands[it].q.toDouble() },
                types = IntArray(bands.size) { bands[it].typeId },
                routings = IntArray(bands.size) { bands[it].routingId },
                enableds = BooleanArray(bands.size) { bands[it].enabled }
            )
        }
    }

    private fun applyBypassToProcessor(s: NativeDspSettings, compDb: Float) {
        // Keep engine active so Stage 1 ReplayGain, Stage 10 master volume, and Stage 11 limiter stay live.
        nativeDspProcessor.setDspEnabled(s.dspEnabled)
        nativeDspProcessor.setSoxrQuality(s.soxrQuality)
        nativeDspProcessor.setFloatOutputEnabled(s.floatOutputEnabled)

        nativeDspProcessor.setReverbParams(
            damp = s.reverbDamp.toDouble(),
            filter = s.reverbFilter.toDouble(),
            fade = s.reverbFade.toDouble(),
            preDelay = s.reverbPreDelay.toDouble(),
            preDelayMix = s.reverbPreDelayMix.toDouble(),
            size = s.reverbSize.toDouble(),
            mix = s.reverbMix.toDouble(),
            wetHpfHz = s.reverbWetHpfHz.toDouble(),
            enabled = false
        )

        nativeDspProcessor.setStereoWidth(0f)
        nativeDspProcessor.setBalance(0f)
        // Strict unity cap: compDb is always in [-12, 0] dB; never boosts above 0 dB peak headroom.
        nativeDspProcessor.setPreampDb(compDb.coerceIn(-12f, 0f))
        nativeDspProcessor.setMasterVolume(volumePositionToLinear(s.masterVolumePos.coerceIn(0f, 1f)))

        nativeDspProcessor.setIso226Config(
            enabled = false,
            useManualSpl = s.iso226UseManualSpl,
            manualSpl = s.iso226ManualSpl.toDouble(),
            referencePhon = s.iso226ReferencePhon.toDouble(),
            compensationMode = s.iso226Mode.nativeId,
            autoHeadroom = s.iso226AutoHeadroom
        )

        nativeDspProcessor.setToneAndPeq(
            eqEnabled = false,
            toneEnabled = false,
            eqPreampDb = 0.0,
            bassDb = 0.0,
            trebleDb = 0.0
        )
    }

    private fun Preferences.toNativeDspSettings(): NativeDspSettings {
        val default = NativeDspSettings()
        val bandsJson = this[KEY_PEQ_BANDS_JSON]
        val parsedBands = if (!bandsJson.isNullOrBlank()) {
            runCatching { json.decodeFromString<List<NativeDspPeqBand>>(bandsJson) }
                .getOrDefault(emptyList())
        } else {
            emptyList()
        }
        return NativeDspSettings(
            dspEnabled = this[KEY_DSP_ENABLED] ?: default.dspEnabled,
            soxrQuality = this[KEY_SOXR_QUALITY] ?: default.soxrQuality,
            floatOutputEnabled = this[KEY_FLOAT_OUTPUT] ?: default.floatOutputEnabled,
            reverbEnabled = this[KEY_REVERB_ENABLED] ?: default.reverbEnabled,
            reverbPreset = NativeDspReverbPreset.fromId(
                this[KEY_REVERB_PRESET] ?: default.reverbPreset.id
            ),
            reverbMix = this[KEY_REVERB_MIX] ?: default.reverbMix,
            reverbSize = this[KEY_REVERB_SIZE] ?: default.reverbSize,
            reverbFade = this[KEY_REVERB_FADE] ?: default.reverbFade,
            reverbDamp = this[KEY_REVERB_DAMP] ?: default.reverbDamp,
            reverbFilter = this[KEY_REVERB_FILTER] ?: default.reverbFilter,
            reverbPreDelay = this[KEY_REVERB_PRE_DELAY] ?: default.reverbPreDelay,
            reverbPreDelayMix = this[KEY_REVERB_PRE_DELAY_MIX] ?: default.reverbPreDelayMix,
            reverbWetHpfHz = this[KEY_REVERB_WET_HPF_HZ] ?: default.reverbWetHpfHz,
            stereoWidth = this[KEY_STEREO_WIDTH] ?: default.stereoWidth,
            balance = this[KEY_BALANCE] ?: default.balance,
            preampDb = this[KEY_PREAMP_DB] ?: default.preampDb,
            masterVolumePos = (this[KEY_MASTER_VOLUME_POS] ?: default.masterVolumePos).coerceIn(0f, 1f),
            iso226Enabled = this[KEY_ISO226_ENABLED] ?: default.iso226Enabled,
            iso226Mode = NativeDspIso226Mode.fromNativeId(
                this[KEY_ISO226_MODE] ?: default.iso226Mode.nativeId
            ),
            iso226ReferencePhon = this[KEY_ISO226_REF_PHON] ?: default.iso226ReferencePhon,
            iso226ManualSpl = this[KEY_ISO226_MANUAL_SPL] ?: default.iso226ManualSpl,
            iso226UseManualSpl = this[KEY_ISO226_USE_MANUAL_SPL] ?: default.iso226UseManualSpl,
            iso226AutoHeadroom = this[KEY_ISO226_AUTO_HEADROOM] ?: default.iso226AutoHeadroom,
            eqEnabled = this[KEY_EQ_ENABLED] ?: default.eqEnabled,
            toneEnabled = this[KEY_TONE_ENABLED] ?: default.toneEnabled,
            eqPreampDb = this[KEY_EQ_PREAMP_DB] ?: default.eqPreampDb,
            bassDb = this[KEY_BASS_DB] ?: default.bassDb,
            trebleDb = this[KEY_TREBLE_DB] ?: default.trebleDb,
            peqBands = parsedBands
        )
    }

    private fun Preferences.toPresetList(): List<NativeDspPreset> {
        val raw = this[KEY_PRESETS_JSON] ?: return emptyList()
        if (raw.isBlank()) return emptyList()
        return runCatching {
            json.decodeFromString<List<NativeDspPreset>>(raw).map { it.sanitized() }
        }.getOrDefault(emptyList())
    }

    private fun Preferences.toAutoSwitchConfig(): NativeDspAutoSwitchConfig {
        val raw = this[KEY_AUTO_SWITCH_JSON] ?: return NativeDspAutoSwitchConfig()
        if (raw.isBlank()) return NativeDspAutoSwitchConfig()
        return runCatching {
            json.decodeFromString<NativeDspAutoSwitchConfig>(raw)
        }.getOrDefault(NativeDspAutoSwitchConfig())
    }

    private fun Preferences.toTransitionSettings(): TransitionSettings {
        val raw = this[KEY_TRANSITION_SETTINGS_JSON] ?: return TransitionSettings()
        if (raw.isBlank()) return TransitionSettings()
        return runCatching {
            json.decodeFromString<TransitionSettings>(raw).sanitized()
        }.getOrDefault(TransitionSettings())
    }

    private fun isUsbOutputType(type: Int): Boolean =
        type == AudioDeviceInfo.TYPE_USB_DEVICE ||
            type == AudioDeviceInfo.TYPE_USB_ACCESSORY ||
            type == AudioDeviceInfo.TYPE_USB_HEADSET // API 26+ (minSdk = 26)

    private fun isWiredOutputType(type: Int): Boolean =
        type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
            type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
            type == AudioDeviceInfo.TYPE_LINE_ANALOG ||
            type == AudioDeviceInfo.TYPE_LINE_DIGITAL

    private fun isBluetoothOutputType(type: Int): Boolean {
        if (type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
            type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
        ) {
            return true
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                type == AudioDeviceInfo.TYPE_BLE_SPEAKER
            ) {
                return true
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (type == AudioDeviceInfo.TYPE_BLE_BROADCAST) {
                return true
            }
        }
        return false
    }

    companion object {
        private const val MAX_PEQ_BANDS = 32

        /** Cubic logarithmic audio taper: <=0.001f mutes, else pos^3 (1.0=0 dB, 0.75=-7.5 dB, 0.5=-18.1 dB). */
        fun volumePositionToLinear(pos: Float): Float {
            val clamped = if (pos.isFinite()) pos.coerceIn(0f, 1f) else 1f
            return if (clamped <= 0.001f) 0f else clamped * clamped * clamped
        }

        fun volumePositionToDbLabel(pos: Float): String {
            val linear = volumePositionToLinear(pos)
            return if (linear <= 0f) {
                "Mute"
            } else {
                "%.1f dB".format(Locale.ROOT, 20.0 * log10(linear.toDouble()))
            }
        }

        private val KEY_DSP_ENABLED = booleanPreferencesKey("dsp_enabled")
        private val KEY_SOXR_QUALITY = intPreferencesKey("soxr_quality")
        private val KEY_FLOAT_OUTPUT = booleanPreferencesKey("float_output_enabled")
        private val KEY_REVERB_ENABLED = booleanPreferencesKey("reverb_enabled")
        private val KEY_REVERB_PRESET = intPreferencesKey("reverb_preset")
        private val KEY_REVERB_MIX = floatPreferencesKey("reverb_mix")
        private val KEY_REVERB_SIZE = floatPreferencesKey("reverb_size")
        private val KEY_REVERB_FADE = floatPreferencesKey("reverb_fade")
        private val KEY_REVERB_DAMP = floatPreferencesKey("reverb_damp")
        private val KEY_REVERB_FILTER = floatPreferencesKey("reverb_filter")
        private val KEY_REVERB_PRE_DELAY = floatPreferencesKey("reverb_pre_delay")
        private val KEY_REVERB_PRE_DELAY_MIX = floatPreferencesKey("reverb_pre_delay_mix")
        private val KEY_REVERB_WET_HPF_HZ = floatPreferencesKey("reverb_wet_hpf_hz")
        private val KEY_STEREO_WIDTH = floatPreferencesKey("stereo_width")
        private val KEY_BALANCE = floatPreferencesKey("balance")
        private val KEY_PREAMP_DB = floatPreferencesKey("preamp_db")
        private val KEY_MASTER_VOLUME_POS = floatPreferencesKey("master_volume_pos")
        private val KEY_ISO226_ENABLED = booleanPreferencesKey("iso226_enabled")
        private val KEY_ISO226_MODE = intPreferencesKey("iso226_mode")
        private val KEY_ISO226_REF_PHON = floatPreferencesKey("iso226_reference_phon")
        private val KEY_ISO226_MANUAL_SPL = floatPreferencesKey("iso226_manual_spl")
        private val KEY_ISO226_USE_MANUAL_SPL = booleanPreferencesKey("iso226_use_manual_spl")
        private val KEY_ISO226_AUTO_HEADROOM = booleanPreferencesKey("iso226_auto_headroom")
        private val KEY_EQ_ENABLED = booleanPreferencesKey("eq_enabled")
        private val KEY_TONE_ENABLED = booleanPreferencesKey("tone_enabled")
        private val KEY_EQ_PREAMP_DB = floatPreferencesKey("eq_preamp_db")
        private val KEY_BASS_DB = floatPreferencesKey("bass_db")
        private val KEY_TREBLE_DB = floatPreferencesKey("treble_db")
        private val KEY_PEQ_BANDS_JSON = stringPreferencesKey("peq_bands_json")
        private val KEY_PRESETS_JSON = stringPreferencesKey("dsp_presets_json")
        private val KEY_AUTO_SWITCH_JSON = stringPreferencesKey("dsp_auto_switch_json")
        private val KEY_ACTIVE_PRESET_ID = stringPreferencesKey("active_preset_id")
        private val KEY_TRANSITION_SETTINGS_JSON = stringPreferencesKey("transition_settings_json")
    }
}
