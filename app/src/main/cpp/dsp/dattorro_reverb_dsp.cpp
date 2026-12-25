#include "dattorro_reverb_dsp.h"

#include <algorithm>
#include <limits>

namespace booming::dsp {

namespace {

constexpr std::array<double, 4> kInApLengths = {142.0, 107.0, 379.0, 277.0};

// Branch 0 (Right) & Branch 1 (Left) Dattorro 1997 tank lengths at 29,761 Hz
constexpr double kTank0Ap1 = 672.0;
constexpr double kTank0D1 = 4453.0;
constexpr double kTank0Ap2 = 1800.0;
constexpr double kTank0D2 = 3720.0;

constexpr double kTank1Ap1 = 908.0;
constexpr double kTank1D1 = 4217.0;
constexpr double kTank1Ap2 = 2656.0;
constexpr double kTank1D2 = 3163.0;

constexpr std::size_t nextPow2AtLeast(std::size_t n) noexcept {
    std::size_t pow2 = 64u;
    const std::size_t target = std::max<std::size_t>(64u, n);
    while (pow2 < target) {
        pow2 <<= 1u;
    }
    return pow2;
}

} // namespace

ReverbAcousticMetrics computeReverbAcousticMetrics(const ReverbParameters& rawParams) noexcept {
    const ReverbParameters p = rawParams.sanitized();
    ReverbAcousticMetrics m;
    m.decay = 0.15 + 0.81 * std::pow(p.fade, 0.75);
    m.dampingHz = 18000.0 * std::pow(800.0 / 18000.0, p.damp);
    m.inputBandwidthHz = 500.0 * std::pow(20000.0 / 500.0, p.filter);
    m.preDelayMs = p.preDelay * DattorroPlateReverbKernel::kMaxPreDelaySeconds * 1000.0;
    m.sizeFactor = DattorroPlateReverbKernel::kMinSizeFactor +
                   (DattorroPlateReverbKernel::kMaxSizeFactor - DattorroPlateReverbKernel::kMinSizeFactor) * p.size;
    m.wetHpfHz = p.wetHpfHz;
    m.earlyGain = 0.45 * p.preDelayMix;
    m.lateGain = 0.60 * (1.0 - 0.25 * p.preDelayMix);
    const double mixAngle = 0.5 * kPi * p.mix;
    m.dryGain = std::cos(mixAngle);
    m.wetMixGain = std::sin(mixAngle);
    return m;
}

// MARK: - ReverbDSPState

void ReverbDSPState::update(const ReverbParameters& parameters, bool enabled) noexcept {
    const ReverbParameters p = parameters.sanitized();
    targetDamp_.store(p.damp, std::memory_order_relaxed);
    targetFilter_.store(p.filter, std::memory_order_relaxed);
    targetFade_.store(p.fade, std::memory_order_relaxed);
    targetPreDelay_.store(p.preDelay, std::memory_order_relaxed);
    targetPreDelayMix_.store(p.preDelayMix, std::memory_order_relaxed);
    targetSize_.store(p.size, std::memory_order_relaxed);
    targetMix_.store(p.mix, std::memory_order_relaxed);
    targetWetHpfHz_.store(p.wetHpfHz, std::memory_order_relaxed);
    targetEnabled_.store(enabled, std::memory_order_relaxed);
}

void ReverbDSPState::requestFlush() noexcept {
    flushCounter_.fetch_add(1u, std::memory_order_release);
}

ReverbDSPState::Snapshot ReverbDSPState::loadTargets() const noexcept {
    Snapshot s;
    s.parameters.damp = targetDamp_.load(std::memory_order_relaxed);
    s.parameters.filter = targetFilter_.load(std::memory_order_relaxed);
    s.parameters.fade = targetFade_.load(std::memory_order_relaxed);
    s.parameters.preDelay = targetPreDelay_.load(std::memory_order_relaxed);
    s.parameters.preDelayMix = targetPreDelayMix_.load(std::memory_order_relaxed);
    s.parameters.size = targetSize_.load(std::memory_order_relaxed);
    s.parameters.mix = targetMix_.load(std::memory_order_relaxed);
    s.parameters.wetHpfHz = targetWetHpfHz_.load(std::memory_order_relaxed);
    s.enabled = targetEnabled_.load(std::memory_order_relaxed);
    s.flushCounter = flushCounter_.load(std::memory_order_acquire);
    return s;
}

// MARK: - DoubleDelayLine

void DoubleDelayLine::allocate(std::size_t minimumCapacity) {
    capacity_ = nextPow2AtLeast(minimumCapacity);
    mask_ = capacity_ - 1u;
    buffer_.assign(capacity_, 0.0);
    writeIndex_ = 0u;
}

void DoubleDelayLine::clear() noexcept {
    if (!buffer_.empty()) {
        std::fill(buffer_.begin(), buffer_.end(), 0.0);
    }
    writeIndex_ = 0u;
}

// MARK: - DattorroPlateReverbKernel

void DattorroPlateReverbKernel::prepare(double sampleRate, int /*maxFrames*/, double maxSampleRate) {
    const double safeSR = (std::isfinite(sampleRate) && sampleRate > 0.0)
        ? clampValue(sampleRate, 8000.0, kMaxSupportedSampleRate)
        : 48000.0;
    const double safeMaxSR = (std::isfinite(maxSampleRate) && maxSampleRate > 0.0)
        ? clampValue(std::max(safeSR, maxSampleRate), 8000.0, kMaxSupportedSampleRate)
        : safeSR;

    const double maxRateScale = safeMaxSR / kReferenceSampleRate;
    const double maxExcursion = std::ceil(kReferenceExcursion * maxRateScale);
    constexpr std::size_t kPad = 32u;

    const std::size_t preDelayCap =
        static_cast<std::size_t>(std::ceil(kMaxPreDelaySeconds * safeMaxSR)) + kPad;
    preDelayL_.allocate(preDelayCap);
    preDelayR_.allocate(preDelayCap);

    auto inCap = [maxRateScale](double refLen) -> std::size_t {
        return static_cast<std::size_t>(std::ceil(refLen * maxRateScale)) + kPad;
    };
    inApL1_.allocate(inCap(kInApLengths[0]));
    inApL2_.allocate(inCap(kInApLengths[1]));
    inApL3_.allocate(inCap(kInApLengths[2]));
    inApL4_.allocate(inCap(kInApLengths[3]));

    inApR1_.allocate(inCap(kInApLengths[0]));
    inApR2_.allocate(inCap(kInApLengths[1]));
    inApR3_.allocate(inCap(kInApLengths[2]));
    inApR4_.allocate(inCap(kInApLengths[3]));

    auto tankCap = [maxRateScale, maxExcursion](double refLen) -> std::size_t {
        return static_cast<std::size_t>(std::ceil(refLen * maxRateScale * kMaxSizeFactor + maxExcursion)) + kPad;
    };
    tank0Ap1_.allocate(tankCap(kTank0Ap1));
    tank0D1_.allocate(tankCap(kTank0D1));
    tank0Ap2_.allocate(tankCap(kTank0Ap2));
    tank0D2_.allocate(tankCap(kTank0D2));

    tank1Ap1_.allocate(tankCap(kTank1Ap1));
    tank1D1_.allocate(tankCap(kTank1D1));
    tank1Ap2_.allocate(tankCap(kTank1Ap2));
    tank1D2_.allocate(tankCap(kTank1D2));

    allocatedMaxSampleRate_ = safeMaxSR;
    prepared_ = true;
    sampleRate_ = 0.0; // Force full buffer/filter reset in configure()
    configure(safeSR);
}

void DattorroPlateReverbKernel::configure(double sampleRate) noexcept {
    const double ceilingSR = prepared_ ? allocatedMaxSampleRate_ : kMaxSupportedSampleRate;
    const double clampedSR = (std::isfinite(sampleRate) && sampleRate > 0.0)
        ? clampValue(sampleRate, 8000.0, ceilingSR)
        : 48000.0;
    const bool rateChanged = std::fabs(clampedSR - sampleRate_) > 1.0;

    sampleRate_ = clampedSR;
    rateScale_ = clampedSR / kReferenceSampleRate;
    excursionScaled_ = kReferenceExcursion * rateScale_;
    inApLen1_ = std::max(1.0, std::round(kInApLengths[0] * rateScale_));
    inApLen2_ = std::max(1.0, std::round(kInApLengths[1] * rateScale_));
    inApLen3_ = std::max(1.0, std::round(kInApLengths[2] * rateScale_));
    inApLen4_ = std::max(1.0, std::round(kInApLengths[3] * rateScale_));

    lfoPhaseIncrement_ = 0.85 / clampedSR;
    const double incAngle = kTwoPi * lfoPhaseIncrement_;
    lfoSinInc_ = std::sin(incAngle);
    lfoCosInc_ = std::cos(incAngle);

    lastBwFilter_ = std::numeric_limits<double>::quiet_NaN();
    lastFadeVal_ = std::numeric_limits<double>::quiet_NaN();
    lastDampVal_ = std::numeric_limits<double>::quiet_NaN();
    lastMixVal_ = std::numeric_limits<double>::quiet_NaN();
    lastWetHpfHz_ = -1.0;

    fastSmoothCoeff_ = 1.0 - std::exp(-1.0 / (0.005 * clampedSR));
    delaySmoothCoeff_ = 1.0 - std::exp(-1.0 / (0.020 * clampedSR));
    flushTotalSamples_ = clampValue(static_cast<int>(std::llround(0.004 * clampedSR)), 32, 2048);
    // 500 ms of continuous near-silence exceeds max pre-delay (120 ms) + max tank delay (~202 ms).
    idleClearThresholdSamples_ = clampValue(static_cast<int>(std::llround(0.500 * clampedSR)), 2048, 192000);

    if (rateChanged) {
        clearAllBuffersAndFilters();
    }
}

void DattorroPlateReverbKernel::snapToTargets(
    const ReverbParameters& parameters,
    bool enabled,
    uint64_t flushCounter
) noexcept {
    const ReverbParameters p = parameters.sanitized();
    currentDamp_ = p.damp;
    currentFilter_ = p.filter;
    currentFade_ = p.fade;
    currentPreDelay_ = p.preDelay;
    currentPreDelayMix_ = p.preDelayMix;
    currentSize_ = p.size;
    currentMix_ = enabled ? p.mix : 0.0;
    lastObservedFlushCounter_ = flushCounter;
    flushRemainingSamples_ = 0;

    if (p.wetHpfHz <= 0.0) {
        wetHpfCoeffs_ = RBJBiquadCoefficients::identity();
        wetHpfStateL_.reset();
        wetHpfStateR_.reset();
        lastWetHpfHz_ = 0.0;
    } else {
        wetHpfCoeffs_ = computeRBJBiquad(
            FilterType::HighPass,
            p.wetHpfHz,
            0.0,
            kInvSqrt2,
            sampleRate_,
            true
        );
        lastWetHpfHz_ = p.wetHpfHz;
    }
}

void DattorroPlateReverbKernel::clearAllBuffersAndFilters() noexcept {
    preDelayL_.clear();
    preDelayR_.clear();

    inApL1_.clear();
    inApL2_.clear();
    inApL3_.clear();
    inApL4_.clear();

    inApR1_.clear();
    inApR2_.clear();
    inApR3_.clear();
    inApR4_.clear();

    tank0Ap1_.clear();
    tank0D1_.clear();
    tank0Ap2_.clear();
    tank0D2_.clear();

    tank1Ap1_.clear();
    tank1D1_.clear();
    tank1Ap2_.clear();
    tank1D2_.clear();

    bwStateL_ = 0.0;
    bwStateR_ = 0.0;
    dampState0_ = 0.0;
    dampState1_ = 0.0;

    wetHpfStateL_.reset();
    wetHpfStateR_.reset();

    lfoPhase_ = 0.0;
    lfoSin_ = 0.0;
    lfoCos_ = 1.0;
    flushRemainingSamples_ = 0;
    silentTailSamples_ = 0;
    isTankDirty_ = false;
}

void DattorroPlateReverbKernel::requestFlush() noexcept {
    flushRemainingSamples_ = isTankDirty_ ? flushTotalSamples_ : 0;
}

void DattorroPlateReverbKernel::processStereoInPlace(
    float* left,
    float* right,
    int frameCount,
    const ReverbParameters& targetParameters,
    bool enabled,
    uint64_t flushCounter
) noexcept {
    if (!prepared_ || left == nullptr || right == nullptr) {
        return;
    }
    const ReverbParameters p = targetParameters.sanitized();
    if (!prepareBlock(frameCount, p, enabled, flushCounter)) {
        return;
    }
    if (!isTankDirty_ && flushRemainingSamples_ == 0) {
        bool allSilent = true;
        for (int i = 0; i < frameCount; ++i) {
            if (std::fabs(left[i]) > 1.0e-9f || std::fabs(right[i]) > 1.0e-9f) {
                allSilent = false;
                break;
            }
        }
        if (allSilent) {
            return;
        }
    }
    const double targetMix = enabled ? p.mix : 0.0;

    for (int i = 0; i < frameCount; ++i) {
        const double dryL = static_cast<double>(left[i]);
        const double dryR = static_cast<double>(right[i]);
        double outL = dryL;
        double outR = dryR;
        stepSample(dryL, dryR, p, targetMix, outL, outR);
        left[i] = std::isfinite(outL) ? static_cast<float>(outL) : left[i];
        right[i] = std::isfinite(outR) ? static_cast<float>(outR) : right[i];
    }
}

void DattorroPlateReverbKernel::processInterleavedStereoInPlace(
    float* interleaved,
    int frameCount,
    const ReverbParameters& targetParameters,
    bool enabled,
    uint64_t flushCounter
) noexcept {
    if (!prepared_ || interleaved == nullptr) {
        return;
    }
    const ReverbParameters p = targetParameters.sanitized();
    if (!prepareBlock(frameCount, p, enabled, flushCounter)) {
        return;
    }
    if (!isTankDirty_ && flushRemainingSamples_ == 0) {
        bool allSilent = true;
        for (int i = 0; i < frameCount; ++i) {
            const int idx = i * 2;
            if (std::fabs(interleaved[idx]) > 1.0e-9f || std::fabs(interleaved[idx + 1]) > 1.0e-9f) {
                allSilent = false;
                break;
            }
        }
        if (allSilent) {
            return;
        }
    }
    const double targetMix = enabled ? p.mix : 0.0;

    for (int i = 0; i < frameCount; ++i) {
        const int idx = i * 2;
        const double dryL = static_cast<double>(interleaved[idx]);
        const double dryR = static_cast<double>(interleaved[idx + 1]);
        double outL = dryL;
        double outR = dryR;
        stepSample(dryL, dryR, p, targetMix, outL, outR);
        interleaved[idx] = std::isfinite(outL) ? static_cast<float>(outL) : interleaved[idx];
        interleaved[idx + 1] = std::isfinite(outR) ? static_cast<float>(outR) : interleaved[idx + 1];
    }
}

void DattorroPlateReverbKernel::processMonoInPlace(
    float* mono,
    int frameCount,
    const ReverbParameters& targetParameters,
    bool enabled,
    uint64_t flushCounter
) noexcept {
    if (!prepared_ || mono == nullptr) {
        return;
    }
    const ReverbParameters p = targetParameters.sanitized();
    if (!prepareBlock(frameCount, p, enabled, flushCounter)) {
        return;
    }
    if (!isTankDirty_ && flushRemainingSamples_ == 0) {
        bool allSilent = true;
        for (int i = 0; i < frameCount; ++i) {
            if (std::fabs(mono[i]) > 1.0e-9f) {
                allSilent = false;
                break;
            }
        }
        if (allSilent) {
            return;
        }
    }
    const double targetMix = enabled ? p.mix : 0.0;

    for (int i = 0; i < frameCount; ++i) {
        const double dry = static_cast<double>(mono[i]);
        double outL = dry;
        double outR = dry;
        stepSample(dry, dry, p, targetMix, outL, outR);
        const double mixed = 0.5 * (outL + outR);
        mono[i] = std::isfinite(mixed) ? static_cast<float>(mixed) : mono[i];
    }
}

bool DattorroPlateReverbKernel::prepareBlock(
    int frameCount,
    const ReverbParameters& targetParameters,
    bool enabled,
    uint64_t flushCounter
) noexcept {
    if (frameCount <= 0) {
        return false;
    }

    if (flushCounter != lastObservedFlushCounter_) {
        lastObservedFlushCounter_ = flushCounter;
        flushRemainingSamples_ = isTankDirty_ ? flushTotalSamples_ : 0;
    }

    const double targetMix = enabled ? targetParameters.mix : 0.0;

    // Fast bit-exact bypass path: disabled/zero-mix, smoothed down, and no flush in progress.
    if (targetMix <= 1.0e-7 && currentMix_ <= 1.0e-7 && flushRemainingSamples_ == 0) {
        currentMix_ = 0.0;
        if (!enabled && isTankDirty_) {
            clearAllBuffersAndFilters();
        }
        return false;
    }

    // Update wet HPF coefficients on the block boundary only when cutoff changes.
    const double hpfHz = targetParameters.wetHpfHz;
    if (std::fabs(hpfHz - lastWetHpfHz_) > 1.0e-6) {
        if (hpfHz <= 0.0) {
            wetHpfCoeffs_ = RBJBiquadCoefficients::identity();
            wetHpfStateL_.reset();
            wetHpfStateR_.reset();
            lastWetHpfHz_ = 0.0;
        } else {
            wetHpfCoeffs_ = computeRBJBiquad(
                FilterType::HighPass,
                hpfHz,
                0.0,
                kInvSqrt2,
                sampleRate_,
                true
            );
            lastWetHpfHz_ = hpfHz;
        }
    }

    return true;
}

void DattorroPlateReverbKernel::stepSample(
    double dryL,
    double dryR,
    const ReverbParameters& targetParameters,
    double targetMix,
    double& outL,
    double& outR
) noexcept {
    const double rScale = rateScale_;
    const double fastAlpha = fastSmoothCoeff_;
    const double delayAlpha = delaySmoothCoeff_;

    // Smooth all 7 parameters to eliminate zipper noise & clicks.
    currentDamp_ += fastAlpha * (targetParameters.damp - currentDamp_);
    currentFilter_ += fastAlpha * (targetParameters.filter - currentFilter_);
    currentFade_ += fastAlpha * (targetParameters.fade - currentFade_);
    currentPreDelayMix_ += fastAlpha * (targetParameters.preDelayMix - currentPreDelayMix_);
    currentMix_ += fastAlpha * (targetMix - currentMix_);
    currentPreDelay_ += delayAlpha * (targetParameters.preDelay - currentPreDelay_);
    currentSize_ += delayAlpha * (targetParameters.size - currentSize_);

    const bool isFlushing = flushRemainingSamples_ > 0;
    const double flushGain = isFlushing
        ? static_cast<double>(flushRemainingSamples_) / static_cast<double>(flushTotalSamples_)
        : 1.0;

    // While flushing the old tail, mute new excitation into the tank so the new track's
    // initial transients don't get erased when buffers are zeroed at the end of the fade-out.
    const double exciteL = isFlushing ? 0.0 : dryL;
    const double exciteR = isFlushing ? 0.0 : dryR;

    // 1. Independent True-Stereo Pre-Delay (0 ms ... 120 ms dynamically scaled)
    const double preDelaySamples = currentPreDelay_ * kMaxPreDelaySeconds * sampleRate_;
    preDelayL_.writeCurrent(exciteL);
    preDelayR_.writeCurrent(exciteR);
    const double preL = preDelayL_.readLinear(preDelaySamples);
    const double preR = preDelayR_.readLinear(preDelaySamples);
    preDelayL_.advance();
    preDelayR_.advance();

    // 2. Sample-Rate-Invariant Input Bandwidth Filter (Filter knob: 500 Hz ... 20 kHz)
    if (!(std::fabs(currentFilter_ - lastBwFilter_) <= 1.0e-6)) {
        const double filterFc = 500.0 * std::pow(20000.0 / 500.0, currentFilter_);
        cachedBwPole_ = std::exp(-kTwoPi * std::min(filterFc, 0.45 * sampleRate_) / sampleRate_);
        lastBwFilter_ = currentFilter_;
    }
    const double bwPole = cachedBwPole_;
    bwStateL_ = (1.0 - bwPole) * preL + bwPole * bwStateL_;
    bwStateR_ = (1.0 - bwPole) * preR + bwPole * bwStateR_;
    flushDenormal(bwStateL_, kReverbDenormalThreshold);
    flushDenormal(bwStateR_, kReverbDenormalThreshold);

    // 3. Independent Left & Right 4-Stage Input Diffusion Cascades (NO mono-summing!)
    const double diffusedL = processInputDiffusersL(bwStateL_, inApLen1_, inApLen2_, inApLen3_, inApLen4_);
    const double diffusedR = processInputDiffusersR(bwStateR_, inApLen1_, inApLen2_, inApLen3_, inApLen4_);

    // 4. Dynamic Size Scaling & Quadrature LFO Modulation (rotating complex oscillator)
    const double sizeFactor = kMinSizeFactor + (kMaxSizeFactor - kMinSizeFactor) * currentSize_;
    const double tankScale = rScale * sizeFactor;

    const double curSin = lfoSin_;
    const double curCos = lfoCos_;
    lfoPhase_ += lfoPhaseIncrement_;
    if (lfoPhase_ >= 1.0) {
        lfoPhase_ -= 1.0;
        const double twoPiPhase = kTwoPi * lfoPhase_;
        lfoSin_ = std::sin(twoPiPhase);
        lfoCos_ = std::cos(twoPiPhase);
    } else {
        lfoSin_ = curSin * lfoCosInc_ + curCos * lfoSinInc_;
        lfoCos_ = curCos * lfoCosInc_ - curSin * lfoSinInc_;
    }

    // Decay gain strictly < 1.0 for unconditional stability even at Fade = 1.0, Damp = 0.0
    if (!(std::fabs(currentFade_ - lastFadeVal_) <= 1.0e-6)) {
        cachedDecay_ = 0.15 + 0.81 * std::pow(currentFade_, 0.75);
        lastFadeVal_ = currentFade_;
    }
    const double decay = cachedDecay_;

    // Tank Damping LPF cutoff (Damp 0.0 = 18 kHz bright, 1.0 = 800 Hz dark)
    if (!(std::fabs(currentDamp_ - lastDampVal_) <= 1.0e-6)) {
        const double dampFc = 18000.0 * std::pow(800.0 / 18000.0, currentDamp_);
        cachedDampPole_ = std::exp(-kTwoPi * std::min(dampFc, 0.45 * sampleRate_) / sampleRate_);
        lastDampVal_ = currentDamp_;
    }
    const double dampPole = cachedDampPole_;

    // Read cross-coupling tails from previous tick
    const double d2Len0 = kTank0D2 * tankScale;
    const double d2Len1 = kTank1D2 * tankScale;
    const double tail0 = tank0D2_.readLinear(d2Len0);
    const double tail1 = tank1D2_.readLinear(d2Len1);

    // Branch 1 (Left-driven primary branch)
    const double branch1In = diffusedL + decay * tail0;
    const double ap1Len1 = std::max(1.0, kTank1Ap1 * tankScale + excursionScaled_ * curSin);
    const double b1Ap1Out = processAllpassCubic(tank1Ap1_, branch1In, ap1Len1, -kDecayDiffusion1);
    tank1D1_.push(b1Ap1Out);
    const double d1Len1 = kTank1D1 * tankScale;
    const double b1D1Out = tank1D1_.readLinear(d1Len1);
    dampState1_ = (1.0 - dampPole) * b1D1Out + dampPole * dampState1_;
    flushDenormal(dampState1_, kReverbDenormalThreshold);
    const double b1Damped = dampState1_ * decay;
    const double ap2Len1 = kTank1Ap2 * tankScale;
    const double b1Ap2Out = processAllpassLinear(tank1Ap2_, b1Damped, ap2Len1, kDecayDiffusion2);
    tank1D2_.push(b1Ap2Out);

    // Branch 0 (Right-driven primary branch)
    const double branch0In = diffusedR + decay * tail1;
    const double ap1Len0 = std::max(1.0, kTank0Ap1 * tankScale + excursionScaled_ * curCos);
    const double b0Ap1Out = processAllpassCubic(tank0Ap1_, branch0In, ap1Len0, -kDecayDiffusion1);
    tank0D1_.push(b0Ap1Out);
    const double d1Len0 = kTank0D1 * tankScale;
    const double b0D1Out = tank0D1_.readLinear(d1Len0);
    dampState0_ = (1.0 - dampPole) * b0D1Out + dampPole * dampState0_;
    flushDenormal(dampState0_, kReverbDenormalThreshold);
    const double b0Damped = dampState0_ * decay;
    const double ap2Len0 = kTank0Ap2 * tankScale;
    const double b0Ap2Out = processAllpassLinear(tank0Ap2_, b0Damped, ap2Len0, kDecayDiffusion2);
    tank0D2_.push(b0Ap2Out);

    // 5. Dattorro 1997 Multi-Tap Stereo Output Matrix (scaled by active rate & size)
    double tankWetL = 0.0;
    tankWetL += tank1D1_.readLinear(266.0 * tankScale);
    tankWetL += tank1D1_.readLinear(2974.0 * tankScale);
    tankWetL -= tank1Ap2_.readLinear(1913.0 * tankScale);
    tankWetL += tank1D2_.readLinear(1996.0 * tankScale);
    tankWetL -= tank0D1_.readLinear(1990.0 * tankScale);
    tankWetL -= tank0Ap2_.readLinear(187.0 * tankScale);
    tankWetL -= tank0D2_.readLinear(1066.0 * tankScale);

    double tankWetR = 0.0;
    tankWetR += tank0D1_.readLinear(353.0 * tankScale);
    tankWetR += tank0D1_.readLinear(3627.0 * tankScale);
    tankWetR -= tank0Ap2_.readLinear(1228.0 * tankScale);
    tankWetR += tank0D2_.readLinear(2673.0 * tankScale);
    tankWetR -= tank1D1_.readLinear(2111.0 * tankScale);
    tankWetR -= tank1Ap2_.readLinear(335.0 * tankScale);
    tankWetR -= tank1D2_.readLinear(121.0 * tankScale);

    // Blend true-stereo pre-delayed early diffused reflections with late tank tail.
    const double earlyGain = 0.45 * currentPreDelayMix_;
    const double lateGain = 0.60 * (1.0 - 0.25 * currentPreDelayMix_);
    double wetL = (tankWetL * lateGain + diffusedL * earlyGain) * flushGain;
    double wetR = (tankWetR * lateGain + diffusedR * earlyGain) * flushGain;

    // 6. Optional wet-only RBJ high-pass filter (64-bit TDF-II, Q = 1/sqrt(2))
    //    applied after early+late sum (and flushGain) and before constant-power dry/wet crossfade.
    if (!wetHpfCoeffs_.isBypassed) {
        wetL = wetHpfStateL_.process(wetL, wetHpfCoeffs_);
        wetR = wetHpfStateR_.process(wetR, wetHpfCoeffs_);
    }

    // Constant-power Dry/Wet crossfade (preserves dry punch at low-mid Mix, 100% wet at Mix = 1.0)
    if (!(std::fabs(currentMix_ - lastMixVal_) <= 1.0e-6)) {
        const double mixAngle = 0.5 * kPi * currentMix_;
        cachedDryGain_ = std::cos(mixAngle);
        cachedWetMixGain_ = std::sin(mixAngle);
        lastMixVal_ = currentMix_;
    }
    outL = dryL * cachedDryGain_ + wetL * cachedWetMixGain_;
    outR = dryR * cachedDryGain_ + wetR * cachedWetMixGain_;

    // Only mark the tank dirty when non-silent energy enters or exits the reverb tank,
    // and auto-clear back to idle bypass once input + wet output stay near-silent
    // for idleClearThresholdSamples_ (~500 ms) so Snapdragon 625 sleeps during quiet gaps.
    const bool hasEnergy = (std::fabs(exciteL) > 1.0e-7 || std::fabs(exciteR) > 1.0e-7 ||
                            std::fabs(wetL) > 1.0e-7 || std::fabs(wetR) > 1.0e-7);
    if (hasEnergy) {
        isTankDirty_ = true;
        silentTailSamples_ = 0;
    } else if (isTankDirty_ && !isFlushing) {
        silentTailSamples_ += 1;
        if (silentTailSamples_ >= idleClearThresholdSamples_) {
            clearAllBuffersAndFilters();
        }
    }

    if (isFlushing) {
        flushRemainingSamples_ -= 1;
        if (flushRemainingSamples_ == 0) {
            clearAllBuffersAndFilters();
        }
    }
}

double DattorroPlateReverbKernel::processInputDiffusersL(
    double x,
    double l1,
    double l2,
    double l3,
    double l4
) noexcept {
    const double y1 = processAllpassLinear(inApL1_, x, l1, kInputDiffusion1);
    const double y2 = processAllpassLinear(inApL2_, y1, l2, kInputDiffusion1);
    const double y3 = processAllpassLinear(inApL3_, y2, l3, kInputDiffusion2);
    return processAllpassLinear(inApL4_, y3, l4, kInputDiffusion2);
}

double DattorroPlateReverbKernel::processInputDiffusersR(
    double x,
    double l1,
    double l2,
    double l3,
    double l4
) noexcept {
    const double y1 = processAllpassLinear(inApR1_, x, l1, kInputDiffusion1);
    const double y2 = processAllpassLinear(inApR2_, y1, l2, kInputDiffusion1);
    const double y3 = processAllpassLinear(inApR3_, y2, l3, kInputDiffusion2);
    return processAllpassLinear(inApR4_, y3, l4, kInputDiffusion2);
}

double DattorroPlateReverbKernel::processAllpassLinear(
    DoubleDelayLine& line,
    double input,
    double delaySamples,
    double coeff
) noexcept {
    const double delayed = line.readLinear(std::max(1.0, delaySamples));
    double v = input - coeff * delayed;
    flushDenormal(v, kReverbDenormalThreshold);
    line.push(v);
    return delayed + coeff * v;
}

double DattorroPlateReverbKernel::processAllpassCubic(
    DoubleDelayLine& line,
    double input,
    double delaySamples,
    double coeff
) noexcept {
    const double delayed = line.readCubic(std::max(1.0, delaySamples));
    double v = input - coeff * delayed;
    flushDenormal(v, kReverbDenormalThreshold);
    line.push(v);
    return delayed + coeff * v;
}

} // namespace booming::dsp
