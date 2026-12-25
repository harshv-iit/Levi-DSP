#pragma once

#include "dsp_common.h"

#include <array>
#include <cstddef>
#include <cstdint>

namespace booming::dsp {

enum class ISO226CompensationMode : int32_t {
    QuietOnly = 0,
    Bidirectional = 1,
    LoudOnly = 2
};

struct ISO226LoudnessSettings {
    static constexpr double kMinManualSPL = 40.0;
    static constexpr double kMaxManualSPL = 110.0;
    static constexpr double kMinCalibrationSPL = 70.0;
    static constexpr double kMaxCalibrationSPL = 130.0;
    static constexpr double kMinProgramOffsetDB = -30.0;
    static constexpr double kMaxProgramOffsetDB = 0.0;
    static constexpr double kMinReferencePhon = 60.0;
    static constexpr double kMaxReferencePhon = 95.0;
    static constexpr double kMinStrengthPercent = 0.0;
    static constexpr double kMaxStrengthPercent = 150.0;
    static constexpr double kMinBandScalePercent = 0.0;
    static constexpr double kMaxBandScalePercent = 150.0;
    static constexpr double kMinMaxBoostDB = 0.0;
    static constexpr double kMaxMaxBoostDB = 18.0;
    static constexpr double kMinMaxCutDB = -12.0;
    static constexpr double kMaxMaxCutDB = 0.0;
    static constexpr double kMinSmoothingMs = 10.0;
    static constexpr double kMaxSmoothingMs = 250.0;

    bool enabled = false;
    bool useManualSPL = false;
    double manualSPL = 78.0;
    bool trackAppVolume = true;
    bool trackSystemVolume = true;
    bool trackReplayGain = true;
    double calibrationSPL = 105.0;
    double programOffsetDB = -18.0;
    double referencePhon = 83.0;
    double strengthPercent = 100.0;
    ISO226CompensationMode compensationMode = ISO226CompensationMode::QuietOnly;
    bool bassEnabled = true;
    double bassScalePercent = 100.0;
    bool trebleEnabled = true;
    double trebleScalePercent = 100.0;
    double maxBoostDB = 12.0;
    double maxCutDB = -6.0;
    bool autoHeadroom = true;
    double smoothingMs = 40.0;

    ISO226LoudnessSettings sanitized() const noexcept;
    bool operator==(const ISO226LoudnessSettings& other) const noexcept;
    bool operator!=(const ISO226LoudnessSettings& other) const noexcept { return !(*this == other); }
};

struct ISO226FitResult {
    std::array<double, 4> bandGainsDB{0.0, 0.0, 0.0, 0.0}; // 60 Hz LS, 220 Hz PK, 3150 Hz PK, 10 kHz HS
    std::array<RBJBiquadCoefficients, 4> coeffs{
        RBJBiquadCoefficients::identity(),
        RBJBiquadCoefficients::identity(),
        RBJBiquadCoefficients::identity(),
        RBJBiquadCoefficients::identity()
    };
    std::array<double, 29> targetCurve29{};
    double maxPositivePeakDB = 0.0;
    double autoHeadroomDB = 0.0;
};

struct ISO226Snapshot {
    bool enabled = false;
    double smoothingMs = 40.0;
    double headroomLinearGain = 1.0;
    std::array<RBJBiquadCoefficients, 4> coeffs{
        RBJBiquadCoefficients::identity(),
        RBJBiquadCoefficients::identity(),
        RBJBiquadCoefficients::identity(),
        RBJBiquadCoefficients::identity()
    };

    static ISO226Snapshot bypassed() noexcept { return ISO226Snapshot{}; }
};

struct ISO226Readout {
    bool enabled = false;
    double estimatedSPL = 87.0;
    double subDeltaDB = 0.0;
    double lowMidDeltaDB = 0.0;
    double presenceDeltaDB = 0.0;
    double airDeltaDB = 0.0;
    double maxPositivePeakDB = 0.0;
    double autoHeadroomDB = 0.0;
    double availableHeadroomDB = 0.0;
    std::array<double, 4> bandGainsDB{0.0, 0.0, 0.0, 0.0};
};

/// Official ISO 226:2023 (3rd edition) equal-loudness-level contour model.
struct ISO226CurveCalculator {
    static constexpr std::size_t kBandCount = 29;
    static constexpr std::size_t kIndexOf1kHz = 17;
    static constexpr double kReferencePressureSq = 4.0e-10; // (20 uPa)^2
    static constexpr double kAppVolumeFloorDB = -80.0;

    static const std::array<double, kBandCount> kFrequenciesHz;
    static const std::array<double, kBandCount> kAlphaF;
    static const std::array<double, kBandCount> kLU;
    static const std::array<double, kBandCount> kTF;

    static double appVolumeToDB(float linearVolume) noexcept;
    static double resolveReplayGainDeltaDB(
        bool replayGainEnabled,
        double rgPreampDB,
        double clippingClampDB,
        bool hasRawTagGain,
        double rawTagGainDB,
        bool trackReplayGainEnabled
    ) noexcept;
    static double estimateSPL(
        const ISO226LoudnessSettings& settings,
        double appVolDB,
        double sysVolDB,
        double rgDeltaDB
    ) noexcept;
    static double soundPressureLevelDB(std::size_t bandIndex, double phon) noexcept;
    static double rawDifferentialDB(std::size_t bandIndex, double actualSPL, double referencePhon) noexcept;
    static std::array<double, kBandCount> computeTargetCurveDB(
        double actualSPL,
        const ISO226LoudnessSettings& settings
    ) noexcept;
    static double interpolateTargetDB(
        const std::array<double, kBandCount>& curve,
        double freqHz
    ) noexcept;
};

/// Off-audio-thread 4-band deterministic damped Gauss-Newton RBJ biquad fitter.
struct ISO226BiquadFitter {
    struct BandSpec {
        FilterType type;
        double freqHz;
        double q;
    };

    static constexpr std::size_t kFitBandCount = 4;
    static constexpr double kFitAnchor16kHz = 16000.0;
    static const std::array<BandSpec, kFitBandCount> kBands;

    static double cascadeMagnitudeDB(
        const std::array<RBJBiquadCoefficients, 4>& coeffs,
        double freqHz,
        double sampleRate
    ) noexcept;

    static double computeAvailableHeadroomDB(
        double appVolDB,
        double stage1PreampDB = 0.0,
        double peqPreampDB = 0.0,
        double peqMaxBoostDB = 0.0
    ) noexcept;

    static double computeAutoHeadroomDB(
        bool autoHeadroomEnabled,
        double maxPositivePeakDB,
        double appVolDB,
        double stage1PreampDB = 0.0,
        double peqPreampDB = 0.0,
        double peqMaxBoostDB = 0.0
    ) noexcept;

    static ISO226FitResult fit(
        double actualSPL,
        const ISO226LoudnessSettings& settings,
        double sampleRate,
        double appVolDB,
        double stage1PreampDB = 0.0,
        double peqPreampDB = 0.0,
        double peqMaxBoostDB = 0.0
    ) noexcept;
};

/// Lock-free double-buffered snapshot bridge for ISO226LoudnessKernel.
/// Single-writer / wait-free audio-thread reader. Caller serializes concurrent writers if needed.
class ISO226DSPState {
public:
    ISO226DSPState() = default;

    void publishSnapshot(const ISO226Snapshot& snapshot) noexcept;

    ISO226Readout update(
        const ISO226LoudnessSettings& settings,
        double sampleRate,
        double appVolDB,
        double sysVolDB,
        bool sysVolAvailable,
        double rgDeltaDB,
        double stage1PreampDB = 0.0,
        double peqPreampDB = 0.0,
        double peqMaxBoostDB = 0.0,
        bool force = false
    ) noexcept;

    void recomputeForSampleRate(double sampleRate) noexcept;

    const ISO226Readout& currentReadout() const noexcept { return lastReadout_; }
    const ISO226Snapshot& latestSnapshot() const noexcept { return lastPublishedSnapshot_; }

    bool tryReadUpdate(uint64_t& lastGeneration, ISO226Snapshot& outSnapshot) const noexcept {
        return mailbox_.tryRead(lastGeneration, outSnapshot);
    }

private:
    ISO226Readout buildReadout(
        const ISO226LoudnessSettings& settings,
        double actualSPL,
        double sampleRate,
        const ISO226FitResult& fit,
        double headroomDB,
        double availableHeadroomDB
    ) const noexcept;

    DoubleBufferMailbox<ISO226Snapshot> mailbox_{ISO226Snapshot::bypassed()};

    ISO226LoudnessSettings lastSettings_{};
    double lastSampleRate_ = 48000.0;
    double lastAppVolDB_ = 0.0;
    double lastSysVolDB_ = 0.0;
    bool lastSysVolAvailable_ = false;
    double lastRGDeltaDB_ = 0.0;
    double lastStage1PreampDB_ = 0.0;
    double lastPEQPreampDB_ = 0.0;
    double lastPEQMaxBoostDB_ = 0.0;
    double lastFittedActualSPL_ = 0.0;
    double lastHeadroomTotalDB_ = 0.0;
    ISO226FitResult lastFitResult_{};
    ISO226Readout lastReadout_{};
    ISO226Snapshot lastPublishedSnapshot_ = ISO226Snapshot::bypassed();
    bool hasPublishedOnce_ = false;
};

/// Real-time 4-band 64-bit Double TDF-II ISO 226:2023 Adaptive Loudness Kernel.
/// Zero heap allocations, zero locks, zero syscalls inside process calls.
class ISO226LoudnessKernel {
public:
    static constexpr int kBandCount = 4;
    static constexpr int kMaxChannels = 8;

    ISO226LoudnessKernel() noexcept;

    void prepare(double sampleRate, int /*maxFrames*/ = 0) noexcept;
    void resetFilterStates() noexcept;

    void syncFromState(const ISO226DSPState& state) noexcept;
    void snapToState(const ISO226DSPState& state) noexcept;
    void applySnapshot(const ISO226Snapshot& snapshot, bool snapSmoothing = false) noexcept;

    void processStereoInPlace(float* left, float* right, int frameCount) noexcept;
    void processInPlace(float* const* channels, int channelCount, int offset, int frameCount) noexcept;

private:
    void updateSmoothCoeff(double smoothingMs) noexcept;
    static bool isStableBiquad(const RBJBiquadCoefficients& c) noexcept;
    static void stepCoeffs(RBJBiquadCoefficients& cur, const RBJBiquadCoefficients& tgt, double alpha) noexcept;
    static bool coeffsDiffer(const RBJBiquadCoefficients& a, const RBJBiquadCoefficients& b) noexcept;

    std::array<std::array<BiquadTDF2State, kMaxChannels>, kBandCount> states_{};

    double sampleRate_ = 48000.0;
    uint64_t lastAppliedGeneration_ = 0;
    ISO226Snapshot targetSnapshot_ = ISO226Snapshot::bypassed();

    std::array<RBJBiquadCoefficients, kBandCount> curCoeffs_{
        RBJBiquadCoefficients::identity(),
        RBJBiquadCoefficients::identity(),
        RBJBiquadCoefficients::identity(),
        RBJBiquadCoefficients::identity()
    };
    double curMix_ = 0.0;
    double curHeadroomGain_ = 1.0;
    double smoothCoeff_ = 0.0;
};

} // namespace booming::dsp
