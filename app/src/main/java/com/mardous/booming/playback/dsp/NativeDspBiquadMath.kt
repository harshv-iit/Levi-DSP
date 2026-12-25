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

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

internal data class LoudnessMatchEstimate(
    val estimatedDeltaDb: Float,
    val bypassCompDb: Float
)

internal data class NativeDspBiquadCoeffs(
    val b0: Double,
    val b1: Double,
    val b2: Double,
    val a1: Double,
    val a2: Double,
    val isBypassed: Boolean = false
) {
    fun magnitudeAt(freqHz: Double, sampleRate: Double): Double {
        if (isBypassed || !sampleRate.isFinite() || sampleRate <= 0.0 ||
            !freqHz.isFinite() || freqHz <= 0.0
        ) {
            return 1.0
        }
        val w = 2.0 * PI * freqHz / sampleRate
        val cosW = cos(w)
        val sinW = sin(w)
        val cos2W = cos(2.0 * w)
        val sin2W = sin(2.0 * w)

        val numRe = b0 + b1 * cosW + b2 * cos2W
        val numIm = -(b1 * sinW + b2 * sin2W)
        val denRe = 1.0 + a1 * cosW + a2 * cos2W
        val denIm = -(a1 * sinW + a2 * sin2W)

        val numMagSq = numRe * numRe + numIm * numIm
        val denMagSq = denRe * denRe + denIm * denIm
        if (denMagSq <= 1.0e-24) return 1.0
        return sqrt(numMagSq / denMagSq)
    }

    companion object {
        val IDENTITY = NativeDspBiquadCoeffs(1.0, 0.0, 0.0, 0.0, 0.0, isBypassed = true)

        /** Exact Kotlin port of booming::dsp::computeRBJBiquad in dsp_common.h. */
        fun compute(
            type: NativeDspFilterType,
            freqHz: Double,
            gainDb: Double,
            q: Double,
            sampleRate: Double = NativeDspBiquadMath.SAMPLE_RATE_HZ,
            enabled: Boolean = true
        ): NativeDspBiquadCoeffs {
            if (!enabled || !sampleRate.isFinite() || sampleRate <= 0.0 ||
                !freqHz.isFinite() || freqHz <= 0.0 || !q.isFinite() || q <= 0.0 || !gainDb.isFinite()
            ) {
                return IDENTITY
            }
            if (freqHz >= 0.49 * sampleRate) return IDENTITY

            val safeFreq = min(0.489999 * sampleRate, max(10.0, freqHz))
            val safeQ = min(20.0, max(0.1, q))
            val safeGainDb = min(24.0, max(-24.0, gainDb))

            val supportsGain = type == NativeDspFilterType.PEAKING ||
                type == NativeDspFilterType.LOW_SHELF ||
                type == NativeDspFilterType.HIGH_SHELF
            if (supportsGain && abs(safeGainDb) < 1.0e-6) return IDENTITY

            val omega0 = 2.0 * PI * safeFreq / sampleRate
            val cosW = cos(omega0)
            val sinW = sin(omega0)
            val alpha = sinW / (2.0 * safeQ)
            val a = 10.0.pow(safeGainDb / 40.0)

            val rawB0: Double
            val rawB1: Double
            val rawB2: Double
            val rawA0: Double
            val rawA1: Double
            val rawA2: Double

            when (type) {
                NativeDspFilterType.PEAKING -> {
                    rawB0 = 1.0 + alpha * a
                    rawB1 = -2.0 * cosW
                    rawB2 = 1.0 - alpha * a
                    rawA0 = 1.0 + alpha / a
                    rawA1 = -2.0 * cosW
                    rawA2 = 1.0 - alpha / a
                }
                NativeDspFilterType.LOW_SHELF -> {
                    val twoSqrtAAlpha = 2.0 * sqrt(a) * alpha
                    val ap1 = a + 1.0
                    val am1 = a - 1.0
                    rawB0 = a * (ap1 - am1 * cosW + twoSqrtAAlpha)
                    rawB1 = 2.0 * a * (am1 - ap1 * cosW)
                    rawB2 = a * (ap1 - am1 * cosW - twoSqrtAAlpha)
                    rawA0 = ap1 + am1 * cosW + twoSqrtAAlpha
                    rawA1 = -2.0 * (am1 + ap1 * cosW)
                    rawA2 = ap1 + am1 * cosW - twoSqrtAAlpha
                }
                NativeDspFilterType.HIGH_SHELF -> {
                    val twoSqrtAAlpha = 2.0 * sqrt(a) * alpha
                    val ap1 = a + 1.0
                    val am1 = a - 1.0
                    rawB0 = a * (ap1 + am1 * cosW + twoSqrtAAlpha)
                    rawB1 = -2.0 * a * (am1 + ap1 * cosW)
                    rawB2 = a * (ap1 + am1 * cosW - twoSqrtAAlpha)
                    rawA0 = ap1 - am1 * cosW + twoSqrtAAlpha
                    rawA1 = 2.0 * (am1 - ap1 * cosW)
                    rawA2 = ap1 - am1 * cosW - twoSqrtAAlpha
                }
                NativeDspFilterType.LOW_PASS -> {
                    rawB0 = (1.0 - cosW) * 0.5
                    rawB1 = 1.0 - cosW
                    rawB2 = (1.0 - cosW) * 0.5
                    rawA0 = 1.0 + alpha
                    rawA1 = -2.0 * cosW
                    rawA2 = 1.0 - alpha
                }
                NativeDspFilterType.HIGH_PASS -> {
                    rawB0 = (1.0 + cosW) * 0.5
                    rawB1 = -(1.0 + cosW)
                    rawB2 = (1.0 + cosW) * 0.5
                    rawA0 = 1.0 + alpha
                    rawA1 = -2.0 * cosW
                    rawA2 = 1.0 - alpha
                }
                NativeDspFilterType.NOTCH -> {
                    rawB0 = 1.0
                    rawB1 = -2.0 * cosW
                    rawB2 = 1.0
                    rawA0 = 1.0 + alpha
                    rawA1 = -2.0 * cosW
                    rawA2 = 1.0 - alpha
                }
                NativeDspFilterType.BAND_PASS -> {
                    rawB0 = alpha
                    rawB1 = 0.0
                    rawB2 = -alpha
                    rawA0 = 1.0 + alpha
                    rawA1 = -2.0 * cosW
                    rawA2 = 1.0 - alpha
                }
            }

            if (!rawA0.isFinite() || abs(rawA0) <= 1.0e-18) return IDENTITY
            val invA0 = 1.0 / rawA0
            val nb0 = rawB0 * invA0
            val nb1 = rawB1 * invA0
            val nb2 = rawB2 * invA0
            val na1 = rawA1 * invA0
            val na2 = rawA2 * invA0
            return if (nb0.isFinite() && nb1.isFinite() && nb2.isFinite() && na1.isFinite() && na2.isFinite()) {
                NativeDspBiquadCoeffs(nb0, nb1, nb2, na1, na2)
            } else {
                IDENTITY
            }
        }
    }
}

internal object NativeDspBiquadMath {
    const val SAMPLE_RATE_HZ = 48000.0
    const val BASS_SHELF_HZ = 100.0
    const val TREBLE_SHELF_HZ = 10000.0
    const val TONE_SHELF_Q = 0.7071067811865476

    private const val MIDBAND_MIN_HZ = 200.0
    private const val MIDBAND_MAX_HZ = 4000.0
    private const val MIDBAND_SAMPLE_COUNT = 16
    private const val MIN_DELTA_DB = -12.0
    private const val MAX_DELTA_DB = 6.0

    /**
     * Estimates the static midband loudness delta (200 Hz..4 kHz RMS average) introduced by
     * active EQ/Tone/Preamp stages.
     *
     * Safety invariant: `bypassCompDb` is strictly clamped to `[-12.0, 0.0]` dB so B (Bypass)
     * mode NEVER boosts above unity (0 dB peak headroom).
     */
    fun estimateLoudnessMatch(settings: NativeDspSettings): LoudnessMatchEstimate {
        val leftFilters = ArrayList<NativeDspBiquadCoeffs>()
        val rightFilters = ArrayList<NativeDspBiquadCoeffs>()

        if (settings.eqEnabled) {
            for (band in settings.peqBands) {
                if (!band.enabled) continue
                val c = NativeDspBiquadCoeffs.compute(
                    type = band.filterType,
                    freqHz = band.freqHz.toDouble(),
                    gainDb = band.gainDb.toDouble(),
                    q = band.q.toDouble(),
                    sampleRate = SAMPLE_RATE_HZ,
                    enabled = true
                )
                if (c.isBypassed) continue
                when (band.routing) {
                    NativeDspChannelRouting.STEREO,
                    NativeDspChannelRouting.MID -> {
                        leftFilters.add(c)
                        rightFilters.add(c)
                    }
                    NativeDspChannelRouting.LEFT -> leftFilters.add(c)
                    NativeDspChannelRouting.RIGHT -> rightFilters.add(c)
                    NativeDspChannelRouting.SIDE -> Unit
                }
            }
        }

        if (settings.toneEnabled) {
            val bass = NativeDspBiquadCoeffs.compute(
                type = NativeDspFilterType.LOW_SHELF,
                freqHz = BASS_SHELF_HZ,
                gainDb = settings.bassDb.toDouble(),
                q = TONE_SHELF_Q,
                sampleRate = SAMPLE_RATE_HZ,
                enabled = abs(settings.bassDb) > 1.0e-5f
            )
            if (!bass.isBypassed) {
                leftFilters.add(bass)
                rightFilters.add(bass)
            }
            val treble = NativeDspBiquadCoeffs.compute(
                type = NativeDspFilterType.HIGH_SHELF,
                freqHz = TREBLE_SHELF_HZ,
                gainDb = settings.trebleDb.toDouble(),
                q = TONE_SHELF_Q,
                sampleRate = SAMPLE_RATE_HZ,
                enabled = abs(settings.trebleDb) > 1.0e-5f
            )
            if (!treble.isBypassed) {
                leftFilters.add(treble)
                rightFilters.add(treble)
            }
        }

        val logRatio = MIDBAND_MAX_HZ / MIDBAND_MIN_HZ
        var powerSum = 0.0
        for (i in 0 until MIDBAND_SAMPLE_COUNT) {
            val frac = i.toDouble() / (MIDBAND_SAMPLE_COUNT - 1)
            val freq = MIDBAND_MIN_HZ * logRatio.pow(frac)
            var leftMag = 1.0
            for (c in leftFilters) {
                leftMag *= c.magnitudeAt(freq, SAMPLE_RATE_HZ)
            }
            var rightMag = 1.0
            for (c in rightFilters) {
                rightMag *= c.magnitudeAt(freq, SAMPLE_RATE_HZ)
            }
            val avgChPower = 0.5 * (leftMag * leftMag + rightMag * rightMag)
            powerSum += avgChPower
        }
        val avgPower = max(1.0e-6, powerSum / MIDBAND_SAMPLE_COUNT)
        val filterRmsDb = 10.0 * log10(avgPower)

        val userPreampDb = if (settings.preampDb.isFinite()) settings.preampDb.toDouble() else 0.0
        val eqPreampDb = if (settings.eqEnabled && settings.eqPreampDb.isFinite()) {
            settings.eqPreampDb.toDouble()
        } else {
            0.0
        }
        val rawDeltaDb = userPreampDb + eqPreampDb + filterRmsDb
        val safeDeltaDb = if (rawDeltaDb.isFinite()) rawDeltaDb else 0.0
        val estimatedDeltaDb = safeDeltaDb.coerceIn(MIN_DELTA_DB, MAX_DELTA_DB)
        // Strict unity headroom cap: never boost above 0.0 dB in B (Bypass) mode.
        val bypassCompDb = estimatedDeltaDb.coerceIn(MIN_DELTA_DB, 0.0)
        return LoudnessMatchEstimate(
            estimatedDeltaDb = estimatedDeltaDb.toFloat(),
            bypassCompDb = bypassCompDb.toFloat()
        )
    }
}
