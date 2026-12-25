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
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.sin

@Serializable
enum class TransitionCurve(val label: String) {
    EQUAL_POWER("Equal Power"),
    LINEAR("Linear");

    companion object {
        fun fromName(name: String?): TransitionCurve =
            entries.firstOrNull { it.name.equals(name, ignoreCase = true) } ?: EQUAL_POWER
    }
}

/**
 * Persisted playback transition settings stored as JSON inside the existing `native_dsp` DataStore.
 *
 * Covers auto song change crossfade (with same-album gapless guard and short-track clamp),
 * manual song change fade, seek anti-pop fade, and play/pause fade.
 * Never modifies `STREAM_MUSIC` or `NativeDspSettings.masterVolumePos`.
 */
@Serializable
data class TransitionSettings(
    val masterTransitionsEnabled: Boolean = true,
    val curve: TransitionCurve = TransitionCurve.EQUAL_POWER,
    // Auto Song Change
    val autoCrossfadeEnabled: Boolean = false,
    val autoCrossfadeMs: Int = DEFAULT_AUTO_CROSSFADE_MS,
    val gaplessSameAlbum: Boolean = true,
    val minTrackDurationMs: Int = DEFAULT_MIN_TRACK_DURATION_MS,
    // Manual Song Change
    val manualFadeEnabled: Boolean = true,
    val manualFadeOutMs: Int = DEFAULT_MANUAL_FADE_OUT_MS,
    val manualFadeInMs: Int = DEFAULT_MANUAL_FADE_IN_MS,
    val flushReverbOnManualSkip: Boolean = true,
    // Seek
    val seekFadeEnabled: Boolean = true,
    val seekFadeOutMs: Int = DEFAULT_SEEK_FADE_OUT_MS,
    val seekFadeInMs: Int = DEFAULT_SEEK_FADE_IN_MS,
    // Play / Pause
    val playPauseFadeEnabled: Boolean = true,
    val pauseFadeOutMs: Int = DEFAULT_PAUSE_FADE_OUT_MS,
    val playFadeInMs: Int = DEFAULT_PLAY_FADE_IN_MS
) {
    /** Returns a copy with all durations clamped to safe API 26-35 ranges. */
    fun sanitized(): TransitionSettings = copy(
        autoCrossfadeMs = autoCrossfadeMs.coerceIn(AUTO_CROSSFADE_MIN_MS, AUTO_CROSSFADE_MAX_MS),
        minTrackDurationMs = minTrackDurationMs.coerceIn(MIN_TRACK_FLOOR_MIN_MS, MIN_TRACK_FLOOR_MAX_MS),
        manualFadeOutMs = manualFadeOutMs.coerceIn(MANUAL_FADE_MIN_MS, MANUAL_FADE_MAX_MS),
        manualFadeInMs = manualFadeInMs.coerceIn(MANUAL_FADE_MIN_MS, MANUAL_FADE_MAX_MS),
        seekFadeOutMs = seekFadeOutMs.coerceIn(SEEK_FADE_MIN_MS, SEEK_FADE_MAX_MS),
        seekFadeInMs = seekFadeInMs.coerceIn(SEEK_FADE_MIN_MS, SEEK_FADE_MAX_MS),
        pauseFadeOutMs = pauseFadeOutMs.coerceIn(PLAY_PAUSE_FADE_MIN_MS, PLAY_PAUSE_FADE_MAX_MS),
        playFadeInMs = playFadeInMs.coerceIn(PLAY_PAUSE_FADE_MIN_MS, PLAY_PAUSE_FADE_MAX_MS)
    )

    companion object {
        const val AUTO_CROSSFADE_MIN_MS = 0
        const val AUTO_CROSSFADE_MAX_MS = 12000
        const val AUTO_CROSSFADE_STEP_MS = 100
        const val DEFAULT_AUTO_CROSSFADE_MS = 3000

        const val MIN_TRACK_FLOOR_MIN_MS = 5000
        const val MIN_TRACK_FLOOR_MAX_MS = 60000
        const val MIN_TRACK_FLOOR_STEP_MS = 1000
        const val DEFAULT_MIN_TRACK_DURATION_MS = 15000

        const val MANUAL_FADE_MIN_MS = 0
        const val MANUAL_FADE_MAX_MS = 2000
        const val DEFAULT_MANUAL_FADE_OUT_MS = 180
        const val DEFAULT_MANUAL_FADE_IN_MS = 180

        const val SEEK_FADE_MIN_MS = 0
        const val SEEK_FADE_MAX_MS = 500
        const val DEFAULT_SEEK_FADE_OUT_MS = 45
        const val DEFAULT_SEEK_FADE_IN_MS = 60

        const val PLAY_PAUSE_FADE_MIN_MS = 0
        const val PLAY_PAUSE_FADE_MAX_MS = 1500
        const val DEFAULT_PAUSE_FADE_OUT_MS = 160
        const val DEFAULT_PLAY_FADE_IN_MS = 160
    }
}

/**
 * Pure Kotlin transition math mirrored from PowerampMac (`PlaybackModels.swift`)
 * with conservative short-track clamping suitable for mobile playback.
 */
object TransitionMath {
    const val LARGE_SEEK_FLUSH_THRESHOLD_MS = 1500L
    const val MIN_EFFECTIVE_TRANSITION_MS = 50

    /**
     * Returns `(outgoingGain, incomingGain)` for normalized progress `t` in `[0, 1]`.
     *
     * - [TransitionCurve.EQUAL_POWER]: `cos(t * PI / 2)` / `sin(t * PI / 2)` (`out^2 + in^2 == 1.0`)
     * - [TransitionCurve.LINEAR]: `1 - t` / `t` (`out + in == 1.0`)
     */
    fun gainPair(progress: Float, curve: TransitionCurve): Pair<Float, Float> {
        val t = if (progress.isFinite()) progress.coerceIn(0f, 1f) else 1f
        if (t <= 0f) return 1f to 0f
        if (t >= 1f) return 0f to 1f
        return when (curve) {
            TransitionCurve.EQUAL_POWER -> {
                val theta = t.toDouble() * (PI / 2.0)
                cos(theta).toFloat().coerceIn(0f, 1f) to sin(theta).toFloat().coerceIn(0f, 1f)
            }

            TransitionCurve.LINEAR -> {
                (1f - t).coerceIn(0f, 1f) to t.coerceIn(0f, 1f)
            }
        }
    }

    /**
     * Clamps auto-crossfade duration safely so short tracks/skits or unknown durations never
     * overlap catastrophically:
     * - Returns `0` when `requestedMs <= 0`, either duration is unknown/non-positive,
     *   or `min(outgoingDurationMs, incomingDurationMs) < minTrackMs`.
     * - Otherwise clamps to `min(requestedMs, min(outgoingDurationMs, incomingDurationMs) / 3)`.
     */
    fun effectiveCrossfadeMs(
        requestedMs: Int,
        outgoingDurationMs: Long,
        incomingDurationMs: Long,
        minTrackMs: Int
    ): Int {
        if (requestedMs <= 0) return 0
        if (outgoingDurationMs <= 0L || incomingDurationMs <= 0L) return 0
        val shorterMs = min(outgoingDurationMs, incomingDurationMs)
        val floorMs = minTrackMs.coerceAtLeast(0).toLong()
        if (shorterMs < floorMs) return 0
        val maxAllowedMs = (shorterMs / 3L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        return min(requestedMs, maxAllowedMs).coerceAtLeast(0)
    }

    /**
     * Mirrors PowerampMac's `keepSameAlbumGapless` rule, additionally gated by
     * contiguous track order when track numbers are available.
     */
    fun shouldGaplessInstead(
        sameAlbum: Boolean,
        contiguousTrackOrder: Boolean,
        gaplessSameAlbum: Boolean
    ): Boolean = gaplessSameAlbum && sameAlbum && contiguousTrackOrder

    /**
     * Returns true if both tracks share the same non-empty album name and (when present on both)
     * matching albumArtist/artist (case-insensitive, trimmed).
     */
    fun isSameAlbum(
        outgoingAlbum: String?,
        outgoingArtist: String?,
        outgoingAlbumArtist: String?,
        incomingAlbum: String?,
        incomingArtist: String?,
        incomingAlbumArtist: String?
    ): Boolean {
        val outAlbum = outgoingAlbum?.trim()?.lowercase().orEmpty()
        val inAlbum = incomingAlbum?.trim()?.lowercase().orEmpty()
        if (outAlbum.isEmpty() || outAlbum != inAlbum) return false

        val outArtist = outgoingAlbumArtist?.trim()?.takeIf { it.isNotEmpty() }?.lowercase()
            ?: outgoingArtist?.trim()?.lowercase().orEmpty()
        val inArtist = incomingAlbumArtist?.trim()?.takeIf { it.isNotEmpty() }?.lowercase()
            ?: incomingArtist?.trim()?.lowercase().orEmpty()

        return if (outArtist.isNotEmpty() && inArtist.isNotEmpty()) {
            outArtist == inArtist
        } else {
            true
        }
    }

    /**
     * Checks whether two MediaStore track numbers are consecutive (supports `disc * 1000 + track`).
     * Returns `null` if either track number is missing/invalid (`<= 0`).
     */
    fun isContiguousTrackNumber(outgoingTrackRaw: Int?, incomingTrackRaw: Int?): Boolean? {
        val outRaw = outgoingTrackRaw ?: return null
        val inRaw = incomingTrackRaw ?: return null
        if (outRaw <= 0 || inRaw <= 0) return null

        val outDisc = outRaw / 1000
        val outTrack = outRaw % 1000
        val inDisc = inRaw / 1000
        val inTrack = inRaw % 1000

        return (outDisc == inDisc && inTrack == outTrack + 1) ||
            (inDisc == outDisc + 1 && inTrack == 1)
    }

    /**
     * Computes remaining monotonic ramp duration when starting from [fromLevel] toward [toLevel]
     * so mid-ramp reversals (`play -> pause -> play`) stay continuous and proportional.
     */
    fun rampDurationMs(fromLevel: Float, toLevel: Float, fullDurationMs: Int): Long {
        if (fullDurationMs <= 0) return 0L
        val safeFrom = if (fromLevel.isFinite()) fromLevel.coerceIn(0f, 1f) else 1f
        val safeTo = if (toLevel.isFinite()) toLevel.coerceIn(0f, 1f) else 1f
        val delta = abs(safeTo - safeFrom)
        if (delta <= 1.0e-4f) return 0L
        return (delta * fullDurationMs.toFloat()).roundToLong().coerceAtLeast(0L)
    }

    /** Monotonic linear interpolation clamped cleanly to `[0f, 1f]`. */
    fun interpolateLevel(startLevel: Float, targetLevel: Float, fraction: Float): Float {
        val s = if (startLevel.isFinite()) startLevel.coerceIn(0f, 1f) else 1f
        val t = if (targetLevel.isFinite()) targetLevel.coerceIn(0f, 1f) else 1f
        val f = if (fraction.isFinite()) fraction.coerceIn(0f, 1f) else 1f
        return (s + (t - s) * f).coerceIn(0f, 1f)
    }

    /** Snaps slider ms value to the nearest [stepMs] increment within `[minMs, maxMs]`. */
    fun snapToStep(valueMs: Float, minMs: Int, maxMs: Int, stepMs: Int): Int {
        val clamped = valueMs.coerceIn(minMs.toFloat(), maxMs.toFloat())
        if (stepMs <= 1) return clamped.roundToInt().coerceIn(minMs, maxMs)
        return ((clamped / stepMs).roundToInt() * stepMs).coerceIn(minMs, maxMs)
    }
}
