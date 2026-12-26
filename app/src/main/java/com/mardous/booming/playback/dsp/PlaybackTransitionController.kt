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
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.extractor.DefaultExtractorsFactory
import com.mardous.booming.core.model.equalizer.ReplayGainState
import com.mardous.booming.data.model.replaygain.ReplayGainMode
import com.mardous.booming.playback.AdvancedForwardingPlayer
import com.mardous.booming.playback.contentUri
import com.mardous.booming.playback.processor.BalanceAudioProcessor
import com.mardous.booming.playback.processor.ReplayGainAudioProcessor
import com.mardous.booming.playback.renderer.AlacWorkaroundCodecSelector
import com.mardous.booming.playback.renderer.BoomingMusicRenderersFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs

/**
 * Coordinates smooth playback transitions matching PowerampMac transition logic (API 26-35 safe,
 * low-RAM Snapdragon 625 friendly):
 *
 * - Play / Pause monotonic volume ramp with seamless mid-ramp reversal.
 * - Seek anti-pop fade-out -> seek -> fade-in (scrubbing-safe cancellation + large-seek flush).
 * - Manual song change fade-out -> optional reverb flush -> switch -> fade-in.
 * - Auto song change crossfade using a lazy secondary outgoing [ExoPlayer] deck with its own
 *   independent [NativeDspAudioProcessor] (and native C++ handle, proven 100% per-handle with
 *   zero mutable global/static state). Falls back cleanly to sequential fade-out -> switch ->
 *   fade-in when sample rates/channels differ, duration is invalid, or deck prepare fails.
 *
 * Volume safety invariant: ALWAYS scales `player.volume` relative to `baseVolumeProvider()`
 * (`EqualizerManager.soundSettings.value.volume.currentVolume`). NEVER touches `STREAM_MUSIC`
 * or `NativeDspSettings.masterVolumePos`.
 */
@OptIn(UnstableApi::class)
class PlaybackTransitionController(
    private val context: Context,
    private val scope: CoroutineScope,
    private val player: AdvancedForwardingPlayer,
    private val primaryNativeProcessor: NativeDspAudioProcessor,
    private val transitionSettingsFlow: StateFlow<TransitionSettings>,
    private val nativeSettingsProvider: () -> NativeDspSettings,
    private val replayGainStateProvider: () -> ReplayGainState,
    private val baseVolumeProvider: () -> Float
) : AdvancedForwardingPlayer.TransitionInterceptor {

    private data class AudioTrackFormat(val sampleRate: Int, val channelCount: Int)

    private val primaryExo: ExoPlayer get() = player.exoPlayer

    private var rampJob: Job? = null
    private var monitorJob: Job? = null
    private var probeJob: Job? = null

    @Volatile
    private var currentRampLevel: Float = 1f

    @Volatile
    private var isPausingWithFade: Boolean = false

    @Volatile
    private var isCrossfadeActive: Boolean = false

    // Active audio format of the primary deck (from AnalyticsListener / ExoPlayer.audioFormat).
    @Volatile
    private var primaryFormat: AudioTrackFormat? = null

    // Auto-crossfade per-track coordination state.
    private var crossfadedFromKey: String? = null
    private var probedForKey: String? = null
    private var probedIncomingFormat: AudioTrackFormat? = null
    private var probedFailed: Boolean = false
    private var probeLoggedForKey: String? = null
    private var fallbackForKey: String? = null

    // Lazy outgoing crossfade deck (allocated ONLY during the preload/overlap window).
    private var outgoingDeck: ExoPlayer? = null
    private var outgoingNativeProcessor: NativeDspAudioProcessor? = null
    private var outgoingPreparedForKey: String? = null
    private var outgoingDeckReady: Boolean = false
    private var outgoingDeckFailed: Boolean = false
    private var outgoingPreRollStarted: Boolean = false
    private var outgoingPreRollAnchorPosMs: Long = -1L
    private var outgoingPreRollStartElapsedMs: Long = 0L
    private var outgoingHotLoggedForKey: String? = null
    private var outgoingDeckHot: Boolean = false
    private var outgoingResyncCount: Int = 0
    private var outgoingLastResyncElapsedMs: Long = 0L
    private var outgoingIsOpus: Boolean = false

    private val analyticsListener = object : AnalyticsListener {
        override fun onAudioInputFormatChanged(
            eventTime: AnalyticsListener.EventTime,
            format: Format,
            decoderReuseEvaluation: DecoderReuseEvaluation?
        ) {
            if (format.sampleRate > 0 && format.channelCount > 0) {
                primaryFormat = AudioTrackFormat(format.sampleRate, format.channelCount)
            }
        }
    }

    private val playerListener = object : Player.Listener {
        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            if (!isCrossfadeActive) {
                // Reset per-track crossfade tracking whenever playback advances normally.
                clearPreloadState()
                crossfadedFromKey = null
                // Never leave a track stranded muted (e.g. openQueue() sets playWhenReady=true
                // directly without going through onPlay() after a fade-out pause).
                if (primaryExo.playWhenReady && rampJob?.isActive != true && !isPausingWithFade && currentRampLevel < 0.99f) {
                    currentRampLevel = 1f
                    applyPrimaryVolume()
                }
            }
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (isPlaying && !isCrossfadeActive && !isPausingWithFade && rampJob?.isActive != true && currentRampLevel < 0.99f) {
                currentRampLevel = 1f
                applyPrimaryVolume()
            }
            refreshAutoCrossfadeMonitor()
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            if (playbackState == Player.STATE_ENDED || playbackState == Player.STATE_IDLE) {
                releaseOutgoingDeck()
                clearPreloadState()
            }
            refreshAutoCrossfadeMonitor()
        }

        override fun onRepeatModeChanged(repeatMode: Int) {
            if (repeatMode == Player.REPEAT_MODE_ONE && !isCrossfadeActive) {
                releaseOutgoingDeck()
                clearPreloadState()
            }
            refreshAutoCrossfadeMonitor()
        }
    }

    fun attach() {
        primaryExo.addAnalyticsListener(analyticsListener)
        primaryExo.addListener(playerListener)
        player.setTransitionInterceptor(this)
        refreshAutoCrossfadeMonitor()
    }

    fun detach() {
        player.setTransitionInterceptor(null)
        primaryExo.removeListener(playerListener)
        primaryExo.removeAnalyticsListener(analyticsListener)
        cancelAll()
    }

    fun onTransitionSettingsChanged() {
        val settings = transitionSettingsFlow.value
        if (!settings.masterTransitionsEnabled || !settings.autoCrossfadeEnabled || settings.autoCrossfadeMs <= 0) {
            if (!isCrossfadeActive) {
                releaseOutgoingDeck()
                clearPreloadState()
            }
        }
        refreshAutoCrossfadeMonitor()
    }

    /** Re-applies the active ramp scale whenever Booming's player volume setting changes. */
    fun onBaseVolumeChanged(newBaseVolume: Float) {
        val safeBase = sanitizeBaseVolume(newBaseVolume)
        primaryExo.volume = (safeBase * currentRampLevel).coerceIn(0f, 1f)
    }

    /** Cancels any transition ramp so external fades (e.g., Sleep Timer) take clean ownership. */
    fun cancelForExternalFade() {
        cancelRampAndCrossfade(restoreLevel = false)
    }

    fun cancelAll() {
        monitorJob?.cancel()
        monitorJob = null
        cancelRampAndCrossfade(restoreLevel = true)
    }

    // ---- AdvancedForwardingPlayer.TransitionInterceptor ----

    override fun onPlay(): Boolean {
        val settings = transitionSettingsFlow.value.sanitized()
        if (!settings.masterTransitionsEnabled || !settings.playPauseFadeEnabled || settings.playFadeInMs <= 0) {
            cancelRampAndCrossfade(restoreLevel = true)
            primaryExo.play()
            return true
        }

        val wasPausing = isPausingWithFade
        val wasPlaying = primaryExo.isPlaying
        cancelRampAndCrossfade(restoreLevel = false)

        if (wasPlaying && wasPausing) {
            // Seamless mid-ramp reversal: resume ramping upward from exact current level.
            startSingleRamp(targetLevel = 1f, fullDurationMs = settings.playFadeInMs)
            return true
        }

        if (wasPlaying && currentRampLevel >= 0.99f) {
            primaryExo.play()
            return true
        }

        val startLevel = if (wasPausing) currentRampLevel else 0f
        currentRampLevel = startLevel
        applyPrimaryVolume()
        primaryExo.play()
        startSingleRamp(targetLevel = 1f, fullDurationMs = settings.playFadeInMs)
        return true
    }

    override fun onPause(): Boolean {
        val settings = transitionSettingsFlow.value.sanitized()
        if (!settings.masterTransitionsEnabled || !settings.playPauseFadeEnabled ||
            settings.pauseFadeOutMs <= 0 || !primaryExo.isPlaying
        ) {
            cancelRampAndCrossfade(restoreLevel = true)
            primaryExo.pause()
            return true
        }

        cancelRampAndCrossfade(restoreLevel = false)
        isPausingWithFade = true
        val startLevel = currentRampLevel
        val durationMs = TransitionMath.rampDurationMs(startLevel, 0f, settings.pauseFadeOutMs)
        if (durationMs <= 0L) {
            currentRampLevel = 0f
            applyPrimaryVolume()
            primaryExo.pause()
            isPausingWithFade = false
            return true
        }

        rampJob = scope.launch {
            runRamp(startLevel = startLevel, targetLevel = 0f, durationMs = durationMs) { level ->
                currentRampLevel = level
                applyPrimaryVolume()
            }
            primaryExo.pause()
            isPausingWithFade = false
        }
        return true
    }

    override fun onSeekTo(positionMs: Long): Boolean {
        val settings = transitionSettingsFlow.value.sanitized()
        val targetMs = positionMs.coerceAtLeast(0L)
        val deltaMs = abs(targetMs - primaryExo.currentPosition.coerceAtLeast(0L))
        val shouldFlush = settings.flushReverbOnManualSkip &&
            deltaMs > TransitionMath.LARGE_SEEK_FLUSH_THRESHOLD_MS

        if (!settings.masterTransitionsEnabled || !settings.seekFadeEnabled ||
            !primaryExo.isPlaying || (settings.seekFadeOutMs <= 0 && settings.seekFadeInMs <= 0)
        ) {
            if (isCrossfadeActive || (rampJob?.isActive != true && !isPausingWithFade && currentRampLevel < 0.99f)) {
                cancelRampAndCrossfade(restoreLevel = true)
            }
            if (shouldFlush) primaryNativeProcessor.requestReverbFlush()
            primaryExo.seekTo(targetMs)
            return true
        }

        performFadeAction(
            fadeOutMs = settings.seekFadeOutMs,
            fadeInMs = settings.seekFadeInMs,
            flushReverb = shouldFlush
        ) {
            primaryExo.seekTo(targetMs)
        }
        return true
    }

    override fun onSeekTo(mediaItemIndex: Int, positionMs: Long): Boolean {
        if (mediaItemIndex == primaryExo.currentMediaItemIndex) {
            return onSeekTo(positionMs)
        }
        return performManualTrackSwitch(flushBySetting = true) {
            primaryExo.seekTo(mediaItemIndex, positionMs)
        }
    }

    override fun onSeekToNext(): Boolean {
        if (!primaryExo.hasNextMediaItem()) return false
        return performManualTrackSwitch(flushBySetting = true) {
            primaryExo.seekToNext()
        }
    }

    override fun onSeekToNextMediaItem(): Boolean {
        if (!primaryExo.hasNextMediaItem()) return false
        return performManualTrackSwitch(flushBySetting = true) {
            primaryExo.seekToNextMediaItem()
        }
    }

    override fun onSeekToPrevious(): Boolean {
        val pos = primaryExo.currentPosition.coerceAtLeast(0L)
        val maxRewind = primaryExo.maxSeekToPreviousPosition
        if (pos > maxRewind || !primaryExo.hasPreviousMediaItem()) {
            return onSeekTo(0L)
        }
        return performManualTrackSwitch(flushBySetting = true) {
            primaryExo.seekToPrevious()
        }
    }

    override fun onSeekToPreviousMediaItem(): Boolean {
        if (!primaryExo.hasPreviousMediaItem()) return false
        return performManualTrackSwitch(flushBySetting = true) {
            primaryExo.seekToPreviousMediaItem()
        }
    }

    // ---- Internal Single-Deck Ramps ----

    private fun performManualTrackSwitch(flushBySetting: Boolean, switchAction: () -> Unit): Boolean {
        val settings = transitionSettingsFlow.value.sanitized()
        val shouldFlush = flushBySetting && settings.flushReverbOnManualSkip

        if (!settings.masterTransitionsEnabled || !settings.manualFadeEnabled ||
            !primaryExo.isPlaying || (settings.manualFadeOutMs <= 0 && settings.manualFadeInMs <= 0)
        ) {
            if (isCrossfadeActive) cancelRampAndCrossfade(restoreLevel = true)
            if (shouldFlush) primaryNativeProcessor.requestReverbFlush()
            clearPreloadState()
            crossfadedFromKey = null
            switchAction()
            return true
        }

        performFadeAction(
            fadeOutMs = settings.manualFadeOutMs,
            fadeInMs = settings.manualFadeInMs,
            flushReverb = shouldFlush
        ) {
            clearPreloadState()
            crossfadedFromKey = null
            switchAction()
        }
        return true
    }

    private fun performFadeAction(
        fadeOutMs: Int,
        fadeInMs: Int,
        flushReverb: Boolean,
        action: () -> Unit
    ) {
        cancelRampAndCrossfade(restoreLevel = false)
        val startLevel = currentRampLevel
        val outDuration = TransitionMath.rampDurationMs(startLevel, 0f, fadeOutMs)

        rampJob = scope.launch {
            if (outDuration > 0L) {
                runRamp(startLevel = startLevel, targetLevel = 0f, durationMs = outDuration) { level ->
                    currentRampLevel = level
                    applyPrimaryVolume()
                }
            } else {
                currentRampLevel = 0f
                applyPrimaryVolume()
            }

            if (flushReverb) {
                primaryNativeProcessor.requestReverbFlush()
            }
            action()

            if (fadeInMs > 0) {
                val inDuration = TransitionMath.rampDurationMs(0f, 1f, fadeInMs)
                if (inDuration > 0L) {
                    runRamp(startLevel = 0f, targetLevel = 1f, durationMs = inDuration) { level ->
                        currentRampLevel = level
                        applyPrimaryVolume()
                    }
                }
            }
            currentRampLevel = 1f
            applyPrimaryVolume()
        }
    }

    private fun startSingleRamp(targetLevel: Float, fullDurationMs: Int) {
        val startLevel = currentRampLevel
        val durationMs = TransitionMath.rampDurationMs(startLevel, targetLevel, fullDurationMs)
        if (durationMs <= 0L) {
            currentRampLevel = targetLevel
            applyPrimaryVolume()
            return
        }
        rampJob = scope.launch {
            runRamp(startLevel = startLevel, targetLevel = targetLevel, durationMs = durationMs) { level ->
                currentRampLevel = level
                applyPrimaryVolume()
            }
            currentRampLevel = targetLevel
            applyPrimaryVolume()
        }
    }

    private suspend fun runRamp(
        startLevel: Float,
        targetLevel: Float,
        durationMs: Long,
        onStep: (Float) -> Unit
    ) {
        val startTime = SystemClock.elapsedRealtime()
        while (true) {
            val elapsed = SystemClock.elapsedRealtime() - startTime
            val fraction = if (durationMs <= 0L) 1f else (elapsed.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)
            onStep(TransitionMath.interpolateLevel(startLevel, targetLevel, fraction))
            if (fraction >= 1f) break
            delay(RAMP_FRAME_MS)
        }
    }

    // ---- Auto Song Change Crossfade (Dual-Deck + Graceful Sequential Fallback) ----

    private fun refreshAutoCrossfadeMonitor() {
        val settings = transitionSettingsFlow.value
        val shouldMonitor = primaryExo.isPlaying &&
            settings.masterTransitionsEnabled &&
            settings.autoCrossfadeEnabled &&
            settings.autoCrossfadeMs > 0 &&
            primaryExo.repeatMode != Player.REPEAT_MODE_ONE

        if (!shouldMonitor) {
            monitorJob?.cancel()
            monitorJob = null
            return
        }
        if (monitorJob?.isActive == true) return

        monitorJob = scope.launch {
            while (isActive) {
                val pollDelay = tickAutoCrossfade()
                delay(pollDelay)
            }
        }
    }

    private fun tickAutoCrossfade(): Long {
        if (isCrossfadeActive || isPausingWithFade || rampJob?.isActive == true) {
            return MONITOR_IDLE_POLL_MS
        }
        val settings = transitionSettingsFlow.value.sanitized()
        if (!settings.masterTransitionsEnabled || !settings.autoCrossfadeEnabled ||
            settings.autoCrossfadeMs <= 0 || !primaryExo.isPlaying ||
            primaryExo.repeatMode == Player.REPEAT_MODE_ONE
        ) {
            return MONITOR_IDLE_POLL_MS
        }

        val currentIndex = primaryExo.currentMediaItemIndex
        val nextIndex = primaryExo.nextMediaItemIndex
        if (currentIndex == C.INDEX_UNSET || nextIndex == C.INDEX_UNSET || nextIndex == currentIndex) {
            return MONITOR_IDLE_POLL_MS
        }

        val currentItem = primaryExo.currentMediaItem ?: return MONITOR_IDLE_POLL_MS
        val nextItem = primaryExo.getMediaItemAt(nextIndex)
        val trackKey = "$currentIndex:${currentItem.mediaId}->${nextIndex}:${nextItem.mediaId}"
        if (trackKey == crossfadedFromKey) {
            return MONITOR_IDLE_POLL_MS
        }

        // Same-album gapless guard (matching PowerampMac keepSameAlbumGapless).
        val outMeta = currentItem.mediaMetadata
        val inMeta = nextItem.mediaMetadata
        val sameAlbum = TransitionMath.isSameAlbum(
            outgoingAlbum = outMeta.albumTitle?.toString(),
            outgoingArtist = outMeta.artist?.toString(),
            outgoingAlbumArtist = outMeta.albumArtist?.toString(),
            incomingAlbum = inMeta.albumTitle?.toString(),
            incomingArtist = inMeta.artist?.toString(),
            incomingAlbumArtist = inMeta.albumArtist?.toString()
        )
        val contiguous = TransitionMath.isContiguousTrackNumber(
            outgoingTrackRaw = outMeta.trackNumber,
            incomingTrackRaw = inMeta.trackNumber
        ) ?: (!primaryExo.shuffleModeEnabled && nextIndex == currentIndex + 1)

        if (TransitionMath.shouldGaplessInstead(sameAlbum, contiguous, settings.gaplessSameAlbum)) {
            return MONITOR_IDLE_POLL_MS
        }

        // Short-track clamping & unknown duration guard.
        val outDurationMs = primaryExo.duration.let { if (it == C.TIME_UNSET) 0L else it }
        val inDurationMs = inMeta.durationMs ?: 0L
        val effectiveMs = TransitionMath.effectiveCrossfadeMs(
            requestedMs = settings.autoCrossfadeMs,
            outgoingDurationMs = outDurationMs,
            incomingDurationMs = inDurationMs,
            minTrackMs = settings.minTrackDurationMs
        )
        if (effectiveMs < TransitionMath.MIN_EFFECTIVE_TRANSITION_MS) {
            return MONITOR_IDLE_POLL_MS
        }

        val currentPosMs = primaryExo.currentPosition.coerceAtLeast(0L)
        val remainingMs = (outDurationMs - currentPosMs).coerceAtLeast(0L)
        val preloadLeadMs = (effectiveMs.toLong() + PRELOAD_LEAD_MS)
            .coerceAtMost((outDurationMs - 500L).coerceAtLeast(effectiveMs.toLong()))

        if (remainingMs > preloadLeadMs) {
            return if (remainingMs > preloadLeadMs + 2500L) MONITOR_FAR_POLL_MS else MONITOR_IDLE_POLL_MS
        }

        // Preload window: probe incoming sample rate/channels and (if matched) prepare outgoing deck.
        if (probedForKey != trackKey) {
            probedForKey = trackKey
            probedIncomingFormat = null
            probedFailed = false
            probeLoggedForKey = null
            fallbackForKey = null
            Log.d(
                DIAG_TAG,
                "preload start key=$trackKey rem=${remainingMs}ms lead=${preloadLeadMs}ms effective=${effectiveMs}ms"
            )
            probeIncomingFormat(trackKey, nextItem.contentUri)
        }

        val outFmt = resolvePrimaryFormat()
        val inFmt = probedIncomingFormat
        if (outFmt != null && inFmt != null) {
            val formatsMatch = outFmt.sampleRate == inFmt.sampleRate &&
                outFmt.channelCount == inFmt.channelCount &&
                outFmt.channelCount in 1..2
            if (formatsMatch) {
                if (probeLoggedForKey != trackKey) {
                    probeLoggedForKey = trackKey
                    Log.d(
                        DIAG_TAG,
                        "probe result key=$trackKey mode=dual-deck out=${outFmt.sampleRate}Hz/${outFmt.channelCount}ch in=${inFmt.sampleRate}Hz/${inFmt.channelCount}ch"
                    )
                }
                if (outgoingPreparedForKey != trackKey && fallbackForKey != trackKey) {
                    prepareOutgoingDeck(trackKey, currentItem, currentPosMs, outDurationMs)
                }
            } else {
                if (probeLoggedForKey != trackKey) {
                    probeLoggedForKey = trackKey
                    Log.d(
                        DIAG_TAG,
                        "probe result key=$trackKey mode=fallback reason=format_mismatch out=${outFmt.sampleRate}Hz/${outFmt.channelCount}ch in=${inFmt.sampleRate}Hz/${inFmt.channelCount}ch"
                    )
                }
                fallbackForKey = trackKey
                releaseOutgoingDeck()
            }
        } else if (probedFailed) {
            if (probeLoggedForKey != trackKey) {
                probeLoggedForKey = trackKey
                Log.d(DIAG_TAG, "probe result key=$trackKey mode=fallback reason=probe_failed")
            }
            fallbackForKey = trackKey
            releaseOutgoingDeck()
        } else if (outFmt == null && inFmt != null && probeLoggedForKey != trackKey) {
            probeLoggedForKey = trackKey
            Log.d(DIAG_TAG, "probe result key=$trackKey mode=pending reason=no_primary_format")
        }

        // Maintain muted pre-roll (warm up AudioTrack + libsoxr + Dattorro reverb silently).
        val activeDeck = outgoingDeck
        if (activeDeck != null && outgoingPreparedForKey == trackKey && !outgoingDeckFailed) {
            maintainMutedPreRoll(
                trackKey = trackKey,
                deck = activeDeck,
                primaryPosMs = currentPosMs,
                outDurationMs = outDurationMs,
                remainingMs = remainingMs,
                effectiveMs = effectiveMs
            )
        }

        // Trigger window: execute dual-deck overlap OR seamless sequential fallback.
        if (remainingMs <= effectiveMs.toLong()) {
            crossfadedFromKey = trackKey
            val deck = outgoingDeck
            val canDualDeck = fallbackForKey != trackKey &&
                deck != null &&
                outgoingPreparedForKey == trackKey &&
                outgoingDeckReady &&
                !outgoingDeckFailed

            if (canDualDeck) {
                startDualDeckCrossfade(
                    trackKey = trackKey,
                    deck = deck,
                    nextIndex = nextIndex,
                    durationMs = effectiveMs,
                    outDurationMs = outDurationMs,
                    curve = settings.curve
                )
            } else {
                val reason = when {
                    fallbackForKey == trackKey -> "marked_fallback"
                    outgoingDeckFailed -> "deck_error"
                    outFmt == null -> "no_primary_format"
                    inFmt == null -> if (probedFailed) "probe_failed" else "probe_incomplete"
                    deck == null -> "deck_null"
                    outgoingPreparedForKey != trackKey -> "deck_wrong_track"
                    !outgoingDeckReady -> "deck_not_ready"
                    else -> "ineligible"
                }
                Log.d(DIAG_TAG, "fallback key=$trackKey reason=$reason rem=${remainingMs}ms")
                releaseOutgoingDeck()
                startSequentialAutoFallback(
                    trackKey = trackKey,
                    nextIndex = nextIndex,
                    effectiveCrossfadeMs = effectiveMs,
                    curve = settings.curve
                )
            }
            return MONITOR_IDLE_POLL_MS
        }

        return when {
            remainingMs <= effectiveMs.toLong() + TRIGGER_NEAR_WINDOW_MS -> MONITOR_TRIGGER_NEAR_POLL_MS
            outgoingPreparedForKey == trackKey && !outgoingDeckFailed -> MONITOR_PRE_ROLL_POLL_MS
            else -> MONITOR_NEAR_POLL_MS
        }
    }

    private fun resolvePrimaryFormat(): AudioTrackFormat? {
        primaryFormat?.let { return it }
        val exoFmt = primaryExo.audioFormat ?: return null
        if (exoFmt.sampleRate > 0 && exoFmt.channelCount > 0) {
            return AudioTrackFormat(exoFmt.sampleRate, exoFmt.channelCount).also {
                primaryFormat = it
            }
        }
        return null
    }

    private fun probeIncomingFormat(trackKey: String, uri: Uri?) {
        probeJob?.cancel()
        if (uri == null) {
            probedFailed = true
            return
        }
        probeJob = scope.launch {
            val fmt = withContext(Dispatchers.IO) { readAudioTrackFormat(uri) }
            if (probedForKey != trackKey) return@launch
            if (fmt != null && fmt.sampleRate > 0 && fmt.channelCount > 0) {
                probedIncomingFormat = fmt
            } else {
                probedFailed = true
            }
        }
    }

    private fun readAudioTrackFormat(uri: Uri): AudioTrackFormat? {
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(context, uri, null)
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) {
                    val sr = if (format.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                        format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    } else 0
                    val ch = if (format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                        format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    } else 0
                    return if (sr > 0 && ch > 0) AudioTrackFormat(sr, ch) else null
                }
            }
            null
        } catch (t: Throwable) {
            Log.d(TAG, "Incoming format probe failed for $uri: ${t.message}")
            null
        } finally {
            runCatching { extractor.release() }
        }
    }

    private fun prepareOutgoingDeck(
        trackKey: String,
        currentItem: MediaItem,
        startPositionMs: Long,
        outDurationMs: Long
    ) {
        releaseOutgoingDeck()
        outgoingPreparedForKey = trackKey
        outgoingDeckReady = false
        outgoingDeckFailed = false
        outgoingPreRollStarted = false
        outgoingPreRollAnchorPosMs = -1L
        outgoingPreRollStartElapsedMs = 0L
        outgoingHotLoggedForKey = null
        outgoingDeckHot = false
        outgoingResyncCount = 0
        outgoingLastResyncElapsedMs = 0L

        val uriPath = currentItem.contentUri?.lastPathSegment.orEmpty()
        val mime = primaryExo.audioFormat?.sampleMimeType.orEmpty()
        val isOpus = uriPath.endsWith(".opus", ignoreCase = true) ||
            mime.contains("opus", ignoreCase = true)
        outgoingIsOpus = isOpus

        val dspSettings = nativeSettingsProvider()
        val nativeActive = primaryNativeProcessor.isNativeDspActive
        val rgState = replayGainStateProvider()
        val tempNative = NativeDspAudioProcessor(
            floatOutputEnabledProvider = { dspSettings.floatOutputEnabled },
            initialSoxrQuality = dspSettings.soxrQuality
        )
        val rgActive = rgState != ReplayGainState.Unspecified && rgState.mode.isOn
        val rgMode = if (rgActive) rgState.mode else ReplayGainMode.Off
        val rgPre = if (rgActive) rgState.preamp else 0f
        val rgNoTag = if (rgActive) rgState.preampWithoutGain else 0f
        tempNative.syncFromSettings(
            settings = dspSettings,
            rgMode = rgMode,
            rgPreAmp = rgPre,
            rgPreAmpWithoutTag = rgNoTag,
            trackGainDb = primaryNativeProcessor.currentTrackReplayGainDb,
            masterVolumeLinear = NativeDspRepository.volumePositionToLinear(dspSettings.masterVolumePos)
        )
        if (!nativeActive && dspSettings.dspEnabled) {
            tempNative.setDspEnabled(false)
        }
        // Mirror primary's live preamp + Track A ReplayGain exactly (prevents drift vs DataStore).
        syncOutgoingGainParity(tempNative)

        // Mirror EqualizerManager: bypass stock ReplayGainAudioProcessor when native DSP is active
        // so Track A never gets double-ReplayGain attenuation/boost on the outgoing deck.
        val tempBalance = BalanceAudioProcessor()
        val tempReplayGain = if (nativeActive) {
            ReplayGainAudioProcessor(mode = ReplayGainMode.Off, preAmpGain = 0f, preAmpGainWithoutTag = 0f)
        } else {
            ReplayGainAudioProcessor(mode = rgMode, preAmpGain = rgPre, preAmpGainWithoutTag = rgNoTag)
        }

        val deck = try {
            ExoPlayer.Builder(context)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                        .setUsage(C.USAGE_MEDIA)
                        .build(),
                    /* handleAudioFocus = */ false
                )
                .setRenderersFactory(
                    BoomingMusicRenderersFactory(context, tempNative, tempBalance, tempReplayGain)
                        .setEnableAudioFloatOutput(dspSettings.floatOutputEnabled)
                        .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)
                        .setMediaCodecSelector(AlacWorkaroundCodecSelector())
                        .setEnableDecoderFallback(true)
                )
                .setMediaSourceFactory(
                    DefaultMediaSourceFactory(
                        context,
                        DefaultExtractorsFactory().setConstantBitrateSeekingEnabled(true)
                    )
                )
                .setSkipSilenceEnabled(primaryExo.skipSilenceEnabled)
                .build()
        } catch (t: Throwable) {
            Log.w(TAG, "Secondary crossfade deck creation failed, using sequential fallback", t)
            tempNative.release()
            outgoingDeckFailed = true
            fallbackForKey = trackKey
            return
        }

        deck.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (outgoingDeck === deck && playbackState == Player.STATE_READY) {
                    outgoingDeckReady = true
                    if (!isCrossfadeActive) {
                        // Re-apply Track A gain parity after onFlush() ran during prepare/seek.
                        outgoingNativeProcessor?.let { syncOutgoingGainParity(it) }
                    }
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                if (outgoingDeck === deck) {
                    Log.w(TAG, "Secondary deck error, falling back to sequential fade: ${error.errorCodeName}")
                    outgoingDeckFailed = true
                    fallbackForKey = trackKey
                }
            }
        })

        // Lead initial seek slightly to account for prepare + decoder/Opus pre-skip latency.
        val initLeadMs = if (isOpus) PRE_ROLL_OPUS_SEEK_LEAD_MS else PRE_ROLL_SEEK_LEAD_MS
        val maxStartPos = (outDurationMs - 250L).coerceAtLeast(0L)
        val targetStartMs = (startPositionMs + initLeadMs).coerceIn(0L, maxStartPos)

        deck.volume = 0f
        deck.playWhenReady = false
        deck.setMediaItem(currentItem, targetStartMs)
        deck.prepare()
        // Immediately re-apply parity in case onFlush ran synchronously during prepare().
        syncOutgoingGainParity(tempNative)

        outgoingNativeProcessor = tempNative
        outgoingDeck = deck
    }

    private fun syncOutgoingGainParity(target: NativeDspAudioProcessor) {
        if (!primaryNativeProcessor.isNativeDspActive) return
        target.setPreampDb(primaryNativeProcessor.currentPreampDb)
        target.setReplayGainDb(primaryNativeProcessor.currentTrackReplayGainDb)
    }

    private fun maintainMutedPreRoll(
        trackKey: String,
        deck: ExoPlayer,
        primaryPosMs: Long,
        outDurationMs: Long,
        remainingMs: Long,
        effectiveMs: Int
    ) {
        if (!outgoingDeckReady) return

        // Start silent pre-roll as soon as outgoingDeck reaches STATE_READY so AudioTrack,
        // libsoxr, and the Dattorro reverb tank warm up completely muted before crossover.
        if (!outgoingPreRollStarted) {
            outgoingNativeProcessor?.let { syncOutgoingGainParity(it) }
            outgoingPreRollStarted = true
            outgoingPreRollStartElapsedMs = SystemClock.elapsedRealtime()
            outgoingPreRollAnchorPosMs = deck.currentPosition.coerceAtLeast(0L)
            deck.volume = 0f
            deck.play()
            return
        }

        // Keep deck muted throughout pre-roll.
        deck.volume = 0f
        if (deck.playbackState != Player.STATE_READY || !deck.playWhenReady || !deck.isPlaying) {
            outgoingDeckHot = false
            return
        }

        val outPosMs = deck.currentPosition.coerceAtLeast(0L)
        // After a muted re-sync seek, capture the post-seek landing position first so we verify
        // actual clock advancement even if an .opus seek snapped slightly before the target.
        if (outgoingPreRollAnchorPosMs < 0L) {
            outgoingPreRollAnchorPosMs = outPosMs
            outgoingDeckHot = false
            return
        }

        val advancing = outPosMs > outgoingPreRollAnchorPosMs
        if (!advancing) {
            outgoingDeckHot = false
            return
        }

        outgoingDeckHot = true
        val driftMs = primaryPosMs - outPosMs
        if (outgoingHotLoggedForKey != trackKey) {
            outgoingHotLoggedForKey = trackKey
            Log.d(
                DIAG_TAG,
                "pre-roll ready key=$trackKey primary=${primaryPosMs}ms out=${outPosMs}ms drift=${driftMs}ms rgDb=${primaryNativeProcessor.currentTrackReplayGainDb} preampDb=${primaryNativeProcessor.currentPreampDb} opus=$outgoingIsOpus"
            )
        }

        // If drift exceeds tolerance while still muted and enough headroom remains, re-sync once/twice.
        val now = SystemClock.elapsedRealtime()
        val hasHeadroom = remainingMs > effectiveMs.toLong() + PRE_ROLL_RESYNC_MIN_HEADROOM_MS
        val cooldownDone = now - outgoingLastResyncElapsedMs >= PRE_ROLL_RESYNC_COOLDOWN_MS
        if (abs(driftMs) > PRE_ROLL_DRIFT_RESYNC_MS &&
            hasHeadroom &&
            cooldownDone &&
            outgoingResyncCount < MAX_PRE_ROLL_RESYNCS
        ) {
            outgoingResyncCount++
            outgoingLastResyncElapsedMs = now
            val leadMs = if (outgoingIsOpus) PRE_ROLL_OPUS_SEEK_LEAD_MS else PRE_ROLL_SEEK_LEAD_MS
            val maxPos = (outDurationMs - 250L).coerceAtLeast(0L)
            val resyncTargetMs = (primaryPosMs + leadMs).coerceIn(0L, maxPos)
            outgoingPreRollAnchorPosMs = -1L
            outgoingDeckHot = false
            deck.seekTo(resyncTargetMs)
            outgoingNativeProcessor?.let { syncOutgoingGainParity(it) }
        }
    }

    private fun startDualDeckCrossfade(
        trackKey: String,
        deck: ExoPlayer,
        nextIndex: Int,
        durationMs: Int,
        outDurationMs: Long,
        curve: TransitionCurve
    ) {
        isCrossfadeActive = true
        rampJob?.cancel()
        rampJob = scope.launch {
            val crossfadeStartElapsed = SystemClock.elapsedRealtime()
            try {
                // Stage A: Ensure outgoingDeck is genuinely hot (READY + playWhenReady + advancing).
                if (!outgoingPreRollStarted) {
                    outgoingNativeProcessor?.let { syncOutgoingGainParity(it) }
                    outgoingPreRollStarted = true
                    outgoingPreRollStartElapsedMs = crossfadeStartElapsed
                    outgoingPreRollAnchorPosMs = deck.currentPosition.coerceAtLeast(0L)
                    deck.volume = 0f
                    deck.play()
                }
                val anchorPos = if (outgoingPreRollAnchorPosMs >= 0L) {
                    outgoingPreRollAnchorPosMs
                } else {
                    deck.currentPosition.coerceAtLeast(0L).also { outgoingPreRollAnchorPosMs = it }
                }
                var confirmedHot = false
                var waitedMs = 0L
                val waitStart = SystemClock.elapsedRealtime()
                while (isActive) {
                    if (outgoingDeckFailed || deck.playbackState == Player.STATE_ENDED) {
                        break
                    }
                    val isHot = deck.playbackState == Player.STATE_READY &&
                        deck.playWhenReady &&
                        deck.isPlaying &&
                        deck.currentPosition > anchorPos
                    if (isHot) {
                        outgoingDeckHot = true
                        confirmedHot = true
                        break
                    }
                    waitedMs = SystemClock.elapsedRealtime() - waitStart
                    if (waitedMs >= HANDOFF_READY_TIMEOUT_MS) break
                    delay(HANDOFF_FRAME_MS)
                }

                if (!confirmedHot || outgoingDeckFailed || deck.playbackState == Player.STATE_ENDED) {
                    val abortReason = when {
                        outgoingDeckFailed -> "deck_error"
                        deck.playbackState == Player.STATE_ENDED -> "deck_ended"
                        else -> "handoff_warmup_timeout"
                    }
                    Log.d(
                        DIAG_TAG,
                        "abort key=$trackKey reason=$abortReason waited=${waitedMs}ms state=${deck.playbackState} pos=${deck.currentPosition}ms anchor=${anchorPos}ms"
                    )
                    if (outgoingDeck === deck) {
                        releaseOutgoingDeck()
                    }
                    runSequentialAutoFallback(
                        trackKey = trackKey,
                        nextIndex = nextIndex,
                        effectiveCrossfadeMs = durationMs,
                        curve = curve
                    )
                    return@launch
                }

                // Final Track A gain parity lock right before primary switches to Track B.
                outgoingNativeProcessor?.let { syncOutgoingGainParity(it) }
                val primaryPosBefore = primaryExo.currentPosition.coerceAtLeast(0L)
                val outPosBefore = deck.currentPosition.coerceAtLeast(0L)
                val handoffDriftMs = primaryPosBefore - outPosBefore
                val preRollElapsedMs = if (outgoingPreRollStartElapsedMs > 0L) {
                    SystemClock.elapsedRealtime() - outgoingPreRollStartElapsedMs
                } else 0L
                Log.d(
                    DIAG_TAG,
                    "handoff key=$trackKey drift=${handoffDriftMs}ms preRoll=${preRollElapsedMs}ms wait=${waitedMs}ms primary=${primaryPosBefore}ms out=${outPosBefore}ms"
                )

                // Stage B: ~30 ms equal-power A->A micro-handoff while BOTH decks play Track A.
                // Combined Track A energy never dips below unity at any point.
                val handoffStart = SystemClock.elapsedRealtime()
                while (isActive) {
                    val elapsed = SystemClock.elapsedRealtime() - handoffStart
                    val t = (elapsed.toFloat() / HANDOFF_MICRO_FADE_MS.toFloat()).coerceIn(0f, 1f)
                    val (primaryGain, outGain) = TransitionMath.gainPair(t, TransitionCurve.EQUAL_POWER)
                    val liveBase = sanitizeBaseVolume(baseVolumeProvider())
                    deck.volume = (liveBase * outGain).coerceIn(0f, 1f)
                    currentRampLevel = primaryGain
                    primaryExo.volume = (liveBase * primaryGain).coerceIn(0f, 1f)
                    if (t >= 1f) break
                    delay(HANDOFF_FRAME_MS)
                }

                val baseAfterHandoff = sanitizeBaseVolume(baseVolumeProvider())
                deck.volume = baseAfterHandoff
                currentRampLevel = 0f
                primaryExo.volume = 0f

                // Stage C: Switch primary (MediaSession + Koin singleton DSP) to Track B at gain 0,
                // and hold Track A at 1.0f until Track B is actually ready & advancing (bounded timeout).
                val switchStart = SystemClock.elapsedRealtime()
                primaryExo.seekTo(nextIndex, 0L)
                if (!primaryExo.playWhenReady) {
                    primaryExo.play()
                }

                var trackBReady = false
                var trackBLatencyMs = 0L
                val deckTotalDurMs = deck.duration.let {
                    if (it == C.TIME_UNSET || it <= 0L) outDurationMs else it
                }
                while (isActive) {
                    val liveBase = sanitizeBaseVolume(baseVolumeProvider())
                    deck.volume = liveBase
                    primaryExo.volume = 0f

                    val bReadyNow = primaryExo.currentMediaItemIndex == nextIndex &&
                        primaryExo.playbackState == Player.STATE_READY &&
                        primaryExo.isPlaying &&
                        primaryExo.currentPosition > 0L
                    trackBLatencyMs = SystemClock.elapsedRealtime() - switchStart
                    if (bReadyNow) {
                        trackBReady = true
                        break
                    }
                    val deckRemMs = (deckTotalDurMs - deck.currentPosition.coerceAtLeast(0L)).coerceAtLeast(0L)
                    if (deck.playbackState == Player.STATE_ENDED ||
                        deckRemMs <= EOF_SAFETY_MARGIN_MS + MIN_REMAINING_RAMP_MS ||
                        trackBLatencyMs >= TRACK_B_READY_TIMEOUT_MS
                    ) {
                        break
                    }
                    delay(RAMP_FRAME_MS)
                }

                val deckRemAfterGateMs = (deckTotalDurMs - deck.currentPosition.coerceAtLeast(0L) - EOF_SAFETY_MARGIN_MS)
                    .coerceAtLeast(0L)
                Log.d(
                    DIAG_TAG,
                    "trackB ready key=$trackKey ready=$trackBReady latency=${trackBLatencyMs}ms deckRem=${deckRemAfterGateMs}ms"
                )

                // Stage D: Smooth A->B crossfade ramp, clamped so it finishes cleanly before Track A EOF.
                val rampMs = if (deck.playbackState == Player.STATE_ENDED || deckRemAfterGateMs <= 0L) {
                    MIN_REMAINING_RAMP_MS
                } else {
                    deckRemAfterGateMs.coerceAtMost(durationMs.toLong()).coerceAtLeast(MIN_REMAINING_RAMP_MS)
                }
                val rampStart = SystemClock.elapsedRealtime()
                while (isActive) {
                    val elapsed = SystemClock.elapsedRealtime() - rampStart
                    val t = (elapsed.toFloat() / rampMs.toFloat()).coerceIn(0f, 1f)
                    val (rawOutGain, inGain) = TransitionMath.gainPair(t, curve)
                    val outGain = if (deck.playbackState == Player.STATE_ENDED) 0f else rawOutGain
                    val liveBase = sanitizeBaseVolume(baseVolumeProvider())
                    deck.volume = (liveBase * outGain).coerceIn(0f, 1f)
                    currentRampLevel = inGain
                    primaryExo.volume = (liveBase * inGain).coerceIn(0f, 1f)
                    if (t >= 1f) break
                    delay(RAMP_FRAME_MS)
                }

                currentRampLevel = 1f
                applyPrimaryVolume()
                Log.d(
                    DIAG_TAG,
                    "complete key=$trackKey ramp=${rampMs}ms requested=${durationMs}ms curve=${curve.name} total=${SystemClock.elapsedRealtime() - crossfadeStartElapsed}ms"
                )
            } finally {
                isCrossfadeActive = false
                if (outgoingDeck === deck) {
                    releaseOutgoingDeck()
                }
                clearPreloadState()
            }
        }
    }

    private fun startSequentialAutoFallback(
        trackKey: String,
        nextIndex: Int,
        effectiveCrossfadeMs: Int,
        curve: TransitionCurve
    ) {
        isCrossfadeActive = true
        rampJob?.cancel()
        rampJob = scope.launch {
            try {
                runSequentialAutoFallback(trackKey, nextIndex, effectiveCrossfadeMs, curve)
            } finally {
                isCrossfadeActive = false
                clearPreloadState()
            }
        }
    }

    private suspend fun runSequentialAutoFallback(
        trackKey: String,
        nextIndex: Int,
        effectiveCrossfadeMs: Int,
        curve: TransitionCurve
    ) {
        val startElapsed = SystemClock.elapsedRealtime()
        val halfMs = (effectiveCrossfadeMs / 2).coerceIn(100, 1200)
        // Fade out using selected curve.
        val outStart = SystemClock.elapsedRealtime()
        while (currentCoroutineContext().isActive) {
            val elapsed = SystemClock.elapsedRealtime() - outStart
            val t = (elapsed.toFloat() / halfMs.toFloat()).coerceIn(0f, 1f)
            val (outGain, _) = TransitionMath.gainPair(t, curve)
            currentRampLevel = outGain
            applyPrimaryVolume()
            if (t >= 1f) break
            delay(RAMP_FRAME_MS)
        }

        currentRampLevel = 0f
        applyPrimaryVolume()
        primaryExo.seekTo(nextIndex, 0L)

        // Fade in using selected curve.
        val inStart = SystemClock.elapsedRealtime()
        while (currentCoroutineContext().isActive) {
            val elapsed = SystemClock.elapsedRealtime() - inStart
            val t = (elapsed.toFloat() / halfMs.toFloat()).coerceIn(0f, 1f)
            val (_, inGain) = TransitionMath.gainPair(t, curve)
            currentRampLevel = inGain
            applyPrimaryVolume()
            if (t >= 1f) break
            delay(RAMP_FRAME_MS)
        }

        currentRampLevel = 1f
        applyPrimaryVolume()
        Log.d(
            DIAG_TAG,
            "complete key=$trackKey mode=fallback half=${halfMs}ms curve=${curve.name} total=${SystemClock.elapsedRealtime() - startElapsed}ms"
        )
    }

    private fun cancelRampAndCrossfade(restoreLevel: Boolean) {
        rampJob?.cancel()
        rampJob = null
        isPausingWithFade = false
        isCrossfadeActive = false
        releaseOutgoingDeck()
        if (restoreLevel) {
            currentRampLevel = 1f
            applyPrimaryVolume()
        }
    }

    private fun clearPreloadState() {
        probeJob?.cancel()
        probeJob = null
        probedForKey = null
        probedIncomingFormat = null
        probedFailed = false
        probeLoggedForKey = null
        fallbackForKey = null
    }

    private fun releaseOutgoingDeck() {
        val deck = outgoingDeck
        val processor = outgoingNativeProcessor
        outgoingDeck = null
        outgoingNativeProcessor = null
        outgoingPreparedForKey = null
        outgoingDeckReady = false
        outgoingDeckFailed = false
        outgoingPreRollStarted = false
        outgoingPreRollAnchorPosMs = -1L
        outgoingPreRollStartElapsedMs = 0L
        outgoingHotLoggedForKey = null
        outgoingDeckHot = false
        outgoingResyncCount = 0
        outgoingLastResyncElapsedMs = 0L
        outgoingIsOpus = false
        if (deck != null) {
            runCatching {
                deck.stop()
                deck.release()
            }.onFailure {
                Log.w(TAG, "Error releasing outgoing crossfade deck", it)
            }
        }
        // Only destroy native C++ handle AFTER ExoPlayer.release() has stopped its audio thread.
        if (processor != null) {
            runCatching { processor.release() }
        }
    }

    private fun applyPrimaryVolume() {
        val safeBase = sanitizeBaseVolume(baseVolumeProvider())
        primaryExo.volume = (safeBase * currentRampLevel).coerceIn(0f, 1f)
    }

    private fun sanitizeBaseVolume(volume: Float): Float =
        if (volume.isFinite()) volume.coerceIn(0f, 1f) else 1f

    companion object {
        private const val TAG = "BoomingTransitions"
        private const val DIAG_TAG = "LeviCrossfade"
        private const val RAMP_FRAME_MS = 16L
        private const val HANDOFF_FRAME_MS = 10L
        private const val PRELOAD_LEAD_MS = 2500L
        private const val PRE_ROLL_SEEK_LEAD_MS = 120L
        private const val PRE_ROLL_OPUS_SEEK_LEAD_MS = 180L
        private const val PRE_ROLL_DRIFT_RESYNC_MS = 40L
        private const val PRE_ROLL_RESYNC_COOLDOWN_MS = 350L
        private const val PRE_ROLL_RESYNC_MIN_HEADROOM_MS = 350L
        private const val MAX_PRE_ROLL_RESYNCS = 2
        private const val HANDOFF_READY_TIMEOUT_MS = 400L
        private const val HANDOFF_MICRO_FADE_MS = 30L
        private const val TRACK_B_READY_TIMEOUT_MS = 450L
        private const val MIN_REMAINING_RAMP_MS = 120L
        private const val EOF_SAFETY_MARGIN_MS = 60L
        private const val TRIGGER_NEAR_WINDOW_MS = 350L
        private const val MONITOR_FAR_POLL_MS = 400L
        private const val MONITOR_IDLE_POLL_MS = 160L
        private const val MONITOR_NEAR_POLL_MS = 50L
        private const val MONITOR_PRE_ROLL_POLL_MS = 25L
        private const val MONITOR_TRIGGER_NEAR_POLL_MS = 16L
    }
}
