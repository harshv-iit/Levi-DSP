#include "iso226_loudness_dsp.h"

#include <algorithm>
#include <cmath>

namespace booming::dsp {

// MARK: - ISO226LoudnessSettings

ISO226LoudnessSettings ISO226LoudnessSettings::sanitized() const noexcept {
    ISO226LoudnessSettings s;
    s.enabled = enabled;
    s.useManualSPL = useManualSPL;
    s.manualSPL = clampFinite(manualSPL, kMinManualSPL, kMaxManualSPL, 78.0);
    s.trackAppVolume = trackAppVolume;
    s.trackSystemVolume = trackSystemVolume;
    s.trackReplayGain = trackReplayGain;
    s.calibrationSPL = clampFinite(calibrationSPL, kMinCalibrationSPL, kMaxCalibrationSPL, 105.0);
    s.programOffsetDB = clampFinite(programOffsetDB, kMinProgramOffsetDB, kMaxProgramOffsetDB, -18.0);
    s.referencePhon = clampFinite(referencePhon, kMinReferencePhon, kMaxReferencePhon, 83.0);
    s.strengthPercent = clampFinite(strengthPercent, kMinStrengthPercent, kMaxStrengthPercent, 100.0);
    s.compensationMode = compensationMode;
    s.bassEnabled = bassEnabled;
    s.bassScalePercent = clampFinite(bassScalePercent, kMinBandScalePercent, kMaxBandScalePercent, 100.0);
    s.trebleEnabled = trebleEnabled;
    s.trebleScalePercent = clampFinite(trebleScalePercent, kMinBandScalePercent, kMaxBandScalePercent, 100.0);
    s.maxBoostDB = clampFinite(maxBoostDB, kMinMaxBoostDB, kMaxMaxBoostDB, 12.0);
    s.maxCutDB = clampFinite(maxCutDB, kMinMaxCutDB, kMaxMaxCutDB, -6.0);
    s.autoHeadroom = autoHeadroom;
    s.smoothingMs = clampFinite(smoothingMs, kMinSmoothingMs, kMaxSmoothingMs, 40.0);
    return s;
}

bool ISO226LoudnessSettings::operator==(const ISO226LoudnessSettings& other) const noexcept {
    return enabled == other.enabled &&
           useManualSPL == other.useManualSPL &&
           manualSPL == other.manualSPL &&
           trackAppVolume == other.trackAppVolume &&
           trackSystemVolume == other.trackSystemVolume &&
           trackReplayGain == other.trackReplayGain &&
           calibrationSPL == other.calibrationSPL &&
           programOffsetDB == other.programOffsetDB &&
           referencePhon == other.referencePhon &&
           strengthPercent == other.strengthPercent &&
           compensationMode == other.compensationMode &&
           bassEnabled == other.bassEnabled &&
           bassScalePercent == other.bassScalePercent &&
           trebleEnabled == other.trebleEnabled &&
           trebleScalePercent == other.trebleScalePercent &&
           maxBoostDB == other.maxBoostDB &&
           maxCutDB == other.maxCutDB &&
           autoHeadroom == other.autoHeadroom &&
           smoothingMs == other.smoothingMs;
}

// MARK: - ISO 226:2023 Table 1 (3rd Edition)

const std::array<double, ISO226CurveCalculator::kBandCount> ISO226CurveCalculator::kFrequenciesHz = {
    20.0, 25.0, 31.5, 40.0, 50.0, 63.0, 80.0, 100.0, 125.0, 160.0,
    200.0, 250.0, 315.0, 400.0, 500.0, 630.0, 800.0, 1000.0,
    1250.0, 1600.0, 2000.0, 2500.0, 3150.0, 4000.0, 5000.0,
    6300.0, 8000.0, 10000.0, 12500.0
};

const std::array<double, ISO226CurveCalculator::kBandCount> ISO226CurveCalculator::kAlphaF = {
    0.635, 0.602, 0.569, 0.537, 0.509, 0.482, 0.456, 0.433, 0.412, 0.391,
    0.373, 0.357, 0.343, 0.330, 0.320, 0.311, 0.303, 0.300,
    0.295, 0.292, 0.290, 0.290, 0.289, 0.289, 0.289,
    0.293, 0.303, 0.323, 0.354
};

const std::array<double, ISO226CurveCalculator::kBandCount> ISO226CurveCalculator::kLU = {
    -31.5, -27.2, -23.1, -19.3, -16.1, -13.1, -10.4, -8.2, -6.3, -4.6,
    -3.2, -2.1, -1.2, -0.5, 0.0, 0.4, 0.5, 0.0,
    -2.7, -4.2, -1.2, 1.4, 2.3, 1.0, -2.3,
    -7.2, -11.2, -10.9, -3.5
};

const std::array<double, ISO226CurveCalculator::kBandCount> ISO226CurveCalculator::kTF = {
    78.1, 68.7, 59.5, 51.1, 44.0, 37.5, 31.5, 26.5, 22.1, 17.9,
    14.4, 11.4, 8.6, 6.2, 4.4, 3.0, 2.2, 2.4,
    3.5, 1.7, -1.3, -4.2, -6.0, -5.4, -1.5,
    6.0, 12.6, 13.9, 12.3
};

double ISO226CurveCalculator::appVolumeToDB(float linearVolume) noexcept {
    if (!std::isfinite(linearVolume) || linearVolume <= 1.0e-4f) {
        return kAppVolumeFloorDB;
    }
    if (linearVolume >= 0.9999f) {
        return 0.0;
    }
    return std::max(kAppVolumeFloorDB, 20.0 * std::log10(static_cast<double>(std::min(1.0f, linearVolume))));
}

double ISO226CurveCalculator::resolveReplayGainDeltaDB(
    bool replayGainEnabled,
    double rgPreampDB,
    double clippingClampDB,
    bool hasRawTagGain,
    double rawTagGainDB,
    bool trackReplayGainEnabled
) noexcept {
    if (!trackReplayGainEnabled) {
        return 0.0;
    }
    if (replayGainEnabled) {
        const double preamp = std::isfinite(rgPreampDB) ? rgPreampDB : 0.0;
        const double clamp = std::isfinite(clippingClampDB) ? std::min(0.0, clippingClampDB) : 0.0;
        return preamp + clamp;
    }
    if (hasRawTagGain && std::isfinite(rawTagGainDB)) {
        return rawTagGainDB;
    }
    return 0.0;
}

double ISO226CurveCalculator::estimateSPL(
    const ISO226LoudnessSettings& settings,
    double appVolDB,
    double sysVolDB,
    double rgDeltaDB
) noexcept {
    const auto s = settings.sanitized();
    if (s.useManualSPL) {
        return s.manualSPL;
    }
    const double appTerm = (s.trackAppVolume && std::isfinite(appVolDB)) ? appVolDB : 0.0;
    const double sysTerm = (s.trackSystemVolume && std::isfinite(sysVolDB)) ? sysVolDB : 0.0;
    const double rgTerm = (s.trackReplayGain && std::isfinite(rgDeltaDB)) ? rgDeltaDB : 0.0;
    const double spl = s.calibrationSPL + s.programOffsetDB + appTerm + sysTerm + rgTerm;
    return std::isfinite(spl) ? spl : (s.calibrationSPL + s.programOffsetDB);
}

double ISO226CurveCalculator::soundPressureLevelDB(std::size_t bandIndex, double phon) noexcept {
    const double safePhon = clampFinite(phon, 2.4, 115.0, 83.0);
    const double a = kAlphaF[bandIndex];
    const double lu = kLU[bandIndex];
    const double tf = kTF[bandIndex];
    const double dynamicTerm =
        std::pow(kReferencePressureSq, 0.3 - a) *
        (std::pow(10.0, 0.03 * safePhon) - std::pow(10.0, 0.072));
    const double thresholdTerm = std::pow(10.0, a * (tf + lu) / 10.0);
    const double inner = std::max(1.0e-30, dynamicTerm + thresholdTerm);
    return (10.0 / a) * std::log10(inner) - lu;
}

double ISO226CurveCalculator::rawDifferentialDB(
    std::size_t bandIndex,
    double actualSPL,
    double referencePhon
) noexcept {
    const double lpActualF = soundPressureLevelDB(bandIndex, actualSPL);
    const double lpActual1k = soundPressureLevelDB(kIndexOf1kHz, actualSPL);
    const double lpRefF = soundPressureLevelDB(bandIndex, referencePhon);
    const double lpRef1k = soundPressureLevelDB(kIndexOf1kHz, referencePhon);
    const double delta = (lpActualF - lpActual1k) - (lpRefF - lpRef1k);
    return std::isfinite(delta) ? delta : 0.0;
}

std::array<double, ISO226CurveCalculator::kBandCount>
ISO226CurveCalculator::computeTargetCurveDB(
    double actualSPL,
    const ISO226LoudnessSettings& settings
) noexcept {
    const auto s = settings.sanitized();
    const double ref = s.referencePhon;
    const double actual = std::isfinite(actualSPL) ? actualSPL : ref;

    std::array<double, kBandCount> out{};
    if (s.compensationMode == ISO226CompensationMode::QuietOnly && actual >= ref - 1.0e-6) {
        return out;
    }
    if (s.compensationMode == ISO226CompensationMode::LoudOnly && actual <= ref + 1.0e-6) {
        return out;
    }

    const double strengthScale = s.strengthPercent / 100.0;
    const double bassScale = s.bassEnabled ? (s.bassScalePercent / 100.0) : 0.0;
    const double trebleScale = s.trebleEnabled ? (s.trebleScalePercent / 100.0) : 0.0;

    for (std::size_t i = 0; i < kBandCount; ++i) {
        if (i == kIndexOf1kHz) {
            out[i] = 0.0;
            continue;
        }
        double g = rawDifferentialDB(i, actual, ref) * strengthScale;
        if (i < kIndexOf1kHz) {
            g *= bassScale;
        } else {
            g *= trebleScale;
        }
        g = clampValue(g, s.maxCutDB, s.maxBoostDB);
        out[i] = std::isfinite(g) ? g : 0.0;
    }
    return out;
}

double ISO226CurveCalculator::interpolateTargetDB(
    const std::array<double, kBandCount>& curve,
    double freqHz
) noexcept {
    if (freqHz <= kFrequenciesHz[0]) {
        return curve[0];
    }
    constexpr std::size_t last = kBandCount - 1;
    if (freqHz >= kFrequenciesHz[last]) {
        return curve[last];
    }
    const double logF = std::log10(freqHz);
    for (std::size_t i = 0; i < last; ++i) {
        const double f0 = kFrequenciesHz[i];
        const double f1 = kFrequenciesHz[i + 1];
        if (freqHz >= f0 && freqHz <= f1) {
            const double t = (logF - std::log10(f0)) / (std::log10(f1) - std::log10(f0));
            return curve[i] + (curve[i + 1] - curve[i]) * t;
        }
    }
    return 0.0;
}

// MARK: - 4-Band Deterministic Damped Gauss-Newton RBJ Biquad Fitter

const std::array<ISO226BiquadFitter::BandSpec, ISO226BiquadFitter::kFitBandCount>
ISO226BiquadFitter::kBands = {{
    {FilterType::LowShelf, 60.0, 0.7071067811865476},
    {FilterType::Peaking, 220.0, 0.9},
    {FilterType::Peaking, 3150.0, 1.1},
    {FilterType::HighShelf, 10000.0, 0.7071067811865476}
}};

namespace {

bool solve4x4(std::array<std::array<double, 4>, 4> a, std::array<double, 4> b, std::array<double, 4>& x) noexcept {
    constexpr int n = 4;
    for (int i = 0; i < n; ++i) {
        int pivotRow = i;
        double maxAbs = std::fabs(a[static_cast<std::size_t>(i)][static_cast<std::size_t>(i)]);
        for (int r = i + 1; r < n; ++r) {
            const double v = std::fabs(a[static_cast<std::size_t>(r)][static_cast<std::size_t>(i)]);
            if (v > maxAbs) {
                maxAbs = v;
                pivotRow = r;
            }
        }
        if (maxAbs <= 1.0e-12) {
            return false;
        }
        if (pivotRow != i) {
            std::swap(a[static_cast<std::size_t>(i)], a[static_cast<std::size_t>(pivotRow)]);
            std::swap(b[static_cast<std::size_t>(i)], b[static_cast<std::size_t>(pivotRow)]);
        }
        const double pivot = a[static_cast<std::size_t>(i)][static_cast<std::size_t>(i)];
        for (int r = i + 1; r < n; ++r) {
            const double factor = a[static_cast<std::size_t>(r)][static_cast<std::size_t>(i)] / pivot;
            for (int c = i; c < n; ++c) {
                a[static_cast<std::size_t>(r)][static_cast<std::size_t>(c)] -=
                    factor * a[static_cast<std::size_t>(i)][static_cast<std::size_t>(c)];
            }
            b[static_cast<std::size_t>(r)] -= factor * b[static_cast<std::size_t>(i)];
        }
    }
    x = {0.0, 0.0, 0.0, 0.0};
    for (int i = n - 1; i >= 0; --i) {
        double sum = b[static_cast<std::size_t>(i)];
        for (int c = i + 1; c < n; ++c) {
            sum -= a[static_cast<std::size_t>(i)][static_cast<std::size_t>(c)] * x[static_cast<std::size_t>(c)];
        }
        const double diag = a[static_cast<std::size_t>(i)][static_cast<std::size_t>(i)];
        if (std::fabs(diag) <= 1.0e-12) {
            return false;
        }
        x[static_cast<std::size_t>(i)] = sum / diag;
    }
    return true;
}

} // namespace

double ISO226BiquadFitter::cascadeMagnitudeDB(
    const std::array<RBJBiquadCoefficients, 4>& coeffs,
    double freqHz,
    double sampleRate
) noexcept {
    double totalMag = 1.0;
    for (std::size_t k = 0; k < 4; ++k) {
        if (!coeffs[k].isBypassed) {
            totalMag *= std::max(1.0e-6, coeffs[k].magnitudeAt(freqHz, sampleRate));
        }
    }
    const double db = 20.0 * std::log10(std::max(1.0e-12, totalMag));
    return std::isfinite(db) ? db : 0.0;
}

double ISO226BiquadFitter::computeAvailableHeadroomDB(
    double appVolDB,
    double stage1PreampDB,
    double peqPreampDB,
    double peqMaxBoostDB
) noexcept {
    const double appH = std::isfinite(appVolDB) ? std::max(0.0, -appVolDB) : 0.0;
    const double stage1H = std::isfinite(stage1PreampDB) ? std::max(0.0, -stage1PreampDB) : 0.0;
    const double peqPre = std::isfinite(peqPreampDB) ? peqPreampDB : 0.0;
    const double peqBoost = std::isfinite(peqMaxBoostDB) ? std::max(0.0, peqMaxBoostDB) : 0.0;
    const double peqH = std::max(0.0, -(peqPre + peqBoost));
    return appH + stage1H + peqH;
}

double ISO226BiquadFitter::computeAutoHeadroomDB(
    bool autoHeadroomEnabled,
    double maxPositivePeakDB,
    double appVolDB,
    double stage1PreampDB,
    double peqPreampDB,
    double peqMaxBoostDB
) noexcept {
    if (!autoHeadroomEnabled) {
        return 0.0;
    }
    const double peak = std::isfinite(maxPositivePeakDB) ? std::max(0.0, maxPositivePeakDB) : 0.0;
    const double availableHeadroom = computeAvailableHeadroomDB(
        appVolDB, stage1PreampDB, peqPreampDB, peqMaxBoostDB
    );
    return -std::max(0.0, peak - availableHeadroom);
}

ISO226FitResult ISO226BiquadFitter::fit(
    double actualSPL,
    const ISO226LoudnessSettings& settings,
    double sampleRate,
    double appVolDB,
    double stage1PreampDB,
    double peqPreampDB,
    double peqMaxBoostDB
) noexcept {
    const auto s = settings.sanitized();
    const double sr = (std::isfinite(sampleRate) && sampleRate > 1000.0) ? sampleRate : 48000.0;
    const double nyquistSafe = 0.49 * sr;

    ISO226FitResult result;
    result.targetCurve29 = ISO226CurveCalculator::computeTargetCurveDB(actualSPL, s);

    bool allZero = true;
    for (double v : result.targetCurve29) {
        if (std::fabs(v) >= 1.0e-4) {
            allZero = false;
            break;
        }
    }
    if (!s.enabled || allZero) {
        return result;
    }

    // Build target frequency list (up to 29 ISO bands + 16 kHz anchor below Nyquist safety limit).
    std::array<double, 30> fitFreqs{};
    std::array<double, 30> fitTargets{};
    std::array<double, 30> fitWeights{};
    std::size_t m = 0;

    for (std::size_t i = 0; i < ISO226CurveCalculator::kBandCount; ++i) {
        const double f = ISO226CurveCalculator::kFrequenciesHz[i];
        if (f >= nyquistSafe) {
            continue;
        }
        fitFreqs[m] = f;
        fitTargets[m] = result.targetCurve29[i];
        double w = 1.0;
        if (i == ISO226CurveCalculator::kIndexOf1kHz) {
            w = 4.0;
        } else if (f <= 100.0 || (f >= 2000.0 && f <= 6300.0)) {
            w = 1.25;
        }
        fitWeights[m] = w;
        ++m;
    }
    if (kFitAnchor16kHz < nyquistSafe && m < 30) {
        fitFreqs[m] = kFitAnchor16kHz;
        fitTargets[m] = result.targetCurve29[ISO226CurveCalculator::kBandCount - 1];
        fitWeights[m] = 0.9;
        ++m;
    }

    std::array<double, 4> gains{0.0, 0.0, 0.0, 0.0};
    std::array<bool, 4> activeBandMask{};
    for (std::size_t k = 0; k < 4; ++k) {
        activeBandMask[k] = (kBands[k].freqHz < nyquistSafe);
    }

    const double minAllowedGain = std::max(-24.0, std::min(s.maxCutDB - 2.0, -18.0));
    const double maxAllowedGain = std::min(24.0, std::max(s.maxBoostDB + 2.0, 18.0));
    constexpr double ridge = 0.05;
    constexpr double eps = 0.1;

    auto bandDB = [&](std::size_t k, double g, double f) noexcept -> double {
        if (!activeBandMask[k] || std::fabs(g) <= 1.0e-6) {
            return 0.0;
        }
        const auto c = computeRBJBiquad(kBands[k].type, kBands[k].freqHz, g, kBands[k].q, sr, true);
        if (c.isBypassed) {
            return 0.0;
        }
        return 20.0 * std::log10(std::max(1.0e-6, c.magnitudeAt(f, sr)));
    };

    std::array<std::array<double, 4>, 30> jac{};
    std::array<double, 30> res{};

    // 5 iterations of damped Gauss-Newton.
    for (int iter = 0; iter < 5; ++iter) {
        for (std::size_t i = 0; i < m; ++i) {
            const double f = fitFreqs[i];
            double pred = 0.0;
            for (std::size_t k = 0; k < 4; ++k) {
                pred += bandDB(k, gains[k], f);
            }
            res[i] = fitTargets[i] - pred;
            for (std::size_t k = 0; k < 4; ++k) {
                if (!activeBandMask[k]) {
                    jac[i][k] = 0.0;
                } else {
                    const double gp = std::min(maxAllowedGain, gains[k] + eps);
                    const double gm = std::max(minAllowedGain, gains[k] - eps);
                    const double hp = bandDB(k, gp, f);
                    const double hm = bandDB(k, gm, f);
                    const double denom = std::max(1.0e-4, gp - gm);
                    jac[i][k] = (hp - hm) / denom;
                }
            }
        }

        std::array<std::array<double, 4>, 4> jtwj{};
        std::array<double, 4> jtwr{};

        for (std::size_t r = 0; r < 4; ++r) {
            jtwj[r][r] = ridge;
            if (!activeBandMask[r]) {
                jtwj[r][r] = 1.0;
                continue;
            }
            for (std::size_t c = 0; c < 4; ++c) {
                if (!activeBandMask[c]) {
                    continue;
                }
                double acc = 0.0;
                for (std::size_t i = 0; i < m; ++i) {
                    acc += fitWeights[i] * jac[i][r] * jac[i][c];
                }
                jtwj[r][c] += acc;
            }
            double rhs = 0.0;
            for (std::size_t i = 0; i < m; ++i) {
                rhs += fitWeights[i] * jac[i][r] * res[i];
            }
            jtwr[r] = rhs;
        }

        std::array<double, 4> delta{};
        if (!solve4x4(jtwj, jtwr, delta)) {
            break;
        }

        double maxStep = 0.0;
        for (std::size_t k = 0; k < 4; ++k) {
            if (!activeBandMask[k]) {
                continue;
            }
            const double d = std::isfinite(delta[k]) ? clampValue(delta[k], -6.0, 6.0) : 0.0;
            gains[k] = clampValue(gains[k] + d, minAllowedGain, maxAllowedGain);
            maxStep = std::max(maxStep, std::fabs(d));
        }
        if (maxStep < 0.01) {
            break;
        }
    }

    if (!s.bassEnabled) {
        gains[0] = 0.0;
        gains[1] = 0.0;
    }
    if (!s.trebleEnabled) {
        gains[2] = 0.0;
        gains[3] = 0.0;
    }

    result.bandGainsDB = gains;
    for (std::size_t k = 0; k < 4; ++k) {
        result.coeffs[k] = computeRBJBiquad(
            kBands[k].type, kBands[k].freqHz, gains[k], kBands[k].q, sr, activeBandMask[k]
        );
    }

    // 64-point log-spaced auto-headroom scan across [20, min(20000, nyquistSafe - 1)] Hz.
    const double maxEvalFreq = std::min(20000.0, std::max(20.0, nyquistSafe - 1.0));
    const double logMin = std::log10(20.0);
    const double logMax = std::log10(maxEvalFreq);
    double maxPositivePeakDB = 0.0;
    constexpr int scanCount = 64;
    for (int i = 0; i < scanCount; ++i) {
        const double t = static_cast<double>(i) / static_cast<double>(scanCount - 1);
        const double f = std::pow(10.0, logMin + t * (logMax - logMin));
        const double db = cascadeMagnitudeDB(result.coeffs, f, sr);
        if (db > maxPositivePeakDB) {
            maxPositivePeakDB = db;
        }
    }
    result.maxPositivePeakDB = maxPositivePeakDB;
    result.autoHeadroomDB = computeAutoHeadroomDB(
        s.autoHeadroom, maxPositivePeakDB, appVolDB, stage1PreampDB, peqPreampDB, peqMaxBoostDB
    );
    return result;
}

// MARK: - ISO226DSPState

void ISO226DSPState::publishSnapshot(const ISO226Snapshot& snapshot) noexcept {
    lastPublishedSnapshot_ = snapshot;
    mailbox_.publish(snapshot);
}

ISO226Readout ISO226DSPState::update(
    const ISO226LoudnessSettings& settings,
    double sampleRate,
    double appVolDB,
    double sysVolDB,
    bool sysVolAvailable,
    double rgDeltaDB,
    double stage1PreampDB,
    double peqPreampDB,
    double peqMaxBoostDB,
    bool force
) noexcept {
    const auto clean = settings.sanitized();
    const double sr = (std::isfinite(sampleRate) && sampleRate > 1000.0) ? sampleRate : lastSampleRate_;
    const double actualSPL = ISO226CurveCalculator::estimateSPL(
        clean, appVolDB, sysVolAvailable ? sysVolDB : 0.0, rgDeltaDB
    );
    const double availableHeadroom = ISO226BiquadFitter::computeAvailableHeadroomDB(
        appVolDB, stage1PreampDB, peqPreampDB, peqMaxBoostDB
    );

    const bool settingsChanged = (clean != lastSettings_);
    const bool srChanged = std::fabs(sr - lastSampleRate_) > 0.5;
    const double splDelta = hasPublishedOnce_ ? std::fabs(actualSPL - lastFittedActualSPL_) : 1.0e9;
    const double headroomDelta = hasPublishedOnce_ ? std::fabs(availableHeadroom - lastHeadroomTotalDB_) : 1.0e9;

    const bool needsRefit = force || !hasPublishedOnce_ || settingsChanged || srChanged || splDelta >= 0.25;
    const bool needsHeadroomUpdate = needsRefit || headroomDelta >= 0.25;

    lastSettings_ = clean;
    lastSampleRate_ = sr;
    lastAppVolDB_ = appVolDB;
    lastSysVolDB_ = sysVolDB;
    lastSysVolAvailable_ = sysVolAvailable;
    lastRGDeltaDB_ = rgDeltaDB;
    lastStage1PreampDB_ = stage1PreampDB;
    lastPEQPreampDB_ = peqPreampDB;
    lastPEQMaxBoostDB_ = peqMaxBoostDB;

    if (needsRefit) {
        const auto fit = ISO226BiquadFitter::fit(
            actualSPL, clean, sr, appVolDB, stage1PreampDB, peqPreampDB, peqMaxBoostDB
        );
        lastFitResult_ = fit;
        lastFittedActualSPL_ = actualSPL;
        lastHeadroomTotalDB_ = availableHeadroom;
        hasPublishedOnce_ = true;

        const double headroomLin = clean.enabled ? dbToLinear(fit.autoHeadroomDB) : 1.0;
        ISO226Snapshot snap;
        snap.enabled = clean.enabled;
        snap.smoothingMs = clean.smoothingMs;
        snap.headroomLinearGain = std::isfinite(headroomLin) ? clampValue(headroomLin, 1.0e-4, 1.0) : 1.0;
        snap.coeffs = fit.coeffs;
        lastPublishedSnapshot_ = snap;
        mailbox_.publish(snap);

        lastReadout_ = buildReadout(clean, actualSPL, sr, fit, fit.autoHeadroomDB, availableHeadroom);
    } else if (needsHeadroomUpdate) {
        lastHeadroomTotalDB_ = availableHeadroom;
        const double headroomDB = clean.enabled
            ? ISO226BiquadFitter::computeAutoHeadroomDB(
                clean.autoHeadroom, lastFitResult_.maxPositivePeakDB,
                appVolDB, stage1PreampDB, peqPreampDB, peqMaxBoostDB
            )
            : 0.0;
        const double headroomLin = clean.enabled ? dbToLinear(headroomDB) : 1.0;
        ISO226Snapshot snap;
        snap.enabled = clean.enabled;
        snap.smoothingMs = clean.smoothingMs;
        snap.headroomLinearGain = std::isfinite(headroomLin) ? clampValue(headroomLin, 1.0e-4, 1.0) : 1.0;
        snap.coeffs = lastFitResult_.coeffs;
        lastPublishedSnapshot_ = snap;
        mailbox_.publish(snap);

        lastReadout_ = buildReadout(clean, actualSPL, sr, lastFitResult_, headroomDB, availableHeadroom);
    }

    return lastReadout_;
}

void ISO226DSPState::recomputeForSampleRate(double sampleRate) noexcept {
    if (!hasPublishedOnce_) {
        return;
    }
    (void)update(
        lastSettings_, sampleRate, lastAppVolDB_, lastSysVolDB_, lastSysVolAvailable_,
        lastRGDeltaDB_, lastStage1PreampDB_, lastPEQPreampDB_, lastPEQMaxBoostDB_, true
    );
}

ISO226Readout ISO226DSPState::buildReadout(
    const ISO226LoudnessSettings& settings,
    double actualSPL,
    double sampleRate,
    const ISO226FitResult& fit,
    double headroomDB,
    double availableHeadroomDB
) const noexcept {
    ISO226Readout r;
    r.enabled = settings.enabled;
    r.estimatedSPL = actualSPL;
    r.subDeltaDB = ISO226BiquadFitter::cascadeMagnitudeDB(fit.coeffs, 60.0, sampleRate);
    r.lowMidDeltaDB = ISO226BiquadFitter::cascadeMagnitudeDB(fit.coeffs, 220.0, sampleRate);
    r.presenceDeltaDB = ISO226BiquadFitter::cascadeMagnitudeDB(fit.coeffs, 3150.0, sampleRate);
    r.airDeltaDB = ISO226BiquadFitter::cascadeMagnitudeDB(fit.coeffs, 10000.0, sampleRate);
    r.maxPositivePeakDB = fit.maxPositivePeakDB;
    r.autoHeadroomDB = headroomDB;
    r.availableHeadroomDB = availableHeadroomDB;
    r.bandGainsDB = fit.bandGainsDB;
    return r;
}

// MARK: - ISO226LoudnessKernel

ISO226LoudnessKernel::ISO226LoudnessKernel() noexcept {
    prepare(48000.0, 0);
}

void ISO226LoudnessKernel::prepare(double sampleRate, int /*maxFrames*/) noexcept {
    const double sr = (std::isfinite(sampleRate) && sampleRate > 1000.0) ? sampleRate : 48000.0;
    const bool changed = std::fabs(sr - sampleRate_) > 0.5;
    sampleRate_ = sr;
    updateSmoothCoeff(targetSnapshot_.smoothingMs);
    if (changed) {
        resetFilterStates();
    }
}

void ISO226LoudnessKernel::resetFilterStates() noexcept {
    for (auto& band : states_) {
        for (auto& ch : band) {
            ch.reset();
        }
    }
    curCoeffs_ = targetSnapshot_.coeffs;
    curMix_ = targetSnapshot_.enabled ? 1.0 : 0.0;
    curHeadroomGain_ = targetSnapshot_.enabled ? targetSnapshot_.headroomLinearGain : 1.0;
}

void ISO226LoudnessKernel::syncFromState(const ISO226DSPState& state) noexcept {
    if (state.tryReadUpdate(lastAppliedGeneration_, targetSnapshot_)) {
        updateSmoothCoeff(targetSnapshot_.smoothingMs);
    }
}

void ISO226LoudnessKernel::snapToState(const ISO226DSPState& state) noexcept {
    (void)state.tryReadUpdate(lastAppliedGeneration_, targetSnapshot_);
    updateSmoothCoeff(targetSnapshot_.smoothingMs);
    resetFilterStates();
}

void ISO226LoudnessKernel::applySnapshot(const ISO226Snapshot& snapshot, bool snapSmoothing) noexcept {
    targetSnapshot_ = snapshot;
    updateSmoothCoeff(snapshot.smoothingMs);
    if (snapSmoothing) {
        resetFilterStates();
    }
}

void ISO226LoudnessKernel::updateSmoothCoeff(double smoothingMs) noexcept {
    const double ms = clampFinite(
        smoothingMs,
        ISO226LoudnessSettings::kMinSmoothingMs,
        ISO226LoudnessSettings::kMaxSmoothingMs,
        40.0
    );
    smoothCoeff_ = computeOnePoleAlpha(ms / 1000.0, sampleRate_);
}

bool ISO226LoudnessKernel::isStableBiquad(const RBJBiquadCoefficients& c) noexcept {
    return std::isfinite(c.b0) && std::isfinite(c.b1) && std::isfinite(c.b2) &&
           std::isfinite(c.a1) && std::isfinite(c.a2) &&
           std::fabs(c.a2) < 0.999999 && std::fabs(c.a1) < (1.0 + c.a2);
}

void ISO226LoudnessKernel::stepCoeffs(
    RBJBiquadCoefficients& cur,
    const RBJBiquadCoefficients& tgt,
    double alpha
) noexcept {
    RBJBiquadCoefficients candidate;
    candidate.b0 = cur.b0 + alpha * (tgt.b0 - cur.b0);
    candidate.b1 = cur.b1 + alpha * (tgt.b1 - cur.b1);
    candidate.b2 = cur.b2 + alpha * (tgt.b2 - cur.b2);
    candidate.a1 = cur.a1 + alpha * (tgt.a1 - cur.a1);
    candidate.a2 = cur.a2 + alpha * (tgt.a2 - cur.a2);
    candidate.isBypassed = false;
    cur = isStableBiquad(candidate) ? candidate : tgt;
}

bool ISO226LoudnessKernel::coeffsDiffer(const RBJBiquadCoefficients& a, const RBJBiquadCoefficients& b) noexcept {
    return std::fabs(a.b0 - b.b0) > 1.0e-7 ||
           std::fabs(a.b1 - b.b1) > 1.0e-7 ||
           std::fabs(a.b2 - b.b2) > 1.0e-7 ||
           std::fabs(a.a1 - b.a1) > 1.0e-7 ||
           std::fabs(a.a2 - b.a2) > 1.0e-7;
}

void ISO226LoudnessKernel::processStereoInPlace(float* left, float* right, int frameCount) noexcept {
    if (left == nullptr || right == nullptr || frameCount <= 0) {
        return;
    }
    float* channels[2] = {left, right};
    processInPlace(channels, 2, 0, frameCount);
}

void ISO226LoudnessKernel::processInPlace(
    float* const* channels,
    int channelCount,
    int offset,
    int frameCount
) noexcept {
    if (channels == nullptr || channelCount <= 0 || frameCount <= 0) {
        return;
    }

    const double targetMix = targetSnapshot_.enabled ? 1.0 : 0.0;
    const double targetHeadroom = targetSnapshot_.enabled ? targetSnapshot_.headroomLinearGain : 1.0;

    // Bit-exact zero-CPU bypass when OFF and fully ramped down.
    if (!targetSnapshot_.enabled && curMix_ <= 1.0e-6 && std::fabs(curHeadroomGain_ - 1.0) <= 1.0e-6) {
        curMix_ = 0.0;
        curHeadroomGain_ = 1.0;
        return;
    }

    const int chCount = std::min(channelCount, kMaxChannels);
    const double alpha = smoothCoeff_;

    const bool needRamp = std::fabs(curMix_ - targetMix) > 1.0e-6 ||
                          std::fabs(curHeadroomGain_ - targetHeadroom) > 1.0e-6 ||
                          coeffsDiffer(curCoeffs_[0], targetSnapshot_.coeffs[0]) ||
                          coeffsDiffer(curCoeffs_[1], targetSnapshot_.coeffs[1]) ||
                          coeffsDiffer(curCoeffs_[2], targetSnapshot_.coeffs[2]) ||
                          coeffsDiffer(curCoeffs_[3], targetSnapshot_.coeffs[3]);

    if (!needRamp) {
        curMix_ = targetMix;
        curHeadroomGain_ = targetHeadroom;
        curCoeffs_ = targetSnapshot_.coeffs;

        const bool bypassAll = curCoeffs_[0].isBypassed && curCoeffs_[1].isBypassed &&
                               curCoeffs_[2].isBypassed && curCoeffs_[3].isBypassed;
        if (bypassAll && std::fabs(curHeadroomGain_ - 1.0) <= 1.0e-6) {
            return;
        }

        const double hg = curHeadroomGain_;
        const bool run0 = !curCoeffs_[0].isBypassed;
        const bool run1 = !curCoeffs_[1].isBypassed;
        const bool run2 = !curCoeffs_[2].isBypassed;
        const bool run3 = !curCoeffs_[3].isBypassed;

        for (int c = 0; c < chCount; ++c) {
            float* ptr = channels[c] + offset;
            const auto cs = static_cast<std::size_t>(c);
            for (int i = 0; i < frameCount; ++i) {
                double x = static_cast<double>(ptr[i]);
                if (run0) x = states_[0][cs].process(x, curCoeffs_[0]);
                if (run1) x = states_[1][cs].process(x, curCoeffs_[1]);
                if (run2) x = states_[2][cs].process(x, curCoeffs_[2]);
                if (run3) x = states_[3][cs].process(x, curCoeffs_[3]);
                const double out = x * hg;
                ptr[i] = static_cast<float>(std::isfinite(out) ? out : 0.0);
            }
        }
        return;
    }

    // Smooth click-free transition path over smoothingMs.
    for (int i = 0; i < frameCount; ++i) {
        curMix_ += alpha * (targetMix - curMix_);
        curHeadroomGain_ += alpha * (targetHeadroom - curHeadroomGain_);
        for (std::size_t k = 0; k < 4; ++k) {
            stepCoeffs(curCoeffs_[k], targetSnapshot_.coeffs[k], alpha);
        }

        const double mix = clampValue(curMix_, 0.0, 1.0);
        const double dry = 1.0 - mix;
        const double hg = curHeadroomGain_;

        for (int c = 0; c < chCount; ++c) {
            float* ptr = channels[c] + offset;
            const auto cs = static_cast<std::size_t>(c);
            const double drySample = static_cast<double>(ptr[i]);
            double wet = drySample;
            wet = states_[0][cs].process(wet, curCoeffs_[0]);
            wet = states_[1][cs].process(wet, curCoeffs_[1]);
            wet = states_[2][cs].process(wet, curCoeffs_[2]);
            wet = states_[3][cs].process(wet, curCoeffs_[3]);
            const double out = (drySample * dry + wet * mix) * hg;
            ptr[i] = static_cast<float>(std::isfinite(out) ? out : 0.0);
        }
    }
}

} // namespace booming::dsp
