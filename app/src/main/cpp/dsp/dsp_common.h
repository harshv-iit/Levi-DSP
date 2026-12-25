#pragma once

#include <algorithm>
#include <array>
#include <atomic>
#include <cmath>
#include <cstddef>
#include <cstdint>
#include <cstring>

namespace booming::dsp {

constexpr double kPi = 3.14159265358979323846;
constexpr double kTwoPi = 2.0 * kPi;
constexpr double kSqrt2 = 1.41421356237309504880;
constexpr double kInvSqrt2 = 0.70710678118654752440; // 1 / sqrt(2)
constexpr double kDenormalThreshold = 1.0e-24;
constexpr double kReverbDenormalThreshold = 1.0e-18;

template <typename T>
inline T clampValue(T value, T lo, T hi) noexcept {
    return std::min(hi, std::max(lo, value));
}

inline double sanitizeFinite(double value, double fallback = 0.0) noexcept {
    return std::isfinite(value) ? value : fallback;
}

inline float sanitizeFiniteF(float value, float fallback = 0.0f) noexcept {
    return std::isfinite(value) ? value : fallback;
}

inline double clampFinite(double value, double lo, double hi, double fallback) noexcept {
    if (!std::isfinite(value)) {
        return fallback;
    }
    return clampValue(value, lo, hi);
}

inline double dbToLinear(double db) noexcept {
    if (!std::isfinite(db)) {
        return 1.0;
    }
    return std::pow(10.0, db / 20.0);
}

inline double linearToDb(double linear, double floorDb = -120.0) noexcept {
    if (!std::isfinite(linear) || linear <= 0.0) {
        return floorDb;
    }
    return std::max(floorDb, 20.0 * std::log10(linear));
}

inline void flushDenormal(double& value, double threshold = kDenormalThreshold) noexcept {
    if (!std::isfinite(value) || std::fabs(value) < threshold) {
        value = 0.0;
    }
}

inline double computeOnePoleAlpha(double tauSeconds, double sampleRate) noexcept {
    if (!std::isfinite(tauSeconds) || tauSeconds <= 0.0 ||
        !std::isfinite(sampleRate) || sampleRate <= 0.0) {
        return 1.0;
    }
    return 1.0 - std::exp(-1.0 / std::max(1.0, tauSeconds * sampleRate));
}

/// Lock-free generation-stamped odd/even double buffer (matching PowerampMac's pattern).
/// Single-writer / wait-free audio-thread reader. Caller serializes concurrent writers if needed.
template <typename T>
class DoubleBufferMailbox {
public:
    DoubleBufferMailbox() = default;

    explicit DoubleBufferMailbox(const T& initial) noexcept : slots_{initial, initial} {}

    void publish(const T& value) noexcept {
        const int nextSlot = 1 - activeSlot_.load(std::memory_order_relaxed);
        const uint64_t genStart = generation_.load(std::memory_order_relaxed);
        // Mark generation odd while publishing into the inactive slot.
        generation_.store(genStart + 1u, std::memory_order_release);
        slots_[static_cast<std::size_t>(nextSlot)] = value;
        activeSlot_.store(nextSlot, std::memory_order_release);
        // Commit even generation after data and activeSlot are published.
        generation_.store(genStart + 2u, std::memory_order_release);
    }

    /// Wait-free, allocation-free read for the audio render thread.
    /// Returns true if a newer coherent snapshot was copied into `out`.
    bool tryRead(uint64_t& lastGeneration, T& out) const noexcept {
        const uint64_t g1 = generation_.load(std::memory_order_acquire);
        if (g1 == lastGeneration || (g1 & 1u) != 0u) {
            return false;
        }
        const int slot = activeSlot_.load(std::memory_order_acquire);
        const T copy = slots_[static_cast<std::size_t>(slot)];
        const uint64_t g2 = generation_.load(std::memory_order_acquire);
        if (g1 != g2) {
            return false;
        }
        out = copy;
        lastGeneration = g2;
        return true;
    }

    uint64_t currentGeneration() const noexcept {
        return generation_.load(std::memory_order_acquire);
    }

private:
    std::array<T, 2> slots_{};
    std::atomic<uint64_t> generation_{0};
    std::atomic<int> activeSlot_{0};
};

// MARK: - Shared 64-Bit RBJ Biquad Math (Transposed Direct Form II)

enum class FilterType : int32_t {
    Peaking = 0,
    LowShelf = 1,
    HighShelf = 2,
    LowPass = 3,
    HighPass = 4,
    Notch = 5,
    BandPass = 6
};

inline bool filterTypeSupportsGain(FilterType type) noexcept {
    switch (type) {
        case FilterType::Peaking:
        case FilterType::LowShelf:
        case FilterType::HighShelf:
            return true;
        case FilterType::LowPass:
        case FilterType::HighPass:
        case FilterType::Notch:
        case FilterType::BandPass:
            return false;
    }
    return false;
}

struct RBJBiquadCoefficients {
    double b0 = 1.0;
    double b1 = 0.0;
    double b2 = 0.0;
    double a1 = 0.0;
    double a2 = 0.0;
    bool isBypassed = true;

    static constexpr RBJBiquadCoefficients identity() noexcept {
        return RBJBiquadCoefficients{};
    }

    double magnitudeAt(double freqHz, double sampleRate) const noexcept {
        if (isBypassed || !std::isfinite(sampleRate) || sampleRate <= 0.0 ||
            !std::isfinite(freqHz) || freqHz <= 0.0) {
            return 1.0;
        }
        const double w = kTwoPi * freqHz / sampleRate;
        const double cosW = std::cos(w);
        const double sinW = std::sin(w);
        const double cos2W = std::cos(2.0 * w);
        const double sin2W = std::sin(2.0 * w);

        const double numRe = b0 + b1 * cosW + b2 * cos2W;
        const double numIm = -(b1 * sinW + b2 * sin2W);
        const double denRe = 1.0 + a1 * cosW + a2 * cos2W;
        const double denIm = -(a1 * sinW + a2 * sin2W);

        const double numMagSq = numRe * numRe + numIm * numIm;
        const double denMagSq = denRe * denRe + denIm * denIm;
        if (denMagSq <= 1.0e-24) {
            return 1.0;
        }
        return std::sqrt(numMagSq / denMagSq);
    }
};

inline RBJBiquadCoefficients computeRBJBiquad(
    FilterType type,
    double freqHz,
    double gainDB,
    double q,
    double sampleRate,
    bool enabled = true,
    double minFreqHz = 10.0,
    double minQ = 0.1,
    double maxQ = 20.0,
    double minGainDB = -24.0,
    double maxGainDB = 24.0
) noexcept {
    if (!enabled ||
        !std::isfinite(sampleRate) || sampleRate <= 0.0 ||
        !std::isfinite(freqHz) || freqHz <= 0.0 ||
        !std::isfinite(q) || q <= 0.0 ||
        !std::isfinite(gainDB)) {
        return RBJBiquadCoefficients::identity();
    }

    // Safely bypass any band at or above 0.49 * sampleRate (prevents NaN/Inf near Nyquist).
    if (freqHz >= 0.49 * sampleRate) {
        return RBJBiquadCoefficients::identity();
    }

    const double safeFreq = std::min(0.489999 * sampleRate, std::max(minFreqHz, freqHz));
    const double safeQ = std::min(maxQ, std::max(minQ, q));
    const double safeGainDB = std::min(maxGainDB, std::max(minGainDB, gainDB));

    if (filterTypeSupportsGain(type) && std::fabs(safeGainDB) < 1.0e-6) {
        return RBJBiquadCoefficients::identity();
    }

    const double omega0 = kTwoPi * safeFreq / sampleRate;
    const double cosW = std::cos(omega0);
    const double sinW = std::sin(omega0);
    const double alpha = sinW / (2.0 * safeQ);
    const double a = std::pow(10.0, safeGainDB / 40.0);

    double rawB0 = 1.0;
    double rawB1 = 0.0;
    double rawB2 = 0.0;
    double rawA0 = 1.0;
    double rawA1 = 0.0;
    double rawA2 = 0.0;

    switch (type) {
        case FilterType::Peaking:
            rawB0 = 1.0 + alpha * a;
            rawB1 = -2.0 * cosW;
            rawB2 = 1.0 - alpha * a;
            rawA0 = 1.0 + alpha / a;
            rawA1 = -2.0 * cosW;
            rawA2 = 1.0 - alpha / a;
            break;

        case FilterType::LowShelf: {
            const double twoSqrtAAlpha = 2.0 * std::sqrt(a) * alpha;
            const double ap1 = a + 1.0;
            const double am1 = a - 1.0;
            rawB0 = a * (ap1 - am1 * cosW + twoSqrtAAlpha);
            rawB1 = 2.0 * a * (am1 - ap1 * cosW);
            rawB2 = a * (ap1 - am1 * cosW - twoSqrtAAlpha);
            rawA0 = ap1 + am1 * cosW + twoSqrtAAlpha;
            rawA1 = -2.0 * (am1 + ap1 * cosW);
            rawA2 = ap1 + am1 * cosW - twoSqrtAAlpha;
            break;
        }

        case FilterType::HighShelf: {
            const double twoSqrtAAlpha = 2.0 * std::sqrt(a) * alpha;
            const double ap1 = a + 1.0;
            const double am1 = a - 1.0;
            rawB0 = a * (ap1 + am1 * cosW + twoSqrtAAlpha);
            rawB1 = -2.0 * a * (am1 + ap1 * cosW);
            rawB2 = a * (ap1 + am1 * cosW - twoSqrtAAlpha);
            rawA0 = ap1 - am1 * cosW + twoSqrtAAlpha;
            rawA1 = 2.0 * (am1 - ap1 * cosW);
            rawA2 = ap1 - am1 * cosW - twoSqrtAAlpha;
            break;
        }

        case FilterType::LowPass:
            rawB0 = (1.0 - cosW) * 0.5;
            rawB1 = 1.0 - cosW;
            rawB2 = (1.0 - cosW) * 0.5;
            rawA0 = 1.0 + alpha;
            rawA1 = -2.0 * cosW;
            rawA2 = 1.0 - alpha;
            break;

        case FilterType::HighPass:
            rawB0 = (1.0 + cosW) * 0.5;
            rawB1 = -(1.0 + cosW);
            rawB2 = (1.0 + cosW) * 0.5;
            rawA0 = 1.0 + alpha;
            rawA1 = -2.0 * cosW;
            rawA2 = 1.0 - alpha;
            break;

        case FilterType::Notch:
            rawB0 = 1.0;
            rawB1 = -2.0 * cosW;
            rawB2 = 1.0;
            rawA0 = 1.0 + alpha;
            rawA1 = -2.0 * cosW;
            rawA2 = 1.0 - alpha;
            break;

        case FilterType::BandPass:
            rawB0 = alpha;
            rawB1 = 0.0;
            rawB2 = -alpha;
            rawA0 = 1.0 + alpha;
            rawA1 = -2.0 * cosW;
            rawA2 = 1.0 - alpha;
            break;
    }

    if (!std::isfinite(rawA0) || std::fabs(rawA0) <= 1.0e-18) {
        return RBJBiquadCoefficients::identity();
    }

    const double invA0 = 1.0 / rawA0;
    RBJBiquadCoefficients c;
    c.b0 = rawB0 * invA0;
    c.b1 = rawB1 * invA0;
    c.b2 = rawB2 * invA0;
    c.a1 = rawA1 * invA0;
    c.a2 = rawA2 * invA0;
    c.isBypassed = false;

    if (!std::isfinite(c.b0) || !std::isfinite(c.b1) || !std::isfinite(c.b2) ||
        !std::isfinite(c.a1) || !std::isfinite(c.a2)) {
        return RBJBiquadCoefficients::identity();
    }
    return c;
}

struct BiquadTDF2State {
    double z1 = 0.0;
    double z2 = 0.0;

    inline double process(double x, const RBJBiquadCoefficients& c) noexcept {
        const double y = c.b0 * x + z1;
        double nz1 = c.b1 * x - c.a1 * y + z2;
        double nz2 = c.b2 * x - c.a2 * y;
        flushDenormal(nz1, kDenormalThreshold);
        flushDenormal(nz2, kDenormalThreshold);
        z1 = nz1;
        z2 = nz2;
        return std::isfinite(y) ? y : x;
    }

    inline void reset() noexcept {
        z1 = 0.0;
        z2 = 0.0;
    }
};

} // namespace booming::dsp
