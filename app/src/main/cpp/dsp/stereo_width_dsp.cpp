#include "stereo_width_dsp.h"

#include <algorithm>
#include <cmath>

namespace booming::dsp {

// MARK: - StereoWidthGainLaw

double StereoWidthGainLaw::clamped(double value) noexcept {
    if (!std::isfinite(value)) {
        return 0.0;
    }
    return clampValue(value, kMinSlider, kMaxSlider);
}

double StereoWidthGainLaw::sliderValueForExpandNormalized(double expand) noexcept {
    const double clampedExpand = std::isfinite(expand) ? clampValue(expand, 0.0, 1.0) : 0.0;
    return -clampedExpand * std::fabs(kMinSlider);
}

void StereoWidthGainLaw::gainsForSlider(double c, bool bypassed, float& outMidGain, float& outSideGain) noexcept {
    if (bypassed) {
        outMidGain = 1.0f;
        outSideGain = 1.0f;
        return;
    }
    const double clampedC = clamped(c);
    if (std::fabs(clampedC) < 1.0e-12) {
        outMidGain = 1.0f;
        outSideGain = 1.0f;
        return;
    }
    const double alpha = (1.0 - clampedC) / 2.0;
    const double theta = alpha * (kPi / 2.0);
    outMidGain = static_cast<float>(std::cos(theta) * kSqrt2);
    outSideGain = static_cast<float>(std::sin(theta) * kSqrt2);
}

double StereoWidthGainLaw::sideMidDeltaDB(float midGain, float sideGain) noexcept {
    if (midGain <= 1.0e-9f || sideGain <= 1.0e-9f) {
        return 0.0;
    }
    return 20.0 * std::log10(static_cast<double>(sideGain) / static_cast<double>(midGain));
}

// MARK: - StereoWidthDSPState

void StereoWidthDSPState::updatePreampGain(float linearGain) noexcept {
    const float sanitized = (std::isfinite(linearGain) && linearGain >= 0.0f) ? linearGain : 1.0f;
    targetPreampGain_.store(sanitized, std::memory_order_relaxed);
}

void StereoWidthDSPState::updateStereoWidth(double sliderValue, bool bypassed) noexcept {
    float gM = 1.0f;
    float gS = 1.0f;
    StereoWidthGainLaw::gainsForSlider(sliderValue, bypassed, gM, gS);
    targetMidGain_.store(gM, std::memory_order_relaxed);
    targetSideGain_.store(gS, std::memory_order_relaxed);
}

void StereoWidthDSPState::updateMasterVolume(float volume) noexcept {
    const float clamped = std::isfinite(volume) ? clampValue(volume, 0.0f, 1.0f) : 1.0f;
    targetMasterVolume_.store(clamped, std::memory_order_relaxed);
}

void StereoWidthDSPState::updateBalance(float balance) noexcept {
    const float clamped = std::isfinite(balance) ? clampValue(balance, -1.0f, 1.0f) : 0.0f;
    targetBalance_.store(clamped, std::memory_order_relaxed);
}

void StereoWidthDSPState::scheduleFade(
    float targetGain,
    int durationFrames,
    bool useExplicitStart,
    float explicitStartGain
) noexcept {
    const float sanitizedTarget = std::isfinite(targetGain) ? clampValue(targetGain, 0.0f, 1.0f) : 1.0f;
    const int sanitizedFrames = std::max(0, durationFrames);
    const uint64_t current = fadeSeq_.load(std::memory_order_relaxed);
    const uint64_t odd = ((current & 1u) == 0u) ? (current + 1u) : current;
    fadeSeq_.store(odd, std::memory_order_release);
    fadeTargetGain_.store(sanitizedTarget, std::memory_order_relaxed);
    fadeDurationFrames_.store(sanitizedFrames, std::memory_order_relaxed);
    if (useExplicitStart && std::isfinite(explicitStartGain)) {
        fadeStartGain_.store(clampValue(explicitStartGain, 0.0f, 1.0f), std::memory_order_relaxed);
        fadeUseCurrentStart_.store(false, std::memory_order_relaxed);
    } else {
        fadeUseCurrentStart_.store(true, std::memory_order_relaxed);
    }
    fadeSeq_.store(odd + 1u, std::memory_order_release);
}

void StereoWidthDSPState::snapFadeGain(float gain) noexcept {
    const float sanitized = std::isfinite(gain) ? clampValue(gain, 0.0f, 1.0f) : 1.0f;
    scheduleFade(sanitized, 0, true, sanitized);
    currentFadeGain_.store(sanitized, std::memory_order_relaxed);
}

bool StereoWidthDSPState::tryLoadFadeCommand(uint64_t lastObservedSeq, FadeCommandSnapshot& outCmd) const noexcept {
    const uint64_t s1 = fadeSeq_.load(std::memory_order_acquire);
    if (s1 == lastObservedSeq || (s1 & 1u) != 0u) {
        return false;
    }
    const float target = fadeTargetGain_.load(std::memory_order_relaxed);
    const int duration = fadeDurationFrames_.load(std::memory_order_relaxed);
    const float start = fadeStartGain_.load(std::memory_order_relaxed);
    const bool useCurrent = fadeUseCurrentStart_.load(std::memory_order_relaxed);
    const uint64_t s2 = fadeSeq_.load(std::memory_order_acquire);
    if (s1 != s2) {
        return false;
    }
    outCmd = {s1, start, target, duration, useCurrent};
    return true;
}

void StereoWidthDSPState::storeCurrentFadeGain(float gain) noexcept {
    const float sanitized = std::isfinite(gain) ? clampValue(gain, 0.0f, 1.0f) : 1.0f;
    currentFadeGain_.store(sanitized, std::memory_order_relaxed);
}

float StereoWidthDSPState::readCurrentFadeGain() const noexcept {
    return currentFadeGain_.load(std::memory_order_relaxed);
}

void StereoWidthDSPState::loadTargets(
    float& outPreamp,
    float& outMid,
    float& outSide,
    float& outMasterVolume,
    float& outBalance
) const noexcept {
    outPreamp = targetPreampGain_.load(std::memory_order_relaxed);
    outMid = targetMidGain_.load(std::memory_order_relaxed);
    outSide = targetSideGain_.load(std::memory_order_relaxed);
    outMasterVolume = targetMasterVolume_.load(std::memory_order_relaxed);
    outBalance = targetBalance_.load(std::memory_order_relaxed);
}

void StereoWidthDSPState::storeTelemetry(
    float correlation,
    bool activeSignal,
    float limiterMinGain,
    float sideMidDB
) noexcept {
    measuredCorrelation_.store(correlation, std::memory_order_relaxed);
    measuredSideMidDB_.store(std::isfinite(sideMidDB) ? sideMidDB : 0.0f, std::memory_order_relaxed);
    hasSignal_.store(activeSignal, std::memory_order_relaxed);

    // Relaxed CAS loop only when gain < currentMin so un-clamped buffers do zero atomic writes.
    const float sanitizedMin = std::isfinite(limiterMinGain) ? clampValue(limiterMinGain, 0.0f, 1.0f) : 1.0f;
    float currentMin = limiterMinGain_.load(std::memory_order_relaxed);
    while (sanitizedMin < currentMin &&
           !limiterMinGain_.compare_exchange_weak(
               currentMin,
               sanitizedMin,
               std::memory_order_relaxed,
               std::memory_order_relaxed)) {
        // currentMin updated by compare_exchange_weak; retry while still smaller.
    }
}

float StereoWidthDSPState::consumeLimiterGainReductionDB() const noexcept {
    const float minGain = limiterMinGain_.exchange(1.0f, std::memory_order_acq_rel);
    if (!std::isfinite(minGain) || minGain >= 1.0f) {
        return 0.0f;
    }
    return 20.0f * std::log10(std::max(minGain, 1.0e-6f));
}

void StereoWidthDSPState::resetTelemetry() noexcept {
    measuredCorrelation_.store(0.0f, std::memory_order_relaxed);
    measuredSideMidDB_.store(0.0f, std::memory_order_relaxed);
    hasSignal_.store(false, std::memory_order_relaxed);
    limiterMinGain_.store(1.0f, std::memory_order_relaxed);
}

StereoWidthTelemetry StereoWidthDSPState::readTelemetry(bool consumeLimiterGR) const noexcept {
    StereoWidthTelemetry t;
    t.correlation = measuredCorrelation_.load(std::memory_order_relaxed);
    t.sideMidDB = measuredSideMidDB_.load(std::memory_order_relaxed);
    t.activeSignal = hasSignal_.load(std::memory_order_relaxed);
    const float minGain = consumeLimiterGR
        ? limiterMinGain_.exchange(1.0f, std::memory_order_acq_rel)
        : limiterMinGain_.load(std::memory_order_relaxed);
    t.limiterMinGain = minGain;
    t.limiterGainReductionDB = (!std::isfinite(minGain) || minGain >= 1.0f)
        ? 0.0f
        : 20.0f * std::log10(std::max(minGain, 1.0e-6f));
    return t;
}

// MARK: - StereoWidthKernel

StereoWidthKernel::StereoWidthKernel() noexcept {
    prepare(48000.0, 4096);
}

void StereoWidthKernel::prepare(double sampleRate, int /*maxFrames*/) noexcept {
    const double sr = (std::isfinite(sampleRate) && sampleRate > 0.0) ? sampleRate : 48000.0;
    sampleRate_ = sr;
    rampFrames_ = clampValue(static_cast<int>(std::llround(sr * 0.004)), 64, 1024);
    limiterReleaseCoeff_ = static_cast<float>(1.0 - std::exp(-1.0 / (0.050 * sr)));
}

void StereoWidthKernel::reset() noexcept {
    currentPreampGain_ = 1.0f;
    currentMidGain_ = 1.0f;
    currentSideGain_ = 1.0f;
    currentMasterVolume_ = 1.0f;
    currentBalanceLeftGain_ = 1.0f;
    currentBalanceRightGain_ = 1.0f;
    smoothedCorrelation_ = 0.0f;
    smoothedSideMidDB_ = 0.0f;
    hasRecentSideMidMeasurement_ = false;
    limiterEnvGain_ = 1.0f;
    fadeCurrentGain_ = 1.0f;
    fadeStartGain_ = 1.0f;
    fadeTargetGain_ = 1.0f;
    fadeTotalFrames_ = 0;
    fadeFrameCursor_ = 0;
    lastObservedFadeSeq_ = 0;
}

void StereoWidthKernel::snapToTargets(
    float preampGain,
    float midGain,
    float sideGain,
    float masterVolume,
    float balance
) noexcept {
    currentPreampGain_ = preampGain;
    currentMidGain_ = midGain;
    currentSideGain_ = sideGain;
    currentMasterVolume_ = masterVolume;
    balanceGains(balance, currentBalanceLeftGain_, currentBalanceRightGain_);
    smoothedCorrelation_ = 0.0f;
    smoothedSideMidDB_ = 0.0f;
    hasRecentSideMidMeasurement_ = false;
    limiterEnvGain_ = 1.0f;
}

void StereoWidthKernel::balanceGains(float balance, float& outLeftGain, float& outRightGain) noexcept {
    const float b = std::isfinite(balance) ? clampValue(balance, -1.0f, 1.0f) : 0.0f;
    outLeftGain = (b > 0.0f) ? (1.0f - b) : 1.0f;
    outRightGain = (b < 0.0f) ? (1.0f + b) : 1.0f;
}

void StereoWidthKernel::applySmoothedGainSingleBuffer(
    float* buffer,
    int chunk,
    float& currentGain,
    float targetGain
) noexcept {
    if (std::fabs(currentGain - targetGain) > 1.0e-6f) {
        const int rampCount = std::min(chunk, rampFrames_);
        const float startG = currentGain;
        const float endG = (chunk >= rampFrames_)
            ? targetGain
            : startG + (targetGain - startG) * (static_cast<float>(rampCount) / static_cast<float>(rampFrames_));

        if (rampCount == 1) {
            buffer[0] *= endG;
        } else {
            const float step = (endG - startG) / static_cast<float>(rampCount - 1);
            for (int i = 0; i < rampCount; ++i) {
                buffer[i] *= (startG + step * static_cast<float>(i));
            }
        }
        for (int i = rampCount; i < chunk; ++i) {
            buffer[i] *= endG;
        }
        currentGain = endG;
    } else {
        currentGain = targetGain;
        if (std::fabs(currentGain - 1.0f) > 1.0e-6f) {
            const float g = currentGain;
            for (int i = 0; i < chunk; ++i) {
                buffer[i] *= g;
            }
        }
    }
}

void StereoWidthKernel::applySmoothedGainAllChannels(
    float* const* channels,
    int channelCount,
    int offset,
    int chunk,
    float& currentGain,
    float targetGain
) noexcept {
    if (std::fabs(currentGain - targetGain) > 1.0e-6f) {
        const int rampCount = std::min(chunk, rampFrames_);
        const float startG = currentGain;
        const float endG = (chunk >= rampFrames_)
            ? targetGain
            : startG + (targetGain - startG) * (static_cast<float>(rampCount) / static_cast<float>(rampFrames_));
        const float step = (rampCount > 1) ? ((endG - startG) / static_cast<float>(rampCount - 1)) : 0.0f;

        for (int c = 0; c < channelCount; ++c) {
            float* ptr = channels[c] + offset;
            if (rampCount == 1) {
                ptr[0] *= endG;
            } else {
                for (int i = 0; i < rampCount; ++i) {
                    ptr[i] *= (startG + step * static_cast<float>(i));
                }
            }
            for (int i = rampCount; i < chunk; ++i) {
                ptr[i] *= endG;
            }
        }
        currentGain = endG;
    } else {
        currentGain = targetGain;
        if (std::fabs(currentGain - 1.0f) > 1.0e-6f) {
            const float g = currentGain;
            for (int c = 0; c < channelCount; ++c) {
                float* ptr = channels[c] + offset;
                for (int i = 0; i < chunk; ++i) {
                    ptr[i] *= g;
                }
            }
        }
    }
}

void StereoWidthKernel::applyPreampInPlace(
    float* const* channels,
    int channelCount,
    int offset,
    int frameCount,
    float targetGain
) noexcept {
    if (channels == nullptr || channelCount <= 0 || frameCount <= 0) {
        return;
    }
    applySmoothedGainAllChannels(channels, channelCount, offset, frameCount, currentPreampGain_, targetGain);
}

void StereoWidthKernel::applyWidthAndBalanceStereoInPlace(
    float* left,
    float* right,
    int frameCount,
    float targetMidGain,
    float targetSideGain,
    float targetBalance
) noexcept {
    if (left == nullptr || right == nullptr || frameCount <= 0) {
        return;
    }

    const bool widthBypassed =
        std::fabs(currentMidGain_ - 1.0f) <= 1.0e-6f &&
        std::fabs(currentSideGain_ - 1.0f) <= 1.0e-6f &&
        std::fabs(targetMidGain - 1.0f) <= 1.0e-6f &&
        std::fabs(targetSideGain - 1.0f) <= 1.0e-6f;

    if (!widthBypassed) {
        const bool rampM = std::fabs(currentMidGain_ - targetMidGain) > 1.0e-6f;
        const bool rampS = std::fabs(currentSideGain_ - targetSideGain) > 1.0e-6f;
        const int rampCount = std::min(frameCount, rampFrames_);

        const float startM = currentMidGain_;
        const float endM = rampM
            ? ((frameCount >= rampFrames_) ? targetMidGain
               : startM + (targetMidGain - startM) * (static_cast<float>(rampCount) / static_cast<float>(rampFrames_)))
            : targetMidGain;
        const float stepM = (rampM && rampCount > 1) ? ((endM - startM) / static_cast<float>(rampCount - 1)) : 0.0f;

        const float startS = currentSideGain_;
        const float endS = rampS
            ? ((frameCount >= rampFrames_) ? targetSideGain
               : startS + (targetSideGain - startS) * (static_cast<float>(rampCount) / static_cast<float>(rampFrames_)))
            : targetSideGain;
        const float stepS = (rampS && rampCount > 1) ? ((endS - startS) / static_cast<float>(rampCount - 1)) : 0.0f;

        for (int i = 0; i < frameCount; ++i) {
            const float gM = rampM ? ((i < rampCount) ? ((rampCount == 1) ? endM : (startM + stepM * static_cast<float>(i))) : endM) : endM;
            const float gS = rampS ? ((i < rampCount) ? ((rampCount == 1) ? endS : (startS + stepS * static_cast<float>(i))) : endS) : endS;

            const float l = left[i];
            const float r = right[i];
            const float m = 0.5f * (l + r) * gM;
            const float s = 0.5f * (l - r) * gS;
            left[i] = m + s;
            right[i] = m - s;
        }
        currentMidGain_ = endM;
        currentSideGain_ = endS;
    } else {
        currentMidGain_ = targetMidGain;
        currentSideGain_ = targetSideGain;
    }

    float balL = 1.0f;
    float balR = 1.0f;
    balanceGains(targetBalance, balL, balR);
    applySmoothedGainSingleBuffer(left, frameCount, currentBalanceLeftGain_, balL);
    applySmoothedGainSingleBuffer(right, frameCount, currentBalanceRightGain_, balR);
}

void StereoWidthKernel::accumulateTelemetry(
    const float* const* channels,
    int channelCount,
    int offset,
    int frameCount,
    float& outCorrelation,
    bool& outActiveSignal,
    float& outSideMidDB
) noexcept {
    outCorrelation = smoothedCorrelation_;
    outActiveSignal = false;
    outSideMidDB = smoothedSideMidDB_;

    if (channels == nullptr || channelCount <= 0 || frameCount <= 0) {
        return;
    }

    if (channelCount == 2) {
        const float* lPtr = channels[0] + offset;
        const float* rPtr = channels[1] + offset;
        float sumLR = 0.0f;
        float sumLL = 0.0f;
        float sumRR = 0.0f;
        for (int i = 0; i < frameCount; ++i) {
            const float l = lPtr[i];
            const float r = rPtr[i];
            sumLR += l * r;
            sumLL += l * l;
            sumRR += r * r;
        }
        const float energyProduct = sumLL * sumRR;
        const float energySum = sumLL + sumRR;
        if (energyProduct > 1.0e-12f) {
            outActiveSignal = true;
            const float instR = clampValue(sumLR / std::sqrt(energyProduct), -1.0f, 1.0f);
            smoothedCorrelation_ = smoothedCorrelation_ * 0.65f + instR * 0.35f;
            outCorrelation = smoothedCorrelation_;
        } else if (energySum > 1.0e-10f) {
            outActiveSignal = true;
            smoothedCorrelation_ = smoothedCorrelation_ * 0.65f;
            outCorrelation = smoothedCorrelation_;
        }

        if (energySum > 1.0e-10f) {
            const float sumMM = std::max(0.0f, 0.25f * (energySum + 2.0f * sumLR));
            const float sumSS = std::max(0.0f, 0.25f * (energySum - 2.0f * sumLR));
            const float ratio = clampValue(sumSS / std::max(1.0e-12f, sumMM), 1.0e-4f, 1.0e4f);
            const float instSM = clampValue(10.0f * std::log10(ratio), -40.0f, 40.0f);
            smoothedSideMidDB_ = hasRecentSideMidMeasurement_
                ? (smoothedSideMidDB_ * 0.65f + instSM * 0.35f)
                : instSM;
            hasRecentSideMidMeasurement_ = true;
            outSideMidDB = smoothedSideMidDB_;
        } else {
            hasRecentSideMidMeasurement_ = false;
            smoothedSideMidDB_ = 0.0f;
            outSideMidDB = 0.0f;
        }
    } else {
        const float* ptr = channels[0] + offset;
        float sumSq = 0.0f;
        for (int i = 0; i < frameCount; ++i) {
            sumSq += ptr[i] * ptr[i];
        }
        if (sumSq > 1.0e-10f) {
            outActiveSignal = true;
            smoothedCorrelation_ = 1.0f;
            smoothedSideMidDB_ = -40.0f;
            hasRecentSideMidMeasurement_ = true;
            outCorrelation = 1.0f;
            outSideMidDB = -40.0f;
        } else {
            hasRecentSideMidMeasurement_ = false;
            smoothedSideMidDB_ = 0.0f;
            outSideMidDB = 0.0f;
        }
    }
}

void StereoWidthKernel::syncFadeCommand(const StereoWidthDSPState& state) noexcept {
    StereoWidthDSPState::FadeCommandSnapshot cmd;
    if (!state.tryLoadFadeCommand(lastObservedFadeSeq_, cmd)) {
        return;
    }
    lastObservedFadeSeq_ = cmd.seq;
    fadeTargetGain_ = cmd.targetGain;
    if (cmd.durationFrames <= 0) {
        fadeStartGain_ = cmd.targetGain;
        fadeCurrentGain_ = cmd.targetGain;
        fadeTotalFrames_ = 0;
        fadeFrameCursor_ = 0;
    } else {
        fadeStartGain_ = cmd.useCurrentAsStart ? fadeCurrentGain_ : cmd.startGain;
        fadeCurrentGain_ = fadeStartGain_;
        fadeTotalFrames_ = cmd.durationFrames;
        fadeFrameCursor_ = 0;
    }
}

void StereoWidthKernel::snapFadeState(float gain, uint64_t observedSeq) noexcept {
    const float g = std::isfinite(gain) ? clampValue(gain, 0.0f, 1.0f) : 1.0f;
    fadeCurrentGain_ = g;
    fadeStartGain_ = g;
    fadeTargetGain_ = g;
    fadeTotalFrames_ = 0;
    fadeFrameCursor_ = 0;
    lastObservedFadeSeq_ = observedSeq;
}

void StereoWidthKernel::applyFadeEnvelopeInPlace(
    float* const* channels,
    int channelCount,
    int offset,
    int frameCount
) noexcept {
    if (channels == nullptr || channelCount <= 0 || frameCount <= 0) {
        return;
    }

    if (fadeFrameCursor_ < fadeTotalFrames_ && fadeTotalFrames_ > 0) {
        const int rampRemaining = fadeTotalFrames_ - fadeFrameCursor_;
        const int rampCount = std::min(frameCount, rampRemaining);
        const float startG = fadeStartGain_;
        const float deltaG = fadeTargetGain_ - startG;
        const double invTotal = 1.0 / static_cast<double>(fadeTotalFrames_);

        float lastG = startG;
        for (int i = 0; i < rampCount; ++i) {
            const double t = static_cast<double>(fadeFrameCursor_ + i + 1) * invTotal;
            const float w = static_cast<float>(0.5 - 0.5 * std::cos(t * kPi));
            const float g = startG + deltaG * w;
            lastG = g;
            for (int c = 0; c < channelCount; ++c) {
                channels[c][offset + i] *= g;
            }
        }

        fadeFrameCursor_ += rampCount;
        fadeCurrentGain_ = (fadeFrameCursor_ >= fadeTotalFrames_) ? fadeTargetGain_ : lastG;

        if (frameCount > rampCount && std::fabs(fadeCurrentGain_ - 1.0f) > 1.0e-6f) {
            const float holdG = fadeCurrentGain_;
            for (int c = 0; c < channelCount; ++c) {
                float* ptr = channels[c] + offset + rampCount;
                for (int i = 0; i < (frameCount - rampCount); ++i) {
                    ptr[i] *= holdG;
                }
            }
        }
        return;
    }

    // Fast steady-state path: bit-exact no-op when at unity (1.0).
    if (std::fabs(fadeCurrentGain_ - 1.0f) > 1.0e-6f) {
        const float g = fadeCurrentGain_;
        for (int c = 0; c < channelCount; ++c) {
            float* ptr = channels[c] + offset;
            for (int i = 0; i < frameCount; ++i) {
                ptr[i] *= g;
            }
        }
    }
}

void StereoWidthKernel::applyMasterVolumeInPlace(
    float* const* channels,
    int channelCount,
    int offset,
    int frameCount,
    float targetVolume
) noexcept {
    if (channels == nullptr || channelCount <= 0 || frameCount <= 0) {
        return;
    }
    applySmoothedGainAllChannels(channels, channelCount, offset, frameCount, currentMasterVolume_, targetVolume);
}

float StereoWidthKernel::applyLinkedSafetyLimiterInPlace(
    float* const* channels,
    int channelCount,
    int offset,
    int frameCount
) noexcept {
    if (channels == nullptr || channelCount <= 0 || frameCount <= 0) {
        return limiterEnvGain_;
    }

    constexpr float threshold = 1.0f;

    float chunkMaxMag = 0.0f;
    for (int c = 0; c < channelCount; ++c) {
        const float* ptr = channels[c] + offset;
        for (int i = 0; i < frameCount; ++i) {
            const float mag = std::fabs(ptr[i]);
            if (mag > chunkMaxMag) {
                chunkMaxMag = mag;
            }
        }
    }

    // Bit-exact bypass when envelope is at unity and chunk peak <= 0 dBFS.
    if (limiterEnvGain_ >= 0.999999f && chunkMaxMag <= threshold) {
        limiterEnvGain_ = 1.0f;
        return 1.0f;
    }

    float env = limiterEnvGain_;
    const float relCoeff = limiterReleaseCoeff_;
    float minEnv = 1.0f;

    for (int i = 0; i < frameCount; ++i) {
        const int idx = offset + i;
        float linkedPeak = 0.0f;
        for (int c = 0; c < channelCount; ++c) {
            const float mag = std::fabs(channels[c][idx]);
            if (mag > linkedPeak) {
                linkedPeak = mag;
            }
        }

        const float targetGain = (linkedPeak > threshold) ? (threshold / linkedPeak) : 1.0f;
        if (targetGain < env) {
            env = targetGain;
        } else {
            env = env + relCoeff * (targetGain - env);
            if (env > 0.999999f && targetGain >= 1.0f) {
                env = 1.0f;
            }
        }

        float appliedGain = env;
        if (linkedPeak * appliedGain > threshold) {
            appliedGain = std::nextafterf(threshold / linkedPeak, 0.0f);
        }
        if (appliedGain < minEnv) {
            minEnv = appliedGain;
        }

        if (appliedGain < 1.0f) {
            for (int c = 0; c < channelCount; ++c) {
                channels[c][idx] *= appliedGain;
            }
        }
    }

    limiterEnvGain_ = env;
    return minEnv;
}

} // namespace booming::dsp
