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

import android.net.Uri
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Timeline
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import com.mardous.booming.data.local.ReplayGainTagExtractor
import com.mardous.booming.data.model.replaygain.ReplayGain
import com.mardous.booming.data.model.replaygain.ReplayGainMode
import com.mardous.booming.playback.contentUri
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.log10
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Phase 4b/5 Media3 AudioProcessor backed by libnative-audio.so (static libsoxr + full DSP chain).
 *
 * - Converts incoming mono/stereo PCM (16/24/32-bit integer or Float32) to interleaved Float32.
 * - Crosses JNI once per chunk using pre-allocated native-order direct ByteBuffers.
 * - Automatically bypasses libsoxr when input sample rate is already 48000 Hz.
 * - Outputs PCM_FLOAT only when float output is enabled, otherwise clamped PCM_16BIT.
 * - Default state: DSP enabled, Concrete Lounge reverb enabled (wetHpfHz = 180.0).
 * - Zero-dependency leaf singleton in Koin; all settings pushed one-way.
 */
@OptIn(UnstableApi::class)
class NativeDspAudioProcessor(
    private val floatOutputEnabledProvider: () -> Boolean = { false },
    initialSoxrQuality: Int = QUALITY_HQ
) : BaseAudioProcessor() {

    private var nativeHandle: Long = 0L
    private var soxrQuality: Int = initialSoxrQuality

    @Volatile
    private var dspEnabled: Boolean = true

    @Volatile
    private var reverbPreset: Int = PRESET_CONCRETE_LOUNGE

    @Volatile
    private var reverbEnabled: Boolean = true

    @Volatile
    private var floatOutputOverride: Boolean? = null

    private val replayGainDbBits = AtomicInteger(0f.toRawBits())
    private val preampDbBits = AtomicInteger(0f.toRawBits())

    @Volatile
    private var replayGainMode: ReplayGainMode = ReplayGainMode.Off

    @Volatile
    private var rgPreAmpGain: Float = 0f

    @Volatile
    private var rgPreAmpGainWithoutTag: Float = 0f

    private val period = Timeline.Period()
    private val window = Timeline.Window()
    private val currentUriRef = AtomicReference<Uri?>(null)
    private val currentTrackReplayGainRef = AtomicReference<ReplayGain?>(null)

    @Volatile
    private var lastLoggedReplayGainDb: Float = Float.NaN

    @Volatile
    private var pendingReverbFlush: Boolean = false

    @Volatile
    private var loggedOutFramesClamp: Boolean = false

    val currentTrackReplayGainDb: Float
        get() = Float.fromBits(replayGainDbBits.get())

    val currentPreampDb: Float
        get() = Float.fromBits(preampDbBits.get())

    val currentTotalReplayGainDb: Float
        get() = currentTrackReplayGainDb + currentPreampDb

    private var inDirectBuffer: ByteBuffer = EMPTY_DIRECT_BUFFER
    private var outDirectBuffer: ByteBuffer = EMPTY_DIRECT_BUFFER
    private var inCapFrames: Int = 0
    private var outCapFrames: Int = 0

    private var configuredOutputEncoding: Int = C.ENCODING_INVALID
    private var configuredInputBytesPerFrame: Int = 0
    private var configuredChannels: Int = 0
    private var soxrBypassed: Boolean = true

    val isNativeDspActive: Boolean
        get() = nativeHandle != 0L && dspEnabled

    init {
        if (nativeLibraryLoaded) {
            nativeHandle = nativeCreate()
        }
    }

    fun setSoxrQuality(quality: Int) {
        soxrQuality = if (quality == QUALITY_VHQ) QUALITY_VHQ else QUALITY_HQ
        if (nativeHandle != 0L) {
            nativeSetQuality(nativeHandle, soxrQuality)
        }
    }

    fun setDspEnabled(enabled: Boolean) {
        dspEnabled = enabled
        if (nativeHandle != 0L) {
            nativeSetDspEnabled(nativeHandle, enabled)
        }
    }

    fun setReverbPreset(preset: Int) {
        val clamped = preset.coerceIn(PRESET_CONCRETE_LOUNGE, PRESET_MAX_SEPARATION)
        reverbPreset = clamped
        if (nativeHandle != 0L) {
            nativeSetReverbPreset(nativeHandle, clamped)
        }
    }

    fun setReverbEnabled(enabled: Boolean) {
        reverbEnabled = enabled
        if (nativeHandle != 0L) {
            nativeSetReverbEnabled(nativeHandle, enabled)
        }
    }

    fun setReverbParams(
        damp: Double,
        filter: Double,
        fade: Double,
        preDelay: Double,
        preDelayMix: Double,
        size: Double,
        mix: Double,
        wetHpfHz: Double,
        enabled: Boolean = reverbEnabled
    ) {
        reverbEnabled = enabled
        if (nativeHandle != 0L) {
            nativeSetReverbParams(
                nativeHandle,
                damp,
                filter,
                fade,
                preDelay,
                preDelayMix,
                size,
                mix,
                wetHpfHz,
                enabled
            )
        }
    }

    fun setReplayGainDb(gainDb: Float) {
        val safeDb = if (gainDb.isFinite()) gainDb else 0f
        val prevDb = Float.fromBits(replayGainDbBits.getAndSet(safeDb.toRawBits()))
        pushStage1PreampGain()
        if (abs(safeDb - prevDb) > 1.0e-4f || lastLoggedReplayGainDb.isNaN()) {
            if (lastLoggedReplayGainDb.isNaN() || abs(safeDb - lastLoggedReplayGainDb) > 0.01f) {
                lastLoggedReplayGainDb = safeDb
                Log.i(
                    TAG,
                    "trackReplayGainDb=$safeDb preampDb=$currentPreampDb uri=${currentUriRef.get()}"
                )
            }
        }
    }

    fun setPreampDb(gainDb: Float) {
        val safeDb = if (gainDb.isFinite()) gainDb else 0f
        preampDbBits.set(safeDb.toRawBits())
        pushStage1PreampGain()
    }

    /**
     * Lock-free transition reset so a stale track gain cannot boost the new track.
     * For IEM safety (120 dB/Vrms), while ReplayGain is ON we hold non-positive headroom
     * (`min(currentTrackReplayGainDb, 0f)`) until the new track's tag finishes loading.
     */
    fun clearTrackReplayGain() {
        currentTrackReplayGainRef.set(null)
        val safePendingDb = if (replayGainMode.isOn) {
            min(currentTrackReplayGainDb, 0f)
        } else {
            0f
        }
        setReplayGainDb(safePendingDb)
    }

    fun configureReplayGain(
        mode: ReplayGainMode,
        preAmpGain: Float,
        preAmpGainWithoutTag: Float
    ) {
        replayGainMode = mode
        rgPreAmpGain = if (preAmpGain.isFinite()) preAmpGain else 0f
        rgPreAmpGainWithoutTag = if (preAmpGainWithoutTag.isFinite()) preAmpGainWithoutTag else 0f
        setReplayGainDb(computeEffectiveReplayGainDb(currentTrackReplayGainRef.get()))
    }

    /** Ignored once the pipeline moved past [uri], so a late read cannot scale the wrong track. */
    fun submitGain(uri: Uri, replayGain: ReplayGain) {
        val expectedUri = currentUriRef.get()
        if (expectedUri == null || expectedUri == uri) {
            currentTrackReplayGainRef.set(replayGain)
            setReplayGainDb(computeEffectiveReplayGainDb(replayGain))
        }
    }

    fun setStereoWidth(width: Float) {
        val clamped = if (width.isFinite()) width.coerceIn(-0.9f, 0.9f) else 0f
        if (nativeHandle != 0L) {
            nativeSetStereoWidth(nativeHandle, clamped)
        }
    }

    fun setBalance(balance: Float) {
        val clamped = if (balance.isFinite()) balance.coerceIn(-1.0f, 1.0f) else 0f
        if (nativeHandle != 0L) {
            nativeSetBalance(nativeHandle, clamped)
        }
    }

    fun setMasterVolume(volume: Float) {
        val clamped = if (volume.isFinite()) volume.coerceIn(0.0f, 1.0f) else 1f
        if (nativeHandle != 0L) {
            nativeSetMasterVolume(nativeHandle, clamped)
        }
    }

    fun setToneAndPeq(
        eqEnabled: Boolean,
        toneEnabled: Boolean,
        eqPreampDb: Double,
        bassDb: Double,
        trebleDb: Double,
        freqs: DoubleArray? = null,
        gains: DoubleArray? = null,
        qs: DoubleArray? = null,
        types: IntArray? = null,
        routings: IntArray? = null,
        enableds: BooleanArray? = null
    ) {
        if (nativeHandle != 0L) {
            nativeSetToneAndPeq(
                nativeHandle,
                eqEnabled,
                toneEnabled,
                eqPreampDb,
                bassDb,
                trebleDb,
                freqs,
                gains,
                qs,
                types,
                routings,
                enableds
            )
        }
    }

    fun setIso226Config(
        enabled: Boolean,
        useManualSpl: Boolean = false,
        manualSpl: Double = 78.0,
        referencePhon: Double = 83.0,
        strengthPercent: Double = 100.0,
        compensationMode: Int = 0,
        bassEnabled: Boolean = true,
        bassScalePercent: Double = 100.0,
        trebleEnabled: Boolean = true,
        trebleScalePercent: Double = 100.0,
        maxBoostDb: Double = 12.0,
        maxCutDb: Double = -6.0,
        autoHeadroom: Boolean = true,
        smoothingMs: Double = 40.0,
        appVolDb: Double = 0.0,
        sysVolDb: Double = 0.0,
        sysVolAvailable: Boolean = false,
        rgDeltaDb: Double = 0.0
    ) {
        if (nativeHandle != 0L) {
            nativeSetIso226Config(
                nativeHandle,
                enabled,
                useManualSpl,
                manualSpl,
                referencePhon,
                strengthPercent,
                compensationMode,
                bassEnabled,
                bassScalePercent,
                trebleEnabled,
                trebleScalePercent,
                maxBoostDb,
                maxCutDb,
                autoHeadroom,
                smoothingMs,
                appVolDb,
                sysVolDb,
                sysVolAvailable,
                rgDeltaDb
            )
        }
    }

    /** Defaults to false (clamped PCM_16BIT output) until explicitly enabled. */
    fun setFloatOutputEnabled(enabled: Boolean) {
        floatOutputOverride = enabled
    }

    /** Populates [outArray] with [0] = Pearson correlation, [1] = Side/Mid dB, [2] = Stage 11 Limiter GR dB (reset-on-read). */
    fun getTelemetry(outArray: FloatArray): Boolean {
        if (nativeHandle == 0L || outArray.size < 2) {
            return false
        }
        return nativeGetTelemetry(nativeHandle, outArray)
    }

    /** Flags a reverb/DSP tank flush to execute safely on the audio thread during the next [onFlush]. */
    fun requestReverbFlush() {
        pendingReverbFlush = true
    }

    /**
     * Copies current DSP tuning + ReplayGain state onto this independent processor instance
     * (used only by the lazy outgoing crossfade deck so the Koin singleton stays untouched).
     */
    fun syncFromSettings(
        settings: NativeDspSettings,
        rgMode: ReplayGainMode,
        rgPreAmp: Float,
        rgPreAmpWithoutTag: Float,
        trackGainDb: Float,
        masterVolumeLinear: Float
    ) {
        setDspEnabled(settings.dspEnabled)
        setSoxrQuality(settings.soxrQuality)
        setFloatOutputEnabled(settings.floatOutputEnabled)
        setReverbParams(
            damp = settings.reverbDamp.toDouble(),
            filter = settings.reverbFilter.toDouble(),
            fade = settings.reverbFade.toDouble(),
            preDelay = settings.reverbPreDelay.toDouble(),
            preDelayMix = settings.reverbPreDelayMix.toDouble(),
            size = settings.reverbSize.toDouble(),
            mix = settings.reverbMix.toDouble(),
            wetHpfHz = settings.reverbWetHpfHz.toDouble(),
            enabled = settings.reverbEnabled
        )
        setStereoWidth(settings.stereoWidth)
        setBalance(settings.balance)
        setPreampDb(settings.preampDb)
        setMasterVolume(masterVolumeLinear)
        setIso226Config(
            enabled = settings.iso226Enabled,
            useManualSpl = settings.iso226UseManualSpl,
            manualSpl = settings.iso226ManualSpl.toDouble(),
            referencePhon = settings.iso226ReferencePhon.toDouble(),
            compensationMode = settings.iso226Mode.nativeId,
            autoHeadroom = settings.iso226AutoHeadroom
        )
        val bands = settings.peqBands
        if (bands.isEmpty()) {
            setToneAndPeq(
                eqEnabled = settings.eqEnabled,
                toneEnabled = settings.toneEnabled,
                eqPreampDb = settings.eqPreampDb.toDouble(),
                bassDb = settings.bassDb.toDouble(),
                trebleDb = settings.trebleDb.toDouble()
            )
        } else {
            setToneAndPeq(
                eqEnabled = settings.eqEnabled,
                toneEnabled = settings.toneEnabled,
                eqPreampDb = settings.eqPreampDb.toDouble(),
                bassDb = settings.bassDb.toDouble(),
                trebleDb = settings.trebleDb.toDouble(),
                freqs = DoubleArray(bands.size) { bands[it].freqHz.toDouble() },
                gains = DoubleArray(bands.size) { bands[it].gainDb.toDouble() },
                qs = DoubleArray(bands.size) { bands[it].q.toDouble() },
                types = IntArray(bands.size) { bands[it].typeId },
                routings = IntArray(bands.size) { bands[it].routingId },
                enableds = BooleanArray(bands.size) { bands[it].enabled }
            )
        }
        replayGainMode = rgMode
        rgPreAmpGain = if (rgPreAmp.isFinite()) rgPreAmp else 0f
        rgPreAmpGainWithoutTag = if (rgPreAmpWithoutTag.isFinite()) rgPreAmpWithoutTag else 0f
        setReplayGainDb(trackGainDb)
    }

    fun release() {
        if (nativeHandle != 0L) {
            nativeDestroy(nativeHandle)
            nativeHandle = 0L
        }
    }

    override fun onConfigure(
        inputAudioFormat: AudioProcessor.AudioFormat
    ): AudioProcessor.AudioFormat {
        if (nativeHandle == 0L) {
            return AudioProcessor.AudioFormat.NOT_SET
        }

        val channels = inputAudioFormat.channelCount
        val inRate = inputAudioFormat.sampleRate
        val inEncoding = inputAudioFormat.encoding

        if (channels !in 1..2 || inRate <= 0 || !isSupportedInputEncoding(inEncoding)) {
            return AudioProcessor.AudioFormat.NOT_SET
        }

        val useFloat = floatOutputOverride ?: floatOutputEnabledProvider()
        val outEncoding = if (useFloat) {
            C.ENCODING_PCM_FLOAT
        } else {
            C.ENCODING_PCM_16BIT
        }

        val configured = nativeConfigure(nativeHandle, inRate, channels, soxrQuality)
        if (!configured) {
            Log.w(TAG, "nativeConfigure failed: inRate=$inRate ch=$channels enc=$inEncoding")
            return AudioProcessor.AudioFormat.NOT_SET
        }

        ensureDirectBuffers(inRate, channels)

        configuredChannels = channels
        configuredInputBytesPerFrame = inputAudioFormat.bytesPerFrame
        configuredOutputEncoding = outEncoding
        soxrBypassed = (inRate == TARGET_SAMPLE_RATE)

        Log.i(
            TAG,
            "onConfigure: inputSampleRate=$inRate inputChannels=$channels inputEncoding=$inEncoding " +
                "outputEncoding=$outEncoding soxrBypassed=$soxrBypassed dspEnabled=$dspEnabled " +
                "reverbPreset=$reverbPreset replayGainDb=$currentTrackReplayGainDb"
        )

        return AudioProcessor.AudioFormat(TARGET_SAMPLE_RATE, channels, outEncoding)
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remainingBytes = inputBuffer.remaining()
        if (remainingBytes == 0) return

        val handle = nativeHandle
        val channels = configuredChannels
        val bytesPerFrame = configuredInputBytesPerFrame
        if (handle == 0L || channels <= 0 || bytesPerFrame <= 0) {
            val out = replaceOutputBuffer(remainingBytes)
            out.put(inputBuffer)
            out.flip()
            return
        }

        val inEncoding = inputAudioFormat.encoding
        val totalInFrames = remainingBytes / bytesPerFrame
        if (totalInFrames <= 0) return

        val outBytesPerSample = if (configuredOutputEncoding == C.ENCODING_PCM_FLOAT) 4 else 2
        val outBytesPerFrame = outBytesPerSample * channels

        // Worst-case output estimate for this input buffer.
        val ratio = TARGET_SAMPLE_RATE.toDouble() / inputAudioFormat.sampleRate.toDouble()
        val estimatedOutFrames = ceil(totalInFrames * ratio).toInt() + 256
        var outputBuffer = replaceOutputBuffer(estimatedOutFrames * outBytesPerFrame)

        var framesLeft = totalInFrames
        while (framesLeft > 0) {
            val chunkInFrames = min(framesLeft, inCapFrames)
            inDirectBuffer.clear()
            convertInputToFloat32(inputBuffer, inDirectBuffer, inEncoding, chunkInFrames * channels)
            inDirectBuffer.flip()

            outDirectBuffer.clear()
            val outFrames = nativeProcess(
                handle,
                inDirectBuffer,
                chunkInFrames,
                outDirectBuffer,
                outCapFrames
            )
            if (outFrames > outCapFrames && !loggedOutFramesClamp) {
                loggedOutFramesClamp = true
                Log.w(
                    TAG,
                    "queueInput: clamping outFrames=$outFrames to outCapFrames=$outCapFrames"
                )
            }
            val safeOutFrames = outFrames.coerceIn(0, outCapFrames)
            if (safeOutFrames > 0) {
                val neededBytes = safeOutFrames * outBytesPerFrame
                if (outputBuffer.remaining() < neededBytes) {
                    outputBuffer = growOutputBuffer(outputBuffer, neededBytes)
                }
                val sampleCount = safeOutFrames * channels
                outDirectBuffer.position(0)
                outDirectBuffer.limit(sampleCount * 4)
                writeOutputFromFloat32(
                    outDirectBuffer,
                    outputBuffer,
                    configuredOutputEncoding,
                    sampleCount
                )
            }
            framesLeft -= chunkInFrames
        }

        outputBuffer.flip()
    }

    override fun onQueueEndOfStream() {
        val handle = nativeHandle
        val channels = configuredChannels
        if (handle == 0L || channels <= 0 || soxrBypassed) return

        val outBytesPerSample = if (configuredOutputEncoding == C.ENCODING_PCM_FLOAT) 4 else 2
        val outBytesPerFrame = outBytesPerSample * channels

        var totalDrained = 0
        var outputBuffer: ByteBuffer? = null
        while (true) {
            outDirectBuffer.clear()
            val drainedFrames = nativeDrain(handle, outDirectBuffer, outCapFrames)
            if (drainedFrames <= 0) break
            if (drainedFrames > outCapFrames && !loggedOutFramesClamp) {
                loggedOutFramesClamp = true
                Log.w(
                    TAG,
                    "onQueueEndOfStream: clamping drainedFrames=$drainedFrames to outCapFrames=$outCapFrames"
                )
            }
            val safeDrainedFrames = drainedFrames.coerceIn(0, outCapFrames)
            if (safeDrainedFrames == 0) continue

            val neededBytes = safeDrainedFrames * outBytesPerFrame
            var target = outputBuffer ?: replaceOutputBuffer(maxOf(outCapFrames * outBytesPerFrame, neededBytes)).also {
                outputBuffer = it
            }
            if (target.remaining() < neededBytes) {
                target = growOutputBuffer(target, neededBytes)
                outputBuffer = target
            }
            val sampleCount = safeDrainedFrames * channels
            outDirectBuffer.position(0)
            outDirectBuffer.limit(sampleCount * 4)
            writeOutputFromFloat32(
                outDirectBuffer,
                target,
                configuredOutputEncoding,
                sampleCount
            )
            totalDrained += safeDrainedFrames
        }
        if (totalDrained > 0) {
            outputBuffer?.flip()
        }
    }

    /**
     * Safely expands the BaseAudioProcessor-owned output buffer while preserving already-written
     * bytes. Copying through a ByteArray avoids any self-copy IllegalArgumentException if
     * BaseAudioProcessor reuses the same ByteBuffer instance.
     */
    private fun growOutputBuffer(current: ByteBuffer, neededBytes: Int): ByteBuffer {
        val prevBytes = ByteArray(current.position())
        current.flip()
        current.get(prevBytes)
        val doubledCap = current.capacity().toLong().times(2L)
            .coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val grown = replaceOutputBuffer(maxOf(prevBytes.size + neededBytes, doubledCap))
        grown.put(prevBytes)
        return grown
    }

    override fun onFlush(streamMetadata: AudioProcessor.StreamMetadata) {
        val uri = streamMetadata.resolveMediaUri()
        val prevUri = currentUriRef.getAndSet(uri)
        if (uri != null) {
            // Cache-only lookup; never perform disk I/O on the audio thread.
            val cached = ReplayGainTagExtractor.peek(uri)
            if (cached != null) {
                currentTrackReplayGainRef.set(cached)
                setReplayGainDb(computeEffectiveReplayGainDb(cached))
            } else if (uri == prevUri && currentTrackReplayGainRef.get() != null) {
                // Same track (seek / bypass toggle) after a memory trim: retain existing gain
                // so negative ReplayGain attenuation is never dropped into a loud jump.
                setReplayGainDb(computeEffectiveReplayGainDb(currentTrackReplayGainRef.get()))
            } else {
                // Uncached new track: never allow an unattenuated boost before its tag loads.
                currentTrackReplayGainRef.set(null)
                val safePendingDb = if (replayGainMode.isOn) {
                    min(currentTrackReplayGainDb, 0f)
                } else {
                    0f
                }
                setReplayGainDb(safePendingDb)
            }
        } else {
            currentTrackReplayGainRef.set(null)
            setReplayGainDb(0f)
        }
        if (nativeHandle != 0L) {
            if (pendingReverbFlush) {
                pendingReverbFlush = false
                Log.i(TAG, "onFlush: flushing reverb/DSP tank on audio thread")
            }
            nativeFlush(nativeHandle)
        }
    }

    override fun onReset() {
        if (nativeHandle != 0L) {
            if (pendingReverbFlush) {
                pendingReverbFlush = false
                Log.i(TAG, "onFlush: flushing reverb/DSP tank on audio thread")
            }
            nativeFlush(nativeHandle)
        }
        configuredOutputEncoding = C.ENCODING_INVALID
        configuredInputBytesPerFrame = 0
        configuredChannels = 0
    }

    private fun pushStage1PreampGain() {
        if (nativeHandle == 0L) return
        val totalDb = currentTrackReplayGainDb + currentPreampDb
        val linear = 10.0.pow(totalDb / 20.0).toFloat()
        nativeSetPreampGain(nativeHandle, if (linear.isFinite() && linear >= 0f) linear else 1f)
    }

    private fun computeEffectiveReplayGainDb(rg: ReplayGain?): Float {
        if (rg == null) return 0f
        var adjustDB: Float
        var peak: Float
        when (replayGainMode) {
            ReplayGainMode.Album -> {
                adjustDB = if (rg.albumGain != 0f) rg.albumGain else rg.trackGain
                peak = if (rg.albumPeak != 1f) rg.albumPeak else rg.trackPeak
            }

            ReplayGainMode.Track -> {
                adjustDB = if (rg.trackGain != 0f) rg.trackGain else rg.albumGain
                peak = if (rg.trackPeak != 1f) rg.trackPeak else rg.albumPeak
            }

            ReplayGainMode.Off -> return 0f
        }

        if (adjustDB == 0f) {
            adjustDB = rgPreAmpGainWithoutTag
        } else {
            adjustDB += rgPreAmpGain
            if (peak in 0f..1f && peak > 0f) {
                val peakDB = -20f * log10(peak.toDouble()).toFloat()
                adjustDB = min(adjustDB, peakDB)
            }
        }
        return if (adjustDB.isFinite()) adjustDB else 0f
    }

    private fun AudioProcessor.StreamMetadata.resolveMediaUri(): Uri? {
        val periodUid = periodUid ?: return null
        if (timeline.isEmpty) return null
        val windowIndex = timeline.getPeriodByUid(periodUid, period).windowIndex
        return timeline.getWindow(windowIndex, window).mediaItem.contentUri
    }

    private fun ensureDirectBuffers(inputSampleRate: Int, channels: Int) {
        val desiredInFrames = DEFAULT_IN_CAP_FRAMES
        val ratio = TARGET_SAMPLE_RATE.toDouble() / inputSampleRate.toDouble()
        val desiredOutFrames = ceil(desiredInFrames * ratio).toInt() + 256

        val neededInBytes = desiredInFrames * channels * 4
        val neededOutBytes = desiredOutFrames * channels * 4

        if (inDirectBuffer.capacity() < neededInBytes) {
            inDirectBuffer = ByteBuffer.allocateDirect(neededInBytes).order(ByteOrder.nativeOrder())
        }
        if (outDirectBuffer.capacity() < neededOutBytes) {
            outDirectBuffer = ByteBuffer.allocateDirect(neededOutBytes).order(ByteOrder.nativeOrder())
        }
        inCapFrames = inDirectBuffer.capacity() / (channels * 4)
        outCapFrames = outDirectBuffer.capacity() / (channels * 4)
    }

    private fun isSupportedInputEncoding(encoding: Int): Boolean {
        return encoding == C.ENCODING_PCM_16BIT ||
            encoding == C.ENCODING_PCM_24BIT ||
            encoding == C.ENCODING_PCM_32BIT ||
            encoding == C.ENCODING_PCM_FLOAT
    }

    private fun convertInputToFloat32(
        src: ByteBuffer,
        dst: ByteBuffer,
        encoding: Int,
        sampleCount: Int
    ) {
        when (encoding) {
            C.ENCODING_PCM_FLOAT -> {
                for (i in 0 until sampleCount) {
                    dst.putFloat(src.getFloat())
                }
            }

            C.ENCODING_PCM_16BIT -> {
                val prevOrder = src.order()
                if (prevOrder != ByteOrder.LITTLE_ENDIAN) {
                    src.order(ByteOrder.LITTLE_ENDIAN)
                }
                try {
                    for (i in 0 until sampleCount) {
                        dst.putFloat(src.getShort() / 32768.0f)
                    }
                } finally {
                    if (prevOrder != ByteOrder.LITTLE_ENDIAN) {
                        src.order(prevOrder)
                    }
                }
            }

            C.ENCODING_PCM_24BIT -> {
                for (i in 0 until sampleCount) {
                    val b0 = src.get().toInt() and 0xFF
                    val b1 = src.get().toInt() and 0xFF
                    val b2 = src.get().toInt() and 0xFF
                    var raw = b0 or (b1 shl 8) or (b2 shl 16)
                    if ((raw and 0x800000) != 0) raw = raw or -0x1000000
                    dst.putFloat(raw / 8388608.0f)
                }
            }

            C.ENCODING_PCM_32BIT -> {
                for (i in 0 until sampleCount) {
                    val b0 = src.get().toInt() and 0xFF
                    val b1 = src.get().toInt() and 0xFF
                    val b2 = src.get().toInt() and 0xFF
                    val b3 = src.get().toInt() and 0xFF
                    val raw = b0 or (b1 shl 8) or (b2 shl 16) or (b3 shl 24)
                    dst.putFloat((raw.toDouble() / 2147483648.0).toFloat())
                }
            }
        }
    }

    private fun writeOutputFromFloat32(
        src: ByteBuffer,
        dst: ByteBuffer,
        outEncoding: Int,
        sampleCount: Int
    ) {
        src.position(0)
        src.limit(sampleCount * 4)
        if (outEncoding == C.ENCODING_PCM_FLOAT) {
            dst.put(src)
        } else {
            val prevOrder = dst.order()
            if (prevOrder != ByteOrder.LITTLE_ENDIAN) {
                dst.order(ByteOrder.LITTLE_ENDIAN)
            }
            try {
                for (i in 0 until sampleCount) {
                    val sample = src.getFloat().coerceIn(-1.0f, 1.0f)
                    val v = (sample * 32768.0f).roundToInt()
                        .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                    dst.putShort(v.toShort())
                }
            } finally {
                if (prevOrder != ByteOrder.LITTLE_ENDIAN) {
                    dst.order(prevOrder)
                }
            }
        }
    }

    private external fun nativeCreate(): Long
    private external fun nativeDestroy(handle: Long)
    private external fun nativeConfigure(
        handle: Long,
        sampleRate: Int,
        channels: Int,
        soxrQuality: Int
    ): Boolean

    private external fun nativeProcess(
        handle: Long,
        inDirectBuf: ByteBuffer,
        inFrames: Int,
        outDirectBuf: ByteBuffer,
        outCapFrames: Int
    ): Int

    private external fun nativeDrain(
        handle: Long,
        outDirectBuf: ByteBuffer,
        outCapFrames: Int
    ): Int

    private external fun nativeFlush(handle: Long)
    private external fun nativeSetQuality(handle: Long, quality: Int)
    private external fun nativeSetDspEnabled(handle: Long, enabled: Boolean)
    private external fun nativeSetReverbPreset(handle: Long, preset: Int)
    private external fun nativeSetReverbEnabled(handle: Long, enabled: Boolean)
    private external fun nativeSetReverbParams(
        handle: Long,
        damp: Double,
        filter: Double,
        fade: Double,
        preDelay: Double,
        preDelayMix: Double,
        size: Double,
        mix: Double,
        wetHpfHz: Double,
        enabled: Boolean
    )

    private external fun nativeSetPreampGain(handle: Long, linearGain: Float)
    private external fun nativeSetStereoWidth(handle: Long, width: Float)
    private external fun nativeSetBalance(handle: Long, balance: Float)
    private external fun nativeSetMasterVolume(handle: Long, volume: Float)
    private external fun nativeSetToneAndPeq(
        handle: Long,
        eqEnabled: Boolean,
        toneEnabled: Boolean,
        eqPreampDb: Double,
        bassDb: Double,
        trebleDb: Double,
        freqs: DoubleArray?,
        gains: DoubleArray?,
        qs: DoubleArray?,
        types: IntArray?,
        routings: IntArray?,
        enableds: BooleanArray?
    )

    private external fun nativeSetIso226Config(
        handle: Long,
        enabled: Boolean,
        useManualSpl: Boolean,
        manualSpl: Double,
        referencePhon: Double,
        strengthPercent: Double,
        compensationMode: Int,
        bassEnabled: Boolean,
        bassScalePercent: Double,
        trebleEnabled: Boolean,
        trebleScalePercent: Double,
        maxBoostDb: Double,
        maxCutDb: Double,
        autoHeadroom: Boolean,
        smoothingMs: Double,
        appVolDb: Double,
        sysVolDb: Double,
        sysVolAvailable: Boolean,
        rgDeltaDb: Double
    )

    private external fun nativeGetTelemetry(handle: Long, outArray: FloatArray): Boolean

    companion object {
        private const val TAG = "BoomingDSP"
        const val TARGET_SAMPLE_RATE = 48000
        const val QUALITY_HQ = 0
        const val QUALITY_VHQ = 1

        const val PRESET_CONCRETE_LOUNGE = 0
        const val PRESET_DAILY_DEPTH = 1
        const val PRESET_MAX_SEPARATION = 2

        private const val DEFAULT_IN_CAP_FRAMES = 8192
        private val EMPTY_DIRECT_BUFFER: ByteBuffer =
            ByteBuffer.allocateDirect(0).order(ByteOrder.nativeOrder())

        private val nativeLibraryLoaded: Boolean = try {
            System.loadLibrary("native-audio")
            true
        } catch (t: UnsatisfiedLinkError) {
            Log.e(TAG, "Failed to load libnative-audio.so", t)
            false
        }
    }
}
