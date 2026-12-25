#include "parametric_eq_dsp.h"

#include <cmath>

namespace booming::dsp {

PEQParameters PEQParameters::sanitized() const noexcept {
    PEQParameters out;
    out.eqEnabled = eqEnabled;
    out.toneEnabled = toneEnabled;
    out.eqPreampDB = PEQConstants::clampedPreampDB(eqPreampDB);
    out.bassDB = PEQConstants::clampedToneDB(bassDB);
    out.trebleDB = PEQConstants::clampedToneDB(trebleDB);
    out.bandCount = clampValue(bandCount, 0, PEQConstants::kMaxBands);
    for (int i = 0; i < out.bandCount; ++i) {
        out.bands[static_cast<std::size_t>(i)] = bands[static_cast<std::size_t>(i)].sanitized();
    }
    return out;
}

void PEQDSPState::update(const PEQParameters& parameters) noexcept {
    const PEQParameters p = parameters.sanitized();
    PEQSnapshot snap;
    snap.eqEnabled = p.eqEnabled;
    snap.toneEnabled = p.toneEnabled;
    const double preampLin = dbToLinear(p.eqPreampDB);
    snap.eqPreampLinear = std::isfinite(preampLin) ? preampLin : 1.0;
    snap.bassDB = p.bassDB;
    snap.trebleDB = p.trebleDB;
    snap.bandCount = p.bandCount;
    for (int i = 0; i < p.bandCount; ++i) {
        snap.bands[static_cast<std::size_t>(i)] = p.bands[static_cast<std::size_t>(i)];
    }
    mailbox_.publish(snap);
}

ParametricEQKernel::ParametricEQKernel() noexcept {
    prepare(48000.0, 0);
}

void ParametricEQKernel::prepare(double sampleRate, int /*maxFrames*/) noexcept {
    const double sr = (std::isfinite(sampleRate) && sampleRate > 0.0) ? sampleRate : 48000.0;
    const bool changed = std::fabs(sr - sampleRate_) > 0.5;
    sampleRate_ = sr;
    smoothCoeff_ = computeOnePoleAlpha(0.004, sr);

    recomputeAllCoefficients();
    if (changed) {
        resetFilterStates();
    }
}

void ParametricEQKernel::resetFilterStates() noexcept {
    for (auto& slot : bandSlots_) {
        slot.resetStates();
    }
    for (auto& slot : toneSlots_) {
        slot.resetStates();
    }
    currentPreampGain_ = currentSnapshot_.eqEnabled ? currentSnapshot_.eqPreampLinear : 1.0;
    currentEQMix_ = currentSnapshot_.eqEnabled ? 1.0 : 0.0;
    currentToneMix_ = currentSnapshot_.toneEnabled ? 1.0 : 0.0;
}

void ParametricEQKernel::applyParameters(const PEQParameters& parameters, bool snapSmoothing) noexcept {
    const PEQParameters p = parameters.sanitized();
    const double preampLin = dbToLinear(p.eqPreampDB);

    currentSnapshot_.eqEnabled = p.eqEnabled;
    currentSnapshot_.toneEnabled = p.toneEnabled;
    currentSnapshot_.eqPreampLinear = std::isfinite(preampLin) ? preampLin : 1.0;
    currentSnapshot_.bassDB = p.bassDB;
    currentSnapshot_.trebleDB = p.trebleDB;
    currentSnapshot_.bandCount = p.bandCount;

    for (int i = 0; i < PEQConstants::kMaxBands; ++i) {
        auto& slot = bandSlots_[static_cast<std::size_t>(i)];
        if (i < p.bandCount) {
            slot.config = p.bands[static_cast<std::size_t>(i)];
        } else {
            slot.config = PEQBand{};
        }
    }

    recomputeAllCoefficients();

    if (snapSmoothing) {
        currentPreampGain_ = p.eqEnabled ? currentSnapshot_.eqPreampLinear : 1.0;
        currentEQMix_ = p.eqEnabled ? 1.0 : 0.0;
        currentToneMix_ = p.toneEnabled ? 1.0 : 0.0;
    }
}

void ParametricEQKernel::syncFromState(const PEQDSPState& state) noexcept {
    if (state.tryReadUpdate(lastAppliedGeneration_, currentSnapshot_)) {
        const int count = clampValue(currentSnapshot_.bandCount, 0, PEQConstants::kMaxBands);
        for (int i = 0; i < PEQConstants::kMaxBands; ++i) {
            auto& slot = bandSlots_[static_cast<std::size_t>(i)];
            if (i < count) {
                slot.config = currentSnapshot_.bands[static_cast<std::size_t>(i)];
            } else {
                slot.config = PEQBand{};
            }
        }
        recomputeAllCoefficients();
    }
}

void ParametricEQKernel::snapToState(const PEQDSPState& state) noexcept {
    (void)state.tryReadUpdate(lastAppliedGeneration_, currentSnapshot_);
    const int count = clampValue(currentSnapshot_.bandCount, 0, PEQConstants::kMaxBands);
    for (int i = 0; i < PEQConstants::kMaxBands; ++i) {
        auto& slot = bandSlots_[static_cast<std::size_t>(i)];
        if (i < count) {
            slot.config = currentSnapshot_.bands[static_cast<std::size_t>(i)];
        } else {
            slot.config = PEQBand{};
        }
    }
    recomputeAllCoefficients();
    resetFilterStates();
}

void ParametricEQKernel::recomputeAllCoefficients() noexcept {
    const double sr = sampleRate_;
    const int count = clampValue(currentSnapshot_.bandCount, 0, PEQConstants::kMaxBands);

    int activeCount = 0;
    bool anyMidSide = false;
    bool anyStereoOrLR = false;

    for (int i = 0; i < PEQConstants::kMaxBands; ++i) {
        auto& slot = bandSlots_[static_cast<std::size_t>(i)];
        if (i < count) {
            const auto& cfg = slot.config;
            const RBJBiquadCoefficients coeffs = computeRBJBiquad(
                cfg.type,
                cfg.freqHz,
                cfg.gainDB,
                cfg.q,
                sr,
                cfg.enabled,
                PEQConstants::kMinFreqHz,
                PEQConstants::kMinQ,
                PEQConstants::kMaxQ,
                PEQConstants::kMinGainDB,
                PEQConstants::kMaxGainDB
            );
            slot.coeffs = coeffs;
            slot.routing = cfg.routing;
            if (!coeffs.isBypassed) {
                activeBandIndices_[static_cast<std::size_t>(activeCount)] = i;
                ++activeCount;
                if (cfg.routing == PEQChannelRouting::Mid || cfg.routing == PEQChannelRouting::Side) {
                    anyMidSide = true;
                } else {
                    anyStereoOrLR = true;
                }
            } else {
                slot.resetStates();
            }
        } else {
            slot.coeffs = RBJBiquadCoefficients::identity();
            slot.routing = PEQChannelRouting::Stereo;
            slot.resetStates();
        }
    }

    activeBandCount_ = activeCount;
    hasActiveMidSideBand_ = anyMidSide;
    hasActiveStereoOrLRBand_ = anyStereoOrLR;

    // Independent Tone shelves: Bass @ 100 Hz low shelf, Treble @ 10 kHz high shelf (Q = 0.7071).
    const RBJBiquadCoefficients bassCoeffs = computeRBJBiquad(
        FilterType::LowShelf,
        PEQConstants::kBassShelfFreqHz,
        currentSnapshot_.bassDB,
        PEQConstants::kToneShelfQ,
        sr,
        std::fabs(currentSnapshot_.bassDB) > 1.0e-6,
        PEQConstants::kMinFreqHz,
        PEQConstants::kMinQ,
        PEQConstants::kMaxQ,
        PEQConstants::kMinGainDB,
        PEQConstants::kMaxGainDB
    );
    toneSlots_[0].coeffs = bassCoeffs;
    toneSlots_[0].routing = PEQChannelRouting::Stereo;
    if (bassCoeffs.isBypassed) {
        toneSlots_[0].resetStates();
    }

    const RBJBiquadCoefficients trebleCoeffs = computeRBJBiquad(
        FilterType::HighShelf,
        PEQConstants::kTrebleShelfFreqHz,
        currentSnapshot_.trebleDB,
        PEQConstants::kToneShelfQ,
        sr,
        std::fabs(currentSnapshot_.trebleDB) > 1.0e-6,
        PEQConstants::kMinFreqHz,
        PEQConstants::kMinQ,
        PEQConstants::kMaxQ,
        PEQConstants::kMinGainDB,
        PEQConstants::kMaxGainDB
    );
    toneSlots_[1].coeffs = trebleCoeffs;
    toneSlots_[1].routing = PEQChannelRouting::Stereo;
    if (trebleCoeffs.isBypassed) {
        toneSlots_[1].resetStates();
    }
}

void ParametricEQKernel::processStereoInPlace(float* left, float* right, int frameCount) noexcept {
    if (left == nullptr || right == nullptr || frameCount <= 0) {
        return;
    }
    float* channels[2] = {left, right};
    processInPlace(channels, 2, 0, frameCount);
}

void ParametricEQKernel::processInPlace(
    float* const* channels,
    int channelCount,
    int offset,
    int frameCount
) noexcept {
    if (channels == nullptr || channelCount <= 0 || frameCount <= 0) {
        return;
    }

    const double targetEQMix = currentSnapshot_.eqEnabled ? 1.0 : 0.0;
    const double targetToneMix = currentSnapshot_.toneEnabled ? 1.0 : 0.0;
    const double targetPreamp = currentSnapshot_.eqEnabled ? currentSnapshot_.eqPreampLinear : 1.0;

    const bool eqActive = targetEQMix > 0.0 || currentEQMix_ > 1.0e-6 ||
                          std::fabs(currentPreampGain_ - 1.0) > 1.0e-6;
    const bool bassActive = !toneSlots_[0].coeffs.isBypassed;
    const bool trebleActive = !toneSlots_[1].coeffs.isBypassed;
    const bool toneActive = (bassActive || trebleActive) &&
                            (targetToneMix > 0.0 || currentToneMix_ > 1.0e-6);

    // Bit-exact fast path when both PEQ and Tone are fully bypassed and settled.
    if (!eqActive && !toneActive) {
        currentPreampGain_ = 1.0;
        currentEQMix_ = 0.0;
        currentToneMix_ = 0.0;
        return;
    }

    const double sc = smoothCoeff_;
    const int nBands = activeBandCount_;
    const bool doMidSide = (channelCount == 2) && hasActiveMidSideBand_ && (nBands > 0);

    if (channelCount == 2) {
        float* lPtr = channels[0] + offset;
        float* rPtr = channels[1] + offset;

        for (int i = 0; i < frameCount; ++i) {
            currentPreampGain_ += sc * (targetPreamp - currentPreampGain_);
            currentEQMix_ += sc * (targetEQMix - currentEQMix_);
            currentToneMix_ += sc * (targetToneMix - currentToneMix_);

            double l = static_cast<double>(lPtr[i]);
            double r = static_cast<double>(rPtr[i]);

            // 1. Parametric EQ stage (with Preamp & optional M/S routing)
            if (eqActive) {
                const double dryL = l;
                const double dryR = r;
                double wetL = dryL * currentPreampGain_;
                double wetR = dryR * currentPreampGain_;

                if (nBands > 0) {
                    if (hasActiveStereoOrLRBand_) {
                        for (int k = 0; k < nBands; ++k) {
                            const int idx = activeBandIndices_[static_cast<std::size_t>(k)];
                            auto& slot = bandSlots_[static_cast<std::size_t>(idx)];
                            if (slot.routing == PEQChannelRouting::Stereo) {
                                wetL = slot.states[0].process(wetL, slot.coeffs);
                                wetR = slot.states[1].process(wetR, slot.coeffs);
                            } else if (slot.routing == PEQChannelRouting::Left) {
                                wetL = slot.states[0].process(wetL, slot.coeffs);
                            } else if (slot.routing == PEQChannelRouting::Right) {
                                wetR = slot.states[1].process(wetR, slot.coeffs);
                            }
                        }
                    }

                    // Run M/S matrix ONLY when at least one Mid/Side band is active.
                    if (doMidSide) {
                        double m = 0.5 * (wetL + wetR);
                        double s = 0.5 * (wetL - wetR);
                        for (int k = 0; k < nBands; ++k) {
                            const int idx = activeBandIndices_[static_cast<std::size_t>(k)];
                            auto& slot = bandSlots_[static_cast<std::size_t>(idx)];
                            if (slot.routing == PEQChannelRouting::Mid) {
                                m = slot.states[0].process(m, slot.coeffs);
                            } else if (slot.routing == PEQChannelRouting::Side) {
                                s = slot.states[1].process(s, slot.coeffs);
                            }
                        }
                        wetL = m + s;
                        wetR = m - s;
                    }
                }

                l = dryL + currentEQMix_ * (wetL - dryL);
                r = dryR + currentEQMix_ * (wetR - dryR);
            }

            // 2. Independent Tone stage (100 Hz Low Shelf + 10 kHz High Shelf)
            if (toneActive) {
                const double dryL = l;
                const double dryR = r;
                double wetL = dryL;
                double wetR = dryR;

                if (bassActive) {
                    wetL = toneSlots_[0].states[0].process(wetL, toneSlots_[0].coeffs);
                    wetR = toneSlots_[0].states[1].process(wetR, toneSlots_[0].coeffs);
                }
                if (trebleActive) {
                    wetL = toneSlots_[1].states[0].process(wetL, toneSlots_[1].coeffs);
                    wetR = toneSlots_[1].states[1].process(wetR, toneSlots_[1].coeffs);
                }

                l = dryL + currentToneMix_ * (wetL - dryL);
                r = dryR + currentToneMix_ * (wetR - dryR);
            }

            lPtr[i] = static_cast<float>(std::isfinite(l) ? l : 0.0);
            rPtr[i] = static_cast<float>(std::isfinite(r) ? r : 0.0);
        }
    } else {
        const int safeCh = std::min(channelCount, PEQConstants::kMaxChannels);
        for (int i = 0; i < frameCount; ++i) {
            currentPreampGain_ += sc * (targetPreamp - currentPreampGain_);
            currentEQMix_ += sc * (targetEQMix - currentEQMix_);
            currentToneMix_ += sc * (targetToneMix - currentToneMix_);

            for (int c = 0; c < safeCh; ++c) {
                float* ptr = channels[c] + offset;
                double x = static_cast<double>(ptr[i]);

                if (eqActive) {
                    const double dry = x;
                    double wet = dry * currentPreampGain_;
                    for (int k = 0; k < nBands; ++k) {
                        const int idx = activeBandIndices_[static_cast<std::size_t>(k)];
                        auto& slot = bandSlots_[static_cast<std::size_t>(idx)];
                        const auto r = slot.routing;
                        if (r == PEQChannelRouting::Stereo || r == PEQChannelRouting::Mid ||
                            (r == PEQChannelRouting::Left && c == 0) ||
                            (r == PEQChannelRouting::Right && c == 1)) {
                            wet = slot.states[static_cast<std::size_t>(c)].process(wet, slot.coeffs);
                        }
                    }
                    x = dry + currentEQMix_ * (wet - dry);
                }

                if (toneActive) {
                    const double dry = x;
                    double wet = dry;
                    if (bassActive) {
                        wet = toneSlots_[0].states[static_cast<std::size_t>(c)].process(wet, toneSlots_[0].coeffs);
                    }
                    if (trebleActive) {
                        wet = toneSlots_[1].states[static_cast<std::size_t>(c)].process(wet, toneSlots_[1].coeffs);
                    }
                    x = dry + currentToneMix_ * (wet - dry);
                }

                ptr[i] = static_cast<float>(std::isfinite(x) ? x : 0.0);
            }
        }
    }

    // Snap tiny residuals to exact resting values to unlock fast bypass path.
    if (std::fabs(currentEQMix_ - targetEQMix) < 1.0e-6) {
        currentEQMix_ = targetEQMix;
    }
    if (std::fabs(currentToneMix_ - targetToneMix) < 1.0e-6) {
        currentToneMix_ = targetToneMix;
    }
    if (std::fabs(currentPreampGain_ - targetPreamp) < 1.0e-6) {
        currentPreampGain_ = targetPreamp;
    }
}

double ParametricEQKernel::totalMagnitudeDB(
    const PEQParameters& parameters,
    double freqHz,
    double sampleRate,
    bool includePreamp
) noexcept {
    double totalDB = 0.0;
    const PEQParameters p = parameters.sanitized();

    if (p.eqEnabled) {
        if (includePreamp) {
            totalDB += p.eqPreampDB;
        }
        for (int i = 0; i < p.bandCount; ++i) {
            const auto& band = p.bands[static_cast<std::size_t>(i)];
            if (!band.enabled) {
                continue;
            }
            const auto coeffs = computeRBJBiquad(
                band.type, band.freqHz, band.gainDB, band.q, sampleRate, true,
                PEQConstants::kMinFreqHz, PEQConstants::kMinQ, PEQConstants::kMaxQ,
                PEQConstants::kMinGainDB, PEQConstants::kMaxGainDB
            );
            if (!coeffs.isBypassed) {
                const double mag = std::max(1.0e-6, coeffs.magnitudeAt(freqHz, sampleRate));
                totalDB += 20.0 * std::log10(mag);
            }
        }
    }

    if (p.toneEnabled) {
        const auto bassCoeffs = computeRBJBiquad(
            FilterType::LowShelf, PEQConstants::kBassShelfFreqHz, p.bassDB,
            PEQConstants::kToneShelfQ, sampleRate, std::fabs(p.bassDB) > 1.0e-6,
            PEQConstants::kMinFreqHz, PEQConstants::kMinQ, PEQConstants::kMaxQ,
            PEQConstants::kMinGainDB, PEQConstants::kMaxGainDB
        );
        if (!bassCoeffs.isBypassed) {
            totalDB += 20.0 * std::log10(std::max(1.0e-6, bassCoeffs.magnitudeAt(freqHz, sampleRate)));
        }
        const auto trebleCoeffs = computeRBJBiquad(
            FilterType::HighShelf, PEQConstants::kTrebleShelfFreqHz, p.trebleDB,
            PEQConstants::kToneShelfQ, sampleRate, std::fabs(p.trebleDB) > 1.0e-6,
            PEQConstants::kMinFreqHz, PEQConstants::kMinQ, PEQConstants::kMaxQ,
            PEQConstants::kMinGainDB, PEQConstants::kMaxGainDB
        );
        if (!trebleCoeffs.isBypassed) {
            totalDB += 20.0 * std::log10(std::max(1.0e-6, trebleCoeffs.magnitudeAt(freqHz, sampleRate)));
        }
    }

    return std::isfinite(totalDB) ? totalDB : 0.0;
}

} // namespace booming::dsp
