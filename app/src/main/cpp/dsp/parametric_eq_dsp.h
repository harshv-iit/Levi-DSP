#pragma once

#include "dsp_common.h"

#include <array>
#include <cstddef>
#include <cstdint>

namespace booming::dsp {

enum class PEQChannelRouting : int32_t {
    Stereo = 0,
    Mid = 1,
    Side = 2,
    Left = 3,
    Right = 4
};

struct PEQConstants {
    static constexpr int kMaxBands = 32;
    static constexpr int kToneBandCount = 2; // Bass (100 Hz LS) + Treble (10 kHz HS)
    static constexpr int kMaxChannels = 8;

    static constexpr double kMinFreqHz = 10.0;
    static constexpr double kMaxFreqHz = 24000.0;
    static constexpr double kMinGainDB = -24.0;
    static constexpr double kMaxGainDB = 24.0;
    static constexpr double kMinQ = 0.1;
    static constexpr double kMaxQ = 20.0;
    static constexpr double kMinPreampDB = -24.0;
    static constexpr double kMaxPreampDB = 12.0;
    static constexpr double kMinToneDB = -12.0;
    static constexpr double kMaxToneDB = 12.0;
    static constexpr double kBassShelfFreqHz = 100.0;
    static constexpr double kTrebleShelfFreqHz = 10000.0;
    static constexpr double kToneShelfQ = 0.7071067811865476;

    static constexpr double clampedFreq(double v) noexcept {
        return clampFinite(v, kMinFreqHz, kMaxFreqHz, 1000.0);
    }
    static constexpr double clampedGainDB(double v) noexcept {
        return clampFinite(v, kMinGainDB, kMaxGainDB, 0.0);
    }
    static constexpr double clampedQ(double v) noexcept {
        return clampFinite(v, kMinQ, kMaxQ, 1.4);
    }
    static constexpr double clampedPreampDB(double v) noexcept {
        return clampFinite(v, kMinPreampDB, kMaxPreampDB, 0.0);
    }
    static constexpr double clampedToneDB(double v) noexcept {
        return clampFinite(v, kMinToneDB, kMaxToneDB, 0.0);
    }
};

struct PEQBand {
    bool enabled = false;
    FilterType type = FilterType::Peaking;
    PEQChannelRouting routing = PEQChannelRouting::Stereo;
    double freqHz = 1000.0;
    double gainDB = 0.0;
    double q = 1.4;

    PEQBand sanitized() const noexcept {
        PEQBand out = *this;
        out.freqHz = PEQConstants::clampedFreq(freqHz);
        out.gainDB = PEQConstants::clampedGainDB(gainDB);
        out.q = PEQConstants::clampedQ(q);
        return out;
    }
};

struct PEQParameters {
    bool eqEnabled = false;
    bool toneEnabled = false;
    double eqPreampDB = 0.0;
    double bassDB = 0.0;
    double trebleDB = 0.0;
    int bandCount = 0;
    std::array<PEQBand, PEQConstants::kMaxBands> bands{};

    PEQParameters sanitized() const noexcept;
};

struct PEQSnapshot {
    bool eqEnabled = false;
    bool toneEnabled = false;
    double eqPreampLinear = 1.0;
    double bassDB = 0.0;
    double trebleDB = 0.0;
    int bandCount = 0;
    std::array<PEQBand, PEQConstants::kMaxBands> bands{};
};

/// Lock-free single-writer / wait-free audio-thread snapshot bridge for ParametricEQKernel.
class PEQDSPState {
public:
    PEQDSPState() = default;

    void update(const PEQParameters& parameters) noexcept;

    bool tryReadUpdate(uint64_t& lastGeneration, PEQSnapshot& outSnapshot) const noexcept {
        return mailbox_.tryRead(lastGeneration, outSnapshot);
    }

private:
    DoubleBufferMailbox<PEQSnapshot> mailbox_{};
};

/// 64-bit Double-precision Transposed Direct Form II RBJ Parametric EQ & Tone Shelf Kernel.
/// Pre-allocated fixed pool of 32 parametric band slots + 2 Tone shelves.
/// Zero heap allocations, zero locks, zero syscalls in process calls.
class ParametricEQKernel {
public:
    ParametricEQKernel() noexcept;

    void prepare(double sampleRate, int /*maxFrames*/ = 0) noexcept;
    void resetFilterStates() noexcept;

    void applyParameters(const PEQParameters& parameters, bool snapSmoothing = false) noexcept;
    void syncFromState(const PEQDSPState& state) noexcept;
    void snapToState(const PEQDSPState& state) noexcept;

    void processStereoInPlace(float* left, float* right, int frameCount) noexcept;
    void processInPlace(float* const* channels, int channelCount, int offset, int frameCount) noexcept;

    static double totalMagnitudeDB(
        const PEQParameters& parameters,
        double freqHz,
        double sampleRate,
        bool includePreamp = false
    ) noexcept;

private:
    struct BandSlot {
        PEQBand config{};
        RBJBiquadCoefficients coeffs = RBJBiquadCoefficients::identity();
        PEQChannelRouting routing = PEQChannelRouting::Stereo;
        std::array<BiquadTDF2State, PEQConstants::kMaxChannels> states{};

        void resetStates() noexcept {
            for (auto& s : states) {
                s.reset();
            }
        }
    };

    void recomputeAllCoefficients() noexcept;

    std::array<BandSlot, PEQConstants::kMaxBands> bandSlots_{};
    std::array<BandSlot, PEQConstants::kToneBandCount> toneSlots_{};
    std::array<int, PEQConstants::kMaxBands> activeBandIndices_{};

    PEQSnapshot currentSnapshot_{};
    uint64_t lastAppliedGeneration_ = 0;

    double sampleRate_ = 48000.0;
    double smoothCoeff_ = 0.0;
    double currentPreampGain_ = 1.0;
    double currentEQMix_ = 0.0;
    double currentToneMix_ = 0.0;

    int activeBandCount_ = 0;
    bool hasActiveMidSideBand_ = false;
    bool hasActiveStereoOrLRBand_ = false;
};

} // namespace booming::dsp
