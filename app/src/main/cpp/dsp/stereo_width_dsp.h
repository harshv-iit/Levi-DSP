#pragma once

#include "dsp_common.h"

#include <atomic>
#include <cstdint>

namespace booming::dsp {

struct StereoWidthGainLaw {
    static constexpr double kMinSlider = -0.9;
    static constexpr double kMaxSlider = 0.9;

    static double clamped(double value) noexcept;
    static double sliderValueForExpandNormalized(double expand) noexcept;
    static void gainsForSlider(double c, bool bypassed, float& outMidGain, float& outSideGain) noexcept;
    static double sideMidDeltaDB(float midGain, float sideGain) noexcept;
};

struct StereoWidthTelemetry {
    float correlation = 0.0f;
    float sideMidDB = 0.0f;
    bool activeSignal = false;
    float limiterMinGain = 1.0f;
    float limiterGainReductionDB = 0.0f;
};

/// Lock-free atomic state for Stage 1 preamp, M/S width, balance, master volume, fade envelope, and telemetry.
/// Excludes Crossfade Overlap slab and Smoothed Mono Fold.
class StereoWidthDSPState {
public:
    struct FadeCommandSnapshot {
        uint64_t seq = 0;
        float startGain = 1.0f;
        float targetGain = 1.0f;
        int durationFrames = 0;
        bool useCurrentAsStart = true;
    };

    StereoWidthDSPState() = default;

    void updatePreampGain(float linearGain) noexcept;
    void updateStereoWidth(double sliderValue, bool bypassed) noexcept;
    void updateMasterVolume(float volume) noexcept;
    void updateBalance(float balance) noexcept;

    void scheduleFade(float targetGain, int durationFrames, bool useExplicitStart = false, float explicitStartGain = 1.0f) noexcept;
    void snapFadeGain(float gain) noexcept;
    bool tryLoadFadeCommand(uint64_t lastObservedSeq, FadeCommandSnapshot& outCmd) const noexcept;
    void storeCurrentFadeGain(float gain) noexcept;
    float readCurrentFadeGain() const noexcept;

    void loadTargets(
        float& outPreamp,
        float& outMid,
        float& outSide,
        float& outMasterVolume,
        float& outBalance
    ) const noexcept;

    void storeTelemetry(float correlation, bool activeSignal, float limiterMinGain, float sideMidDB) noexcept;
    /// Returns telemetry snapshot and atomically consumes (resets to 1.0f) limiterMinGain_ when consumeLimiterGR is true.
    StereoWidthTelemetry readTelemetry(bool consumeLimiterGR = true) const noexcept;
    float consumeLimiterGainReductionDB() const noexcept;
    void resetTelemetry() noexcept;

private:
    std::atomic<float> targetPreampGain_{1.0f};
    std::atomic<float> targetMidGain_{1.0f};
    std::atomic<float> targetSideGain_{1.0f};
    std::atomic<float> targetMasterVolume_{1.0f};
    std::atomic<float> targetBalance_{0.0f};

    std::atomic<float> measuredCorrelation_{0.0f};
    std::atomic<float> measuredSideMidDB_{0.0f};
    std::atomic<bool> hasSignal_{false};
    mutable std::atomic<float> limiterMinGain_{1.0f};

    // Wait-free odd/even fade command mailbox
    std::atomic<uint64_t> fadeSeq_{0};
    std::atomic<float> fadeStartGain_{1.0f};
    std::atomic<float> fadeTargetGain_{1.0f};
    std::atomic<int> fadeDurationFrames_{0};
    std::atomic<bool> fadeUseCurrentStart_{true};
    std::atomic<float> currentFadeGain_{1.0f};
};

/// Modular real-time helpers from StereoWidthDSP.swift (no crossfade overlap slab, no mono fold).
/// Zero heap allocations, zero locks, zero syscalls in any process call.
class StereoWidthKernel {
public:
    StereoWidthKernel() noexcept;

    void prepare(double sampleRate, int maxFrames = 4096) noexcept;
    void reset() noexcept;

    void snapToTargets(
        float preampGain,
        float midGain,
        float sideGain,
        float masterVolume,
        float balance = 0.0f
    ) noexcept;

    static void balanceGains(float balance, float& outLeftGain, float& outRightGain) noexcept;

    /// Stage 1: smoothed linear ReplayGain / preamp multiplier (~4 ms ramp) across all channels.
    void applyPreampInPlace(float* const* channels, int channelCount, int offset, int frameCount, float targetGain) noexcept;

    /// Stage 4: constant-power M/S stereo width + attenuation-only stereo L/R balance.
    void applyWidthAndBalanceStereoInPlace(
        float* left,
        float* right,
        int frameCount,
        float targetMidGain,
        float targetSideGain,
        float targetBalance
    ) noexcept;

    /// Read-only post-DSP telemetry (Pearson correlation & Side/Mid energy ratio in dB).
    void accumulateTelemetry(
        const float* const* channels,
        int channelCount,
        int offset,
        int frameCount,
        float& outCorrelation,
        bool& outActiveSignal,
        float& outSideMidDB
    ) noexcept;

    /// Half-cosine S-curve post-reverb fade envelope.
    void syncFadeCommand(const StereoWidthDSPState& state) noexcept;
    void snapFadeState(float gain, uint64_t observedSeq = 0) noexcept;
    void applyFadeEnvelopeInPlace(float* const* channels, int channelCount, int offset, int frameCount) noexcept;
    float currentEnvelopeFadeGain() const noexcept { return fadeCurrentGain_; }

    /// Downstream smoothed Float master volume (~4 ms ramp).
    void applyMasterVolumeInPlace(float* const* channels, int channelCount, int offset, int frameCount, float targetVolume) noexcept;

    /// Transparent 0 dBFS channel-linked safety limiter (instant attack, ~50 ms release, nextafterf ceiling guard).
    /// Bit-exact bypass when envelope is 1.0 and chunk peak <= 1.0.
    /// Returns minimum gain applied during the chunk.
    float applyLinkedSafetyLimiterInPlace(float* const* channels, int channelCount, int offset, int frameCount) noexcept;

    float liveSideMidDB() const noexcept { return smoothedSideMidDB_; }
    float limiterEnvGain() const noexcept { return limiterEnvGain_; }

private:
    void applySmoothedGainSingleBuffer(float* buffer, int chunk, float& currentGain, float targetGain) noexcept;
    void applySmoothedGainAllChannels(
        float* const* channels,
        int channelCount,
        int offset,
        int chunk,
        float& currentGain,
        float targetGain
    ) noexcept;

    double sampleRate_ = 48000.0;
    int rampFrames_ = 192; // ~4 ms at 48 kHz
    float limiterReleaseCoeff_ = 0.0f;

    float currentPreampGain_ = 1.0f;
    float currentMidGain_ = 1.0f;
    float currentSideGain_ = 1.0f;
    float currentMasterVolume_ = 1.0f;
    float currentBalanceLeftGain_ = 1.0f;
    float currentBalanceRightGain_ = 1.0f;

    float smoothedCorrelation_ = 0.0f;
    float smoothedSideMidDB_ = 0.0f;
    bool hasRecentSideMidMeasurement_ = false;
    float limiterEnvGain_ = 1.0f;

    // Post-reverb fade envelope state
    float fadeCurrentGain_ = 1.0f;
    float fadeStartGain_ = 1.0f;
    float fadeTargetGain_ = 1.0f;
    int fadeTotalFrames_ = 0;
    int fadeFrameCursor_ = 0;
    uint64_t lastObservedFadeSeq_ = 0;
};

} // namespace booming::dsp
