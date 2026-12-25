#include "native_audio_engine.h"

#include <soxr.h>

#include <algorithm>
#include <cmath>
#include <cstring>

namespace booming {

NativeAudioEngine::NativeAudioEngine() noexcept {
    // Phase 4b default: Concrete Lounge enabled.
    currentReverbParams_ = dsp::ReverbParameters::concreteLounge();
    reverbPreset_.store(0, std::memory_order_relaxed);
    reverbState_.update(currentReverbParams_, true);
}

NativeAudioEngine::~NativeAudioEngine() noexcept {
    destroySoxr();
}

void NativeAudioEngine::destroySoxr() noexcept {
    if (soxr_ != nullptr) {
        soxr_delete(soxr_);
        soxr_ = nullptr;
    }
}

bool NativeAudioEngine::configure(
    int inputSampleRate,
    int channelCount,
    int soxrQuality,
    int maxInputFrames
) {
    if (inputSampleRate <= 0 || channelCount < 1 || channelCount > 2) {
        destroySoxr();
        inputSampleRate_ = 0;
        channelCount_ = 0;
        return false;
    }

    const int targetRate = targetSampleRate_.load(std::memory_order_relaxed);
    const int clampedQuality = (soxrQuality == kQualityVHQ) ? kQualityVHQ : kQualityHQ;
    const int safeMaxInFrames = std::max(512, maxInputFrames);
    const double ratio = static_cast<double>(targetRate) / static_cast<double>(inputSampleRate);
    const int safeMaxOutFrames = static_cast<int>(std::ceil(safeMaxInFrames * ratio)) + 256;

    // Pre-allocate all scratch buffers strictly inside configure() (never in process()).
    inScratch_.assign(static_cast<std::size_t>(safeMaxInFrames) * static_cast<std::size_t>(channelCount), 0.0f);
    outScratch_.assign(static_cast<std::size_t>(safeMaxOutFrames) * static_cast<std::size_t>(channelCount), 0.0f);
    workL_.assign(static_cast<std::size_t>(safeMaxOutFrames), 0.0f);
    workR_.assign(static_cast<std::size_t>(safeMaxOutFrames), 0.0f);

    // Prepare DSP kernels at fixed 48 kHz (output rate after libsoxr).
    const double dspRate = static_cast<double>(targetRate);
    peq_.prepare(dspRate, safeMaxOutFrames);
    iso226_.prepare(dspRate, safeMaxOutFrames);
    stereoWidth_.prepare(dspRate, safeMaxOutFrames);
    reverb_.prepare(dspRate, safeMaxOutFrames, dspRate);

    {
        std::lock_guard<std::mutex> lock(stateWriterMutex_);
        iso226State_.recomputeForSampleRate(dspRate);
    }

    peq_.snapToState(peqState_);
    iso226_.snapToState(iso226State_);
    {
        const auto revSnap = reverbState_.loadTargets();
        reverb_.snapToTargets(revSnap.parameters, revSnap.enabled, revSnap.flushCounter);
    }
    {
        float preamp = 1.0f, mid = 1.0f, side = 1.0f, vol = 1.0f, bal = 0.0f;
        stereoWidthState_.loadTargets(preamp, mid, side, vol, bal);
        stereoWidth_.snapToTargets(preamp, mid, side, vol, bal);
    }

    inputSampleRate_ = inputSampleRate;
    channelCount_ = channelCount;
    configuredQuality_ = clampedQuality;
    soxrQuality_.store(clampedQuality, std::memory_order_relaxed);
    totalInputFrames_ = 0;
    totalOutputFrames_ = 0;

    destroySoxr();

    // Automatically bypass libsoxr when input rate already matches target (48 kHz .opus = zero CPU cost).
    if (inputSampleRate_ == targetRate) {
        return true;
    }

    const unsigned long recipe = (clampedQuality == kQualityVHQ) ? SOXR_VHQ : SOXR_HQ;
    soxr_io_spec_t ioSpec = soxr_io_spec(SOXR_FLOAT32_I, SOXR_FLOAT32_I);
    soxr_quality_spec_t qualitySpec = soxr_quality_spec(recipe, 0);
    // Single-threaded: never spawn worker threads on the real-time audio path.
    soxr_runtime_spec_t runtimeSpec = soxr_runtime_spec(1);

    soxr_error_t err = nullptr;
    soxr_ = soxr_create(
        static_cast<double>(inputSampleRate_),
        static_cast<double>(targetRate),
        static_cast<unsigned>(channelCount_),
        &err,
        &ioSpec,
        &qualitySpec,
        &runtimeSpec
    );

    if (err != nullptr || soxr_ == nullptr) {
        destroySoxr();
        return false;
    }
    return true;
}

int NativeAudioEngine::process(
    const float* inBuf,
    int inFrames,
    float* outBuf,
    int outCapFrames
) noexcept {
    if (inBuf == nullptr || outBuf == nullptr || inFrames <= 0 || outCapFrames <= 0 || channelCount_ <= 0) {
        return 0;
    }

    const int targetRate = targetSampleRate_.load(std::memory_order_relaxed);
    if (bypass_.load(std::memory_order_relaxed)) {
        const int framesToCopy = std::min(inFrames, outCapFrames);
        const std::size_t sampleCount = static_cast<std::size_t>(framesToCopy) *
                                        static_cast<std::size_t>(channelCount_);
        std::memcpy(outBuf, inBuf, sampleCount * sizeof(float));
        totalInputFrames_ += static_cast<uint64_t>(framesToCopy);
        totalOutputFrames_ += static_cast<uint64_t>(framesToCopy);
        return framesToCopy;
    }

    const bool dspOn = dspEnabled_.load(std::memory_order_relaxed);
    float preamp = 1.0f, mid = 1.0f, side = 1.0f, vol = 1.0f, bal = 0.0f;
    if (dspOn) {
        stereoWidthState_.loadTargets(preamp, mid, side, vol, bal);
    }

    const int maxScratchFrames = static_cast<int>(workL_.size());
    const int maxInScratchFrames = static_cast<int>(inScratch_.size()) / channelCount_;
    const int maxChunkFrames = std::min(maxScratchFrames, maxInScratchFrames);
    if (maxChunkFrames <= 0) {
        return 0;
    }

    int inCursor = 0;
    int outCursor = 0;
    const bool bypassSoxr = (inputSampleRate_ == targetRate || soxr_ == nullptr);

    // Chunk arbitrarily large input buffers with zero truncation and zero audio-thread allocations.
    while (inCursor < inFrames && outCursor < outCapFrames) {
        const int outRemaining = outCapFrames - outCursor;
        int chunkIn = std::min(inFrames - inCursor, maxChunkFrames);
        if (bypassSoxr) {
            chunkIn = std::min(chunkIn, outRemaining);
        }

        const float* chunkSrc = inBuf + static_cast<std::size_t>(inCursor) * static_cast<std::size_t>(channelCount_);
        const float* resamplerInput = chunkSrc;

        // Step 1: ReplayGain / preamp BEFORE resampling (wait-free atomic read, zero alloc).
        if (dspOn) {
            if (channelCount_ == 2) {
                for (int i = 0; i < chunkIn; ++i) {
                    workL_[static_cast<std::size_t>(i)] = chunkSrc[i * 2];
                    workR_[static_cast<std::size_t>(i)] = chunkSrc[i * 2 + 1];
                }
                float* chans[2] = {workL_.data(), workR_.data()};
                stereoWidth_.applyPreampInPlace(chans, 2, 0, chunkIn, preamp);
                for (int i = 0; i < chunkIn; ++i) {
                    inScratch_[static_cast<std::size_t>(i * 2)] = workL_[static_cast<std::size_t>(i)];
                    inScratch_[static_cast<std::size_t>(i * 2 + 1)] = workR_[static_cast<std::size_t>(i)];
                }
                resamplerInput = inScratch_.data();
            } else {
                for (int i = 0; i < chunkIn; ++i) {
                    workL_[static_cast<std::size_t>(i)] = chunkSrc[i];
                }
                float* chans[1] = {workL_.data()};
                stereoWidth_.applyPreampInPlace(chans, 1, 0, chunkIn, preamp);
                std::memcpy(inScratch_.data(), workL_.data(), static_cast<std::size_t>(chunkIn) * sizeof(float));
                resamplerInput = inScratch_.data();
            }
        }

        float* chunkDst = outBuf + static_cast<std::size_t>(outCursor) * static_cast<std::size_t>(channelCount_);

        // Step 2: libsoxr 48 kHz resampler (bypassed when inputSampleRate == targetRate).
        if (bypassSoxr) {
            const std::size_t sampleCount = static_cast<std::size_t>(chunkIn) *
                                            static_cast<std::size_t>(channelCount_);
            std::memcpy(chunkDst, resamplerInput, sampleCount * sizeof(float));
            inCursor += chunkIn;
            outCursor += chunkIn;
            totalInputFrames_ += static_cast<uint64_t>(chunkIn);
            totalOutputFrames_ += static_cast<uint64_t>(chunkIn);
        } else {
            size_t idone = 0;
            size_t odone = 0;
            soxr_error_t err = soxr_process(
                soxr_,
                resamplerInput,
                static_cast<size_t>(chunkIn),
                &idone,
                chunkDst,
                static_cast<size_t>(outRemaining),
                &odone
            );
            if (err != nullptr) {
                break;
            }
            inCursor += static_cast<int>(idone);
            outCursor += static_cast<int>(odone);
            totalInputFrames_ += static_cast<uint64_t>(idone);
            totalOutputFrames_ += static_cast<uint64_t>(odone);
            if (idone == 0 && odone == 0) {
                break;
            }
        }
    }

    // Steps 3-11: fixed 48 kHz DSP chain (internally chunked by workL_.size()).
    if (dspOn && outCursor > 0) {
        runPostResampleChain(outBuf, outCursor);
    }
    return outCursor;
}

int NativeAudioEngine::drain(float* outBuf, int outCapFrames) noexcept {
    if (outBuf == nullptr || outCapFrames <= 0 || soxr_ == nullptr ||
        bypass_.load(std::memory_order_relaxed)) {
        return 0;
    }

    size_t odone = 0;
    soxr_error_t err = soxr_process(
        soxr_,
        nullptr,
        0,
        nullptr,
        outBuf,
        static_cast<size_t>(outCapFrames),
        &odone
    );
    if (err != nullptr) {
        return 0;
    }

    const int outFrames = static_cast<int>(odone);
    totalOutputFrames_ += static_cast<uint64_t>(odone);
    if (dspEnabled_.load(std::memory_order_relaxed) && outFrames > 0) {
        runPostResampleChain(outBuf, outFrames);
    }
    return outFrames;
}

void NativeAudioEngine::runPostResampleChain(float* outBuf, int outFrames) noexcept {
    const int maxScratch = static_cast<int>(workL_.size());
    if (maxScratch <= 0 || outFrames <= 0 || channelCount_ <= 0) {
        return;
    }

    // Wait-free snapshot syncs (zero locks, zero allocs).
    peq_.syncFromState(peqState_);
    iso226_.syncFromState(iso226State_);
    stereoWidth_.syncFadeCommand(stereoWidthState_);
    const auto revSnap = reverbState_.loadTargets();
    float preamp = 1.0f, midGain = 1.0f, sideGain = 1.0f, masterVol = 1.0f, balance = 0.0f;
    stereoWidthState_.loadTargets(preamp, midGain, sideGain, masterVol, balance);

    int cursor = 0;
    while (cursor < outFrames) {
        const int chunk = std::min(outFrames - cursor, maxScratch);
        float* chunkInterleaved = outBuf + cursor * channelCount_;

        if (channelCount_ == 2) {
            for (int i = 0; i < chunk; ++i) {
                workL_[static_cast<std::size_t>(i)] = chunkInterleaved[i * 2];
                workR_[static_cast<std::size_t>(i)] = chunkInterleaved[i * 2 + 1];
            }
            float* chans[2] = {workL_.data(), workR_.data()};

            // 3. M/S Parametric EQ + Bass/Treble tone shelves
            peq_.processStereoInPlace(workL_.data(), workR_.data(), chunk);
            // 4. ISO 226:2023 adaptive loudness
            iso226_.processStereoInPlace(workL_.data(), workR_.data(), chunk);
            // 5 & 6. Constant-power M/S Stereo Width + attenuation-only Balance
            stereoWidth_.applyWidthAndBalanceStereoInPlace(
                workL_.data(), workR_.data(), chunk, midGain, sideGain, balance
            );
            // 7. True-stereo Dattorro Plate Reverb + Wet HPF
            reverb_.processStereoInPlace(
                workL_.data(), workR_.data(), chunk,
                revSnap.parameters, revSnap.enabled, revSnap.flushCounter
            );
            // 8. Read-only post-DSP telemetry
            float corr = 0.0f, sideMidDB = 0.0f;
            bool activeSig = false;
            stereoWidth_.accumulateTelemetry(chans, 2, 0, chunk, corr, activeSig, sideMidDB);
            // 9. Post-reverb fade envelope
            stereoWidth_.applyFadeEnvelopeInPlace(chans, 2, 0, chunk);
            // 10. Smoothed Float master volume
            stereoWidth_.applyMasterVolumeInPlace(chans, 2, 0, chunk, masterVol);
            // 11. 0 dBFS channel-linked safety limiter
            const float minLimiterGain = stereoWidth_.applyLinkedSafetyLimiterInPlace(chans, 2, 0, chunk);
            stereoWidthState_.storeTelemetry(corr, activeSig, minLimiterGain, sideMidDB);

            for (int i = 0; i < chunk; ++i) {
                chunkInterleaved[i * 2] = workL_[static_cast<std::size_t>(i)];
                chunkInterleaved[i * 2 + 1] = workR_[static_cast<std::size_t>(i)];
            }
        } else {
            for (int i = 0; i < chunk; ++i) {
                workL_[static_cast<std::size_t>(i)] = chunkInterleaved[i];
            }
            float* chans[1] = {workL_.data()};

            peq_.processInPlace(chans, 1, 0, chunk);
            iso226_.processInPlace(chans, 1, 0, chunk);
            reverb_.processMonoInPlace(
                workL_.data(), chunk,
                revSnap.parameters, revSnap.enabled, revSnap.flushCounter
            );
            float corr = 0.0f, sideMidDB = 0.0f;
            bool activeSig = false;
            stereoWidth_.accumulateTelemetry(chans, 1, 0, chunk, corr, activeSig, sideMidDB);
            stereoWidth_.applyFadeEnvelopeInPlace(chans, 1, 0, chunk);
            stereoWidth_.applyMasterVolumeInPlace(chans, 1, 0, chunk, masterVol);
            const float minLimiterGain = stereoWidth_.applyLinkedSafetyLimiterInPlace(chans, 1, 0, chunk);
            stereoWidthState_.storeTelemetry(corr, activeSig, minLimiterGain, sideMidDB);

            std::memcpy(chunkInterleaved, workL_.data(), static_cast<std::size_t>(chunk) * sizeof(float));
        }

        cursor += chunk;
    }
}

void NativeAudioEngine::flush() noexcept {
    if (soxr_ != nullptr) {
        soxr_clear(soxr_);
    }
    peq_.resetFilterStates();
    iso226_.resetFilterStates();
    stereoWidth_.reset();
    stereoWidthState_.resetTelemetry();
    reverb_.clearAllBuffersAndFilters();
    totalInputFrames_ = 0;
    totalOutputFrames_ = 0;
}

void NativeAudioEngine::setQuality(int quality) noexcept {
    const int clampedQuality = (quality == kQualityVHQ) ? kQualityVHQ : kQualityHQ;
    soxrQuality_.store(clampedQuality, std::memory_order_relaxed);
}

void NativeAudioEngine::setBypass(bool bypass) noexcept {
    bypass_.store(bypass, std::memory_order_relaxed);
}

void NativeAudioEngine::setDspEnabled(bool enabled) noexcept {
    dspEnabled_.store(enabled, std::memory_order_relaxed);
}

void NativeAudioEngine::updatePEQ(const dsp::PEQParameters& params) noexcept {
    std::lock_guard<std::mutex> lock(stateWriterMutex_);
    peqState_.update(params);
}

dsp::ISO226Readout NativeAudioEngine::updateISO226(
    const dsp::ISO226LoudnessSettings& settings,
    double appVolDB,
    double sysVolDB,
    bool sysVolAvailable,
    double rgDeltaDB,
    double stage1PreampDB,
    double peqPreampDB,
    double peqMaxBoostDB,
    bool force
) noexcept {
    std::lock_guard<std::mutex> lock(stateWriterMutex_);
    const double sr = static_cast<double>(targetSampleRate_.load(std::memory_order_relaxed));
    return iso226State_.update(
        settings, sr, appVolDB, sysVolDB, sysVolAvailable, rgDeltaDB,
        stage1PreampDB, peqPreampDB, peqMaxBoostDB, force
    );
}

void NativeAudioEngine::updateReverb(const dsp::ReverbParameters& params, bool enabled) noexcept {
    std::lock_guard<std::mutex> lock(stateWriterMutex_);
    currentReverbParams_ = params.sanitized();
    reverbState_.update(currentReverbParams_, enabled);
}

void NativeAudioEngine::setReverbPreset(int preset) noexcept {
    std::lock_guard<std::mutex> lock(stateWriterMutex_);
    const int clamped = (preset >= 0 && preset <= 2) ? preset : 0;
    switch (clamped) {
        case 1:
            currentReverbParams_ = dsp::ReverbParameters::dailyDepth();
            break;
        case 2:
            currentReverbParams_ = dsp::ReverbParameters::maxSeparation();
            break;
        case 0:
        default:
            currentReverbParams_ = dsp::ReverbParameters::concreteLounge();
            break;
    }
    reverbPreset_.store(clamped, std::memory_order_relaxed);
    const bool enabled = reverbState_.loadTargets().enabled;
    reverbState_.update(currentReverbParams_, enabled);
}

void NativeAudioEngine::setReverbEnabled(bool enabled) noexcept {
    std::lock_guard<std::mutex> lock(stateWriterMutex_);
    reverbState_.update(currentReverbParams_, enabled);
}

void NativeAudioEngine::updatePreampGain(float linearGain) noexcept {
    // StereoWidthDSPState::targetPreampGain_ is std::atomic<float> — strictly lock-free.
    stereoWidthState_.updatePreampGain(linearGain);
}

void NativeAudioEngine::updateStereoWidth(double sliderValue, bool bypassed) noexcept {
    std::lock_guard<std::mutex> lock(stateWriterMutex_);
    stereoWidthState_.updateStereoWidth(sliderValue, bypassed);
}

void NativeAudioEngine::updateBalance(float balance) noexcept {
    std::lock_guard<std::mutex> lock(stateWriterMutex_);
    stereoWidthState_.updateBalance(balance);
}

void NativeAudioEngine::updateMasterVolume(float volume) noexcept {
    std::lock_guard<std::mutex> lock(stateWriterMutex_);
    stereoWidthState_.updateMasterVolume(volume);
}

} // namespace booming
