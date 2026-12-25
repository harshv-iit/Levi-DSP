#pragma once

#include "dsp_common.h"

#include <atomic>
#include <cmath>
#include <cstddef>
#include <cstdint>
#include <limits>
#include <vector>

namespace booming::dsp {

/// Normalized (0.0...1.0) Poweramp-matched plate reverb controls plus wet-path HPF.
struct ReverbParameters {
    double damp = 0.41;
    double filter = 0.70;
    double fade = 0.50;
    double preDelay = 0.12;
    double preDelayMix = 0.43;
    double size = 0.24;
    double mix = 0.45;
    /// Wet-only high-pass filter cutoff in Hz (0.0 disables / bypasses the wet HPF).
    double wetHpfHz = 0.0;

    static constexpr double clamp01(double value) noexcept {
        return std::isfinite(value) ? (value < 0.0 ? 0.0 : (value > 1.0 ? 1.0 : value)) : 0.0;
    }

    static ReverbParameters dailyDepth() noexcept {
        return ReverbParameters{0.41, 0.70, 0.50, 0.12, 0.43, 0.24, 0.45, 0.0};
    }

    static ReverbParameters maxSeparation() noexcept {
        return ReverbParameters{0.80, 0.60, 0.32, 0.50, 0.55, 0.90, 0.23, 0.0};
    }

    static ReverbParameters concreteLounge() noexcept {
        return ReverbParameters{0.47, 0.61, 0.10, 0.10, 1.00, 0.80, 0.85, 180.0};
    }

    ReverbParameters sanitized() const noexcept {
        ReverbParameters p;
        p.damp = clamp01(damp);
        p.filter = clamp01(filter);
        p.fade = clamp01(fade);
        p.preDelay = clamp01(preDelay);
        p.preDelayMix = clamp01(preDelayMix);
        p.size = clamp01(size);
        p.mix = clamp01(mix);
        if (!std::isfinite(wetHpfHz) || wetHpfHz <= 0.0) {
            p.wetHpfHz = 0.0;
        } else {
            p.wetHpfHz = clampValue(wetHpfHz, 10.0, 2000.0);
        }
        return p;
    }

    bool approximatelyEquals(const ReverbParameters& other, double tolerance = 1.0e-4) const noexcept {
        return std::fabs(damp - other.damp) <= tolerance &&
               std::fabs(filter - other.filter) <= tolerance &&
               std::fabs(fade - other.fade) <= tolerance &&
               std::fabs(preDelay - other.preDelay) <= tolerance &&
               std::fabs(preDelayMix - other.preDelayMix) <= tolerance &&
               std::fabs(size - other.size) <= tolerance &&
               std::fabs(mix - other.mix) <= tolerance &&
               std::fabs(wetHpfHz - other.wetHpfHz) <= tolerance;
    }
};

/// Derived acoustic values computed from Dattorro formulas for inspection/logging.
struct ReverbAcousticMetrics {
    double decay = 0.0;
    double dampingHz = 0.0;
    double inputBandwidthHz = 0.0;
    double preDelayMs = 0.0;
    double sizeFactor = 0.0;
    double wetHpfHz = 0.0;
    double earlyGain = 0.0;
    double lateGain = 0.0;
    double dryGain = 1.0;
    double wetMixGain = 0.0;
};

ReverbAcousticMetrics computeReverbAcousticMetrics(const ReverbParameters& params) noexcept;

/// Lock-free atomic state bridge for reverb parameters and click-free tank flush requests.
class ReverbDSPState {
public:
    ReverbDSPState() noexcept = default;

    void update(const ReverbParameters& parameters, bool enabled) noexcept;
    void requestFlush() noexcept;

    struct Snapshot {
        ReverbParameters parameters;
        bool enabled = false;
        uint64_t flushCounter = 0;
    };

    Snapshot loadTargets() const noexcept;

private:
    std::atomic<double> targetDamp_{0.41};
    std::atomic<double> targetFilter_{0.70};
    std::atomic<double> targetFade_{0.50};
    std::atomic<double> targetPreDelay_{0.12};
    std::atomic<double> targetPreDelayMix_{0.43};
    std::atomic<double> targetSize_{0.24};
    std::atomic<double> targetMix_{0.45};
    std::atomic<double> targetWetHpfHz_{0.0};
    std::atomic<bool> targetEnabled_{false};
    std::atomic<uint64_t> flushCounter_{0};
};

/// Zero-allocation (post-prepare) 64-bit circular delay line with power-of-two masking.
class DoubleDelayLine {
public:
    DoubleDelayLine() = default;

    void allocate(std::size_t minimumCapacity);
    void clear() noexcept;

    void writeCurrent(double sample) noexcept {
        if (!buffer_.empty()) {
            buffer_[writeIndex_] = sample;
        }
    }

    void advance() noexcept {
        writeIndex_ = (writeIndex_ + 1u) & mask_;
    }

    void push(double sample) noexcept {
        if (!buffer_.empty()) {
            buffer_[writeIndex_] = sample;
            writeIndex_ = (writeIndex_ + 1u) & mask_;
        }
    }

    double readLinear(double delaySamples) const noexcept {
        if (buffer_.empty()) {
            return 0.0;
        }
        const double maxDelay = static_cast<double>(capacity_ > 3u ? capacity_ - 3u : 0u);
        const double clamped = clampValue(delaySamples, 0.0, maxDelay);
        const std::size_t i0 = static_cast<std::size_t>(clamped);
        const double frac = clamped - static_cast<double>(i0);
        const std::size_t idx0 = (writeIndex_ - i0) & mask_;
        const std::size_t idx1 = (writeIndex_ - i0 - 1u) & mask_;
        const double y0 = buffer_[idx0];
        const double y1 = buffer_[idx1];
        return y0 + frac * (y1 - y0);
    }

    double readCubic(double delaySamples) const noexcept {
        if (buffer_.empty()) {
            return 0.0;
        }
        const double maxDelay = static_cast<double>(capacity_ > 4u ? capacity_ - 4u : 1u);
        const double clamped = clampValue(delaySamples, 1.0, maxDelay);
        const std::size_t i1 = static_cast<std::size_t>(clamped);
        const double f = clamped - static_cast<double>(i1);
        const double ym1 = buffer_[(writeIndex_ - (i1 - 1u)) & mask_];
        const double y0 = buffer_[(writeIndex_ - i1) & mask_];
        const double y1 = buffer_[(writeIndex_ - (i1 + 1u)) & mask_];
        const double y2 = buffer_[(writeIndex_ - (i1 + 2u)) & mask_];

        const double c0 = y0;
        const double c1 = 0.5 * (y1 - ym1);
        const double c2 = ym1 - 2.5 * y0 + 2.0 * y1 - 0.5 * y2;
        const double c3 = 0.5 * (y2 - ym1) + 1.5 * (y0 - y1);
        return ((c3 * f + c2) * f + c1) * f + c0;
    }

    std::size_t capacity() const noexcept { return capacity_; }

private:
    std::vector<double> buffer_;
    std::size_t capacity_ = 0;
    std::size_t mask_ = 0;
    std::size_t writeIndex_ = 0;
};

/// 64-bit Double-precision True-Stereo Jon Dattorro (1997) Plate Reverb DSP Kernel.
/// - Reference clock: 29,761 Hz, EXCURSION = 16, input diffusion = 0.750 / 0.625, decay diffusion = 0.70 / 0.50.
/// - True-stereo input path (independent L/R pre-delay, bandwidth filter, and 4-stage input diffusers) — zero mono-summing.
/// - Optional wet-path RBJ high-pass filter (TDF-II, Q = 1/sqrt(2)) applied after early+late sum and before dry/wet crossfade.
/// - All buffers pre-allocated in prepare(); zero heap allocations, locks, or syscalls inside process*().
class DattorroPlateReverbKernel {
public:
    static constexpr double kReferenceSampleRate = 29761.0;
    static constexpr double kMaxSupportedSampleRate = 384000.0;
    static constexpr double kReferenceExcursion = 16.0;
    static constexpr double kMaxPreDelaySeconds = 0.120;
    static constexpr double kMinSizeFactor = 0.40;
    static constexpr double kMaxSizeFactor = 1.35;

    static constexpr double kInputDiffusion1 = 0.750;
    static constexpr double kInputDiffusion2 = 0.625;
    static constexpr double kDecayDiffusion1 = 0.70;
    static constexpr double kDecayDiffusion2 = 0.50;

    DattorroPlateReverbKernel() = default;

    /// Allocates all delay lines up to `maxSampleRate` (defaulting to current `sampleRate` when higher)
    /// and configures internal filter/smoother coefficients. Safe to call off the audio thread.
    void prepare(double sampleRate, int maxFrames = 0, double maxSampleRate = 48000.0);

    /// Reconfigures sample-rate dependent constants without reallocating (clamped to prepared capacity).
    void configure(double sampleRate) noexcept;

    void snapToTargets(const ReverbParameters& parameters, bool enabled, uint64_t flushCounter) noexcept;

    /// Immediately clears all delay lines, filter states, and LFO state.
    void clearAllBuffersAndFilters() noexcept;

    /// Convenience alias for hard reset (e.g., track change or seek when click-free fade is unnecessary).
    void reset() noexcept { clearAllBuffersAndFilters(); }

    /// Triggers a click-free ~4 ms tank drain on the next audio block (preserving new-track transients).
    void requestFlush() noexcept;

    void processStereoInPlace(
        float* left,
        float* right,
        int frameCount,
        const ReverbParameters& targetParameters,
        bool enabled,
        uint64_t flushCounter
    ) noexcept;

    void processInterleavedStereoInPlace(
        float* interleaved,
        int frameCount,
        const ReverbParameters& targetParameters,
        bool enabled,
        uint64_t flushCounter
    ) noexcept;

    void processMonoInPlace(
        float* mono,
        int frameCount,
        const ReverbParameters& targetParameters,
        bool enabled,
        uint64_t flushCounter
    ) noexcept;

    bool isPrepared() const noexcept { return prepared_; }
    double sampleRate() const noexcept { return sampleRate_; }
    bool isTankDirty() const noexcept { return isTankDirty_; }

private:
    bool prepareBlock(
        int frameCount,
        const ReverbParameters& targetParameters,
        bool enabled,
        uint64_t flushCounter
    ) noexcept;

    void stepSample(
        double dryL,
        double dryR,
        const ReverbParameters& targetParameters,
        double targetMix,
        double& outL,
        double& outR
    ) noexcept;

    double processInputDiffusersL(double x, double l1, double l2, double l3, double l4) noexcept;
    double processInputDiffusersR(double x, double l1, double l2, double l3, double l4) noexcept;

    double processAllpassLinear(DoubleDelayLine& line, double input, double delaySamples, double coeff) noexcept;
    double processAllpassCubic(DoubleDelayLine& line, double input, double delaySamples, double coeff) noexcept;

    // Pre-delay lines (true-stereo L/R)
    DoubleDelayLine preDelayL_;
    DoubleDelayLine preDelayR_;

    // Input diffusion cascades (independent L/R — NO mono-summing)
    DoubleDelayLine inApL1_;
    DoubleDelayLine inApL2_;
    DoubleDelayLine inApL3_;
    DoubleDelayLine inApL4_;

    DoubleDelayLine inApR1_;
    DoubleDelayLine inApR2_;
    DoubleDelayLine inApR3_;
    DoubleDelayLine inApR4_;

    // Cross-coupled figure-8 tank branches
    DoubleDelayLine tank0Ap1_;
    DoubleDelayLine tank0D1_;
    DoubleDelayLine tank0Ap2_;
    DoubleDelayLine tank0D2_;

    DoubleDelayLine tank1Ap1_;
    DoubleDelayLine tank1D1_;
    DoubleDelayLine tank1Ap2_;
    DoubleDelayLine tank1D2_;

    // One-pole filter states (64-bit double)
    double bwStateL_ = 0.0;
    double bwStateR_ = 0.0;
    double dampState0_ = 0.0;
    double dampState1_ = 0.0;

    // Wet-only RBJ high-pass filter (64-bit double TDF-II, Q = 1/sqrt(2))
    RBJBiquadCoefficients wetHpfCoeffs_ = RBJBiquadCoefficients::identity();
    BiquadTDF2State wetHpfStateL_{};
    BiquadTDF2State wetHpfStateR_{};
    double lastWetHpfHz_ = -1.0;

    // Sample-rate & modulation state
    bool prepared_ = false;
    double allocatedMaxSampleRate_ = 48000.0;
    double sampleRate_ = 48000.0;
    double rateScale_ = 48000.0 / kReferenceSampleRate;
    double excursionScaled_ = kReferenceExcursion * (48000.0 / kReferenceSampleRate);
    double inApLen1_ = 1.0;
    double inApLen2_ = 1.0;
    double inApLen3_ = 1.0;
    double inApLen4_ = 1.0;
    double lfoPhase_ = 0.0;
    double lfoPhaseIncrement_ = 0.85 / 48000.0;
    double lfoSin_ = 0.0;
    double lfoCos_ = 1.0;
    double lfoSinInc_ = 0.0;
    double lfoCosInc_ = 1.0;

    // Cached transcendental coefficients (invalidated via NaN on configure)
    double lastBwFilter_ = std::numeric_limits<double>::quiet_NaN();
    double cachedBwPole_ = 0.0;
    double lastFadeVal_ = std::numeric_limits<double>::quiet_NaN();
    double cachedDecay_ = 0.0;
    double lastDampVal_ = std::numeric_limits<double>::quiet_NaN();
    double cachedDampPole_ = 0.0;
    double lastMixVal_ = std::numeric_limits<double>::quiet_NaN();
    double cachedDryGain_ = 1.0;
    double cachedWetMixGain_ = 0.0;

    // Parameter smoothing state
    double currentDamp_ = 0.41;
    double currentFilter_ = 0.70;
    double currentFade_ = 0.50;
    double currentPreDelay_ = 0.12;
    double currentPreDelayMix_ = 0.43;
    double currentSize_ = 0.24;
    double currentMix_ = 0.0;

    double fastSmoothCoeff_ = 0.0;
    double delaySmoothCoeff_ = 0.0;

    // Lock-free click-free tank flush state
    uint64_t lastObservedFlushCounter_ = 0;
    int flushTotalSamples_ = 192; // ~4 ms @ 48 kHz
    int flushRemainingSamples_ = 0;
    int idleClearThresholdSamples_ = 24000; // ~500 ms @ 48 kHz
    int silentTailSamples_ = 0;
    bool isTankDirty_ = false;
};

} // namespace booming::dsp
