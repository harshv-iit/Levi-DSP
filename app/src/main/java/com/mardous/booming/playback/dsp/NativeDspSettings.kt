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

enum class NativeDspReverbPreset(
    val id: Int,
    val label: String,
    val damp: Float,
    val filter: Float,
    val fade: Float,
    val preDelay: Float,
    val preDelayMix: Float,
    val size: Float,
    val mix: Float,
    val wetHpfHz: Float
) {
    CONCRETE_LOUNGE(
        id = NativeDspAudioProcessor.PRESET_CONCRETE_LOUNGE,
        label = "Concrete Lounge",
        damp = 0.47f,
        filter = 0.61f,
        fade = 0.10f,
        preDelay = 0.10f,
        preDelayMix = 1.00f,
        size = 0.80f,
        mix = 0.85f,
        wetHpfHz = 180.0f
    ),
    DAILY_DEPTH(
        id = NativeDspAudioProcessor.PRESET_DAILY_DEPTH,
        label = "Daily Depth",
        damp = 0.41f,
        filter = 0.70f,
        fade = 0.50f,
        preDelay = 0.12f,
        preDelayMix = 0.43f,
        size = 0.24f,
        mix = 0.45f,
        wetHpfHz = 0.0f
    ),
    MAX_SEPARATION(
        id = NativeDspAudioProcessor.PRESET_MAX_SEPARATION,
        label = "Max Separation",
        damp = 0.80f,
        filter = 0.60f,
        fade = 0.32f,
        preDelay = 0.50f,
        preDelayMix = 0.55f,
        size = 0.90f,
        mix = 0.23f,
        wetHpfHz = 0.0f
    );

    companion object {
        fun fromId(id: Int): NativeDspReverbPreset =
            entries.firstOrNull { it.id == id } ?: CONCRETE_LOUNGE
    }
}

/** Matches booming::dsp::FilterType in dsp_common.h */
enum class NativeDspFilterType(val nativeId: Int, val label: String) {
    PEAKING(0, "Peaking"),
    LOW_SHELF(1, "Low Shelf"),
    HIGH_SHELF(2, "High Shelf"),
    LOW_PASS(3, "Low Pass"),
    HIGH_PASS(4, "High Pass"),
    NOTCH(5, "Notch"),
    BAND_PASS(6, "Band Pass");

    companion object {
        fun fromNativeId(id: Int): NativeDspFilterType =
            entries.firstOrNull { it.nativeId == id } ?: PEAKING
    }
}

/** Matches booming::dsp::PEQChannelRouting in parametric_eq_dsp.h */
enum class NativeDspChannelRouting(val nativeId: Int, val label: String) {
    STEREO(0, "Stereo"),
    MID(1, "Mid"),
    SIDE(2, "Side"),
    LEFT(3, "Left"),
    RIGHT(4, "Right");

    companion object {
        fun fromNativeId(id: Int): NativeDspChannelRouting =
            entries.firstOrNull { it.nativeId == id } ?: STEREO
    }
}

/** Matches booming::dsp::ISO226CompensationMode in iso226_loudness_dsp.h */
enum class NativeDspIso226Mode(val nativeId: Int, val label: String) {
    QUIET_ONLY(0, "Quiet Only"),
    BIDIRECTIONAL(1, "Bidirectional"),
    LOUD_ONLY(2, "Loud Only");

    companion object {
        fun fromNativeId(id: Int): NativeDspIso226Mode =
            entries.firstOrNull { it.nativeId == id } ?: QUIET_ONLY
    }
}

@Serializable
data class NativeDspPeqBand(
    val id: Int,
    val enabled: Boolean = true,
    val freqHz: Float = 1000f,
    val gainDb: Float = 0f,
    val q: Float = 1.4f,
    val typeId: Int = NativeDspFilterType.PEAKING.nativeId,
    val routingId: Int = NativeDspChannelRouting.STEREO.nativeId
) {
    val filterType: NativeDspFilterType
        get() = NativeDspFilterType.fromNativeId(typeId)

    val routing: NativeDspChannelRouting
        get() = NativeDspChannelRouting.fromNativeId(routingId)
}

data class NativeDspSettings(
    val dspEnabled: Boolean = true,
    val soxrQuality: Int = NativeDspAudioProcessor.QUALITY_HQ,
    val floatOutputEnabled: Boolean = false,
    val reverbEnabled: Boolean = true,
    val reverbPreset: NativeDspReverbPreset = NativeDspReverbPreset.CONCRETE_LOUNGE,
    val reverbMix: Float = NativeDspReverbPreset.CONCRETE_LOUNGE.mix,
    val reverbSize: Float = NativeDspReverbPreset.CONCRETE_LOUNGE.size,
    val reverbFade: Float = NativeDspReverbPreset.CONCRETE_LOUNGE.fade,
    val reverbDamp: Float = NativeDspReverbPreset.CONCRETE_LOUNGE.damp,
    val reverbFilter: Float = NativeDspReverbPreset.CONCRETE_LOUNGE.filter,
    val reverbPreDelay: Float = NativeDspReverbPreset.CONCRETE_LOUNGE.preDelay,
    val reverbPreDelayMix: Float = NativeDspReverbPreset.CONCRETE_LOUNGE.preDelayMix,
    val reverbWetHpfHz: Float = NativeDspReverbPreset.CONCRETE_LOUNGE.wetHpfHz,
    val stereoWidth: Float = 0.0f,
    val balance: Float = 0.0f,
    val preampDb: Float = 0.0f,
    val masterVolumePos: Float = 1.0f,
    val iso226Enabled: Boolean = false,
    val iso226Mode: NativeDspIso226Mode = NativeDspIso226Mode.QUIET_ONLY,
    val iso226ReferencePhon: Float = 83.0f,
    val iso226ManualSpl: Float = 78.0f,
    val iso226UseManualSpl: Boolean = true,
    val iso226AutoHeadroom: Boolean = true,
    val eqEnabled: Boolean = false,
    val toneEnabled: Boolean = false,
    val eqPreampDb: Float = 0.0f,
    val bassDb: Float = 0.0f,
    val trebleDb: Float = 0.0f,
    val peqBands: List<NativeDspPeqBand> = emptyList()
)

data class NativeDspTelemetry(
    val correlation: Float = 0f,
    val sideMidDb: Float = 0f,
    val limiterGainReductionDb: Float = 0f,
    val valid: Boolean = false
)
