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

import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import java.util.UUID

/**
 * Active audio output route classification with priority USB > WIRED > BLUETOOTH > SPEAKER.
 */
enum class OutputRoute(
    val displayLabel: String,
    val shortLabel: String
) {
    USB(displayLabel = "USB Audio", shortLabel = "USB"),
    WIRED(displayLabel = "Wired Headphones", shortLabel = "Wired"),
    BLUETOOTH(displayLabel = "Bluetooth", shortLabel = "BT"),
    SPEAKER(displayLabel = "Speaker", shortLabel = "Spkr");

    companion object {
        fun fromName(name: String?): OutputRoute? =
            entries.firstOrNull { it.name.equals(name, ignoreCase = true) }
    }
}

/**
 * Full DSP tuning snapshot stored inside a [NativeDspPreset].
 *
 * Explicitly EXCLUDES `masterVolumePos`, `dspEnabled` bypass, and engine/sink settings
 * (`soxrQuality`, `floatOutputEnabled`) so loading or auto-switching a preset NEVER changes
 * listening volume, master bypass state, or sink output format.
 */
@Serializable
data class NativeDspPresetSnapshot(
    val eqEnabled: Boolean = false,
    val eqPreampDb: Float = 0.0f,
    val peqBands: List<NativeDspPeqBand> = emptyList(),
    val toneEnabled: Boolean = false,
    val bassDb: Float = 0.0f,
    val trebleDb: Float = 0.0f,
    val stereoWidth: Float = 0.0f,
    val balance: Float = 0.0f,
    val preampDb: Float = 0.0f,
    val iso226Enabled: Boolean = false,
    val iso226ModeId: Int = NativeDspIso226Mode.QUIET_ONLY.nativeId,
    val iso226ReferencePhon: Float = 83.0f,
    val iso226ManualSpl: Float = 78.0f,
    val iso226UseManualSpl: Boolean = true,
    val iso226AutoHeadroom: Boolean = true,
    val reverbEnabled: Boolean = true,
    val reverbPresetId: Int = NativeDspReverbPreset.CONCRETE_LOUNGE.id,
    val reverbMix: Float = NativeDspReverbPreset.CONCRETE_LOUNGE.mix,
    val reverbSize: Float = NativeDspReverbPreset.CONCRETE_LOUNGE.size,
    val reverbFade: Float = NativeDspReverbPreset.CONCRETE_LOUNGE.fade,
    val reverbDamp: Float = NativeDspReverbPreset.CONCRETE_LOUNGE.damp,
    val reverbFilter: Float = NativeDspReverbPreset.CONCRETE_LOUNGE.filter,
    val reverbPreDelay: Float = NativeDspReverbPreset.CONCRETE_LOUNGE.preDelay,
    val reverbPreDelayMix: Float = NativeDspReverbPreset.CONCRETE_LOUNGE.preDelayMix,
    val reverbWetHpfHz: Float = NativeDspReverbPreset.CONCRETE_LOUNGE.wetHpfHz
) {
    /** Returns a copy where every numeric field is finite and clamped to valid DSP bounds. */
    fun sanitized(): NativeDspPresetSnapshot {
        val defaultReverb = NativeDspReverbPreset.fromId(reverbPresetId)
        val safeBands = peqBands
            .take(MAX_PEQ_BANDS)
            .mapIndexed { index, band ->
                band.copy(
                    id = index + 1,
                    freqHz = safeFloat(band.freqHz, 1000f, 20f, 20000f),
                    gainDb = safeFloat(band.gainDb, 0f, -24f, 24f),
                    q = safeFloat(band.q, 1.4f, 0.1f, 20f),
                    typeId = NativeDspFilterType.fromNativeId(band.typeId).nativeId,
                    routingId = NativeDspChannelRouting.fromNativeId(band.routingId).nativeId
                )
            }

        return copy(
            eqPreampDb = safeFloat(eqPreampDb, 0f, -24f, 12f),
            peqBands = safeBands,
            bassDb = safeFloat(bassDb, 0f, -12f, 12f),
            trebleDb = safeFloat(trebleDb, 0f, -12f, 12f),
            stereoWidth = safeFloat(stereoWidth, 0f, -0.90f, 0.90f),
            balance = safeFloat(balance, 0f, -1.00f, 1.00f),
            preampDb = safeFloat(preampDb, 0f, -15f, 15f),
            iso226ModeId = NativeDspIso226Mode.fromNativeId(iso226ModeId).nativeId,
            iso226ReferencePhon = safeFloat(iso226ReferencePhon, 83f, 60f, 95f),
            iso226ManualSpl = safeFloat(iso226ManualSpl, 78f, 40f, 110f),
            reverbPresetId = defaultReverb.id,
            reverbMix = safeFloat(reverbMix, defaultReverb.mix, 0f, 1f),
            reverbSize = safeFloat(reverbSize, defaultReverb.size, 0f, 1f),
            reverbFade = safeFloat(reverbFade, defaultReverb.fade, 0f, 1f),
            reverbDamp = safeFloat(reverbDamp, defaultReverb.damp, 0f, 1f),
            reverbFilter = safeFloat(reverbFilter, defaultReverb.filter, 0f, 1f),
            reverbPreDelay = safeFloat(reverbPreDelay, defaultReverb.preDelay, 0f, 1f),
            reverbPreDelayMix = safeFloat(reverbPreDelayMix, defaultReverb.preDelayMix, 0f, 1f),
            reverbWetHpfHz = safeFloat(reverbWetHpfHz, defaultReverb.wetHpfHz, 0f, 400f)
        )
    }

    companion object {
        const val MAX_PEQ_BANDS = 32

        fun fromSettings(s: NativeDspSettings): NativeDspPresetSnapshot = NativeDspPresetSnapshot(
            eqEnabled = s.eqEnabled,
            eqPreampDb = s.eqPreampDb,
            peqBands = s.peqBands,
            toneEnabled = s.toneEnabled,
            bassDb = s.bassDb,
            trebleDb = s.trebleDb,
            stereoWidth = s.stereoWidth,
            balance = s.balance,
            preampDb = s.preampDb,
            iso226Enabled = s.iso226Enabled,
            iso226ModeId = s.iso226Mode.nativeId,
            iso226ReferencePhon = s.iso226ReferencePhon,
            iso226ManualSpl = s.iso226ManualSpl,
            iso226UseManualSpl = s.iso226UseManualSpl,
            iso226AutoHeadroom = s.iso226AutoHeadroom,
            reverbEnabled = s.reverbEnabled,
            reverbPresetId = s.reverbPreset.id,
            reverbMix = s.reverbMix,
            reverbSize = s.reverbSize,
            reverbFade = s.reverbFade,
            reverbDamp = s.reverbDamp,
            reverbFilter = s.reverbFilter,
            reverbPreDelay = s.reverbPreDelay,
            reverbPreDelayMix = s.reverbPreDelayMix,
            reverbWetHpfHz = s.reverbWetHpfHz
        ).sanitized()
    }
}

/**
 * Immutable versioned Levi DSP preset suitable for DataStore persistence and JSON export/import.
 */
@Serializable
data class NativeDspPreset(
    val schemaVersion: Int = CURRENT_SCHEMA_VERSION,
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val updatedAtMs: Long = System.currentTimeMillis(),
    val deviceTag: String? = null,
    val snapshot: NativeDspPresetSnapshot
) {
    fun sanitized(): NativeDspPreset = copy(
        schemaVersion = CURRENT_SCHEMA_VERSION,
        id = id.trim().ifEmpty { UUID.randomUUID().toString() },
        name = name.trim().take(MAX_NAME_LENGTH).ifEmpty { "Untitled Preset" },
        updatedAtMs = if (updatedAtMs > 0L) updatedAtMs else System.currentTimeMillis(),
        deviceTag = deviceTag?.trim()?.take(MAX_TAG_LENGTH)?.takeIf { it.isNotEmpty() },
        snapshot = snapshot.sanitized()
    )

    companion object {
        const val CURRENT_SCHEMA_VERSION = 1
        const val MAX_NAME_LENGTH = 64
        const val MAX_TAG_LENGTH = 32
    }
}

/**
 * Persisted output-device auto-switching rules and Wired sub-profiles.
 */
@Serializable
data class NativeDspAutoSwitchConfig(
    val autoSwitchEnabled: Boolean = false,
    val routePresetIds: Map<String, String> = emptyMap(),
    val wiredSubProfileIds: List<String> = emptyList(),
    val activeWiredPresetId: String? = null
) {
    fun presetIdFor(route: OutputRoute): String? = routePresetIds[route.name]

    fun withRoutePreset(route: OutputRoute, presetId: String?): NativeDspAutoSwitchConfig {
        val nextMap = routePresetIds.toMutableMap()
        if (presetId.isNullOrBlank()) {
            nextMap.remove(route.name)
        } else {
            nextMap[route.name] = presetId
        }
        return copy(routePresetIds = nextMap)
    }

    /** Removes any references to preset IDs that no longer exist. */
    fun pruneMissing(validPresetIds: Set<String>): NativeDspAutoSwitchConfig {
        val nextMap = routePresetIds.filterValues { it in validPresetIds }
        val nextWired = wiredSubProfileIds.filter { it in validPresetIds }.distinct()
        val nextActiveWired = activeWiredPresetId?.takeIf { it in validPresetIds }
        return copy(
            routePresetIds = nextMap,
            wiredSubProfileIds = nextWired,
            activeWiredPresetId = nextActiveWired
        )
    }
}

sealed class PresetImportResult {
    data class Success(val preset: NativeDspPreset) : PresetImportResult()
    data class Error(val message: String) : PresetImportResult()
}

object NativeDspPresetJson {
    private val prettyJson = Json {
        prettyPrint = true
        encodeDefaults = true
        ignoreUnknownKeys = true
    }

    private val strictParser = Json {
        ignoreUnknownKeys = true
        isLenient = false
    }

    fun encodePreset(preset: NativeDspPreset): String =
        prettyJson.encodeToString(preset.sanitized())

    /**
     * Strictly validates `schemaVersion == 1`, required object structure, and clamps every
     * numeric tuning field to finite safe DSP ranges.
     */
    fun decodePreset(rawJson: String): PresetImportResult {
        val trimmed = rawJson.trim()
        if (trimmed.isEmpty()) {
            return PresetImportResult.Error("Preset file is empty.")
        }

        val rootElement = try {
            strictParser.parseToJsonElement(trimmed)
        } catch (e: SerializationException) {
            return PresetImportResult.Error("Invalid JSON: ${e.message?.take(120) ?: "syntax error"}")
        } catch (e: IllegalArgumentException) {
            return PresetImportResult.Error("Invalid JSON format.")
        }

        val rootObj: JsonObject = try {
            rootElement.jsonObject
        } catch (_: IllegalArgumentException) {
            return PresetImportResult.Error("Preset JSON must be an object.")
        }

        val schemaElem = rootObj["schemaVersion"] as? JsonPrimitive
            ?: return PresetImportResult.Error("Missing schemaVersion field.")
        val schemaVersion = schemaElem.intOrNull
            ?: return PresetImportResult.Error("schemaVersion must be an integer.")
        if (schemaVersion != NativeDspPreset.CURRENT_SCHEMA_VERSION) {
            return PresetImportResult.Error(
                "Unsupported preset schemaVersion: $schemaVersion (expected ${NativeDspPreset.CURRENT_SCHEMA_VERSION})."
            )
        }

        val nameElem = rootObj["name"] as? JsonPrimitive
        val rawName = nameElem?.takeIf { it.isString }?.content?.trim().orEmpty()
        if (rawName.isEmpty()) {
            return PresetImportResult.Error("Preset is missing a valid name.")
        }

        val snapshotElem = rootObj["snapshot"]
        if (snapshotElem !is JsonObject) {
            return PresetImportResult.Error("Preset is missing a valid snapshot object.")
        }

        val decoded = try {
            strictParser.decodeFromString<NativeDspPreset>(trimmed)
        } catch (e: SerializationException) {
            return PresetImportResult.Error("Invalid preset fields: ${e.message?.take(120) ?: "parse failed"}")
        } catch (e: IllegalArgumentException) {
            return PresetImportResult.Error("Invalid preset values.")
        }

        return PresetImportResult.Success(decoded.sanitized())
    }

    fun buildExportFileName(presetName: String): String {
        val safeName = presetName
            .trim()
            .replace(Regex("[^A-Za-z0-9._-]+"), "-")
            .trim('-', '.', '_')
            .take(48)
            .ifEmpty { "preset" }
        return "LeviDSP-$safeName.json"
    }
}

private fun safeFloat(value: Float, fallback: Float, min: Float, max: Float): Float {
    val candidate = if (value.isFinite()) value else fallback
    return candidate.coerceIn(min, max)
}
