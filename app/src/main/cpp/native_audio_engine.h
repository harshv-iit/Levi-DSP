#pragma once

#include "dsp/dattorro_reverb_dsp.h"
#include "dsp/iso226_loudness_dsp.h"
#include "dsp/parametric_eq_dsp.h"
#include "dsp/stereo_width_dsp.h"

#include <atomic>
#include <cstdint>
#include <mutex>
#include <vector>

struct soxr;
typedef struct soxr* soxr_t;

namespace booming {

/// Phase 4a native audio engine implementing the locked 11-step signal chain:
///  1. ReplayGain / preamp (smoothed linear gain before resampling)
///  2. libsoxr 48 kHz resampler (bypassed when inputSampleRate == 48000 Hz)
///  3. M/S Parametric EQ + Bass/Treble tone shelves (64-bit TDF-II)
///  4. ISO 226:2023 adaptive loudness (64-bit TDF-II)
///  5. Constant-power M/S Stereo Width
///  6. Attenuation-only stereo L/R Balance
///  7. True-stereo Dattorro Plate Reverb + Wet HPF (default: Concrete Lounge)
///  8. Read-only post-DSP telemetry (Pearson correlation & Side/Mid dB)
///  9. Post-reverb half-cosine S-curve fade envelope
/// 10. Smoothed Float master volume
/// 11. 0 dBFS channel-linked safety limiter
///
/// Strictly excluded: Linear-Phase EQ, Stage 2 Crossfade Overlap, Smoothed Mono Fold.
/// Real-time safety: zero heap allocations and zero mutex locks in process() / drain() / flush().
class NativeAudioEngine {
public:
    static constexpr int kDefaultTargetSampleRate = 48000;
    static constexpr int kQualityHQ = 0;
    static constexpr int kQualityVHQ = 1;

    NativeAudioEngine() noexcept;
    ~NativeAudioEngine() noexcept;

    NativeAudioEngine(const NativeAudioEngine&) = delete;
    NativeAudioEngine& operator=(const NativeAudioEngine&) = delete;

    /// Configures sample rate, channel count, and resampler quality off the audio thread.
    /// Pre-allocates all scratch buffers and prepares all DSP kernels.
    bool configure(int inputSampleRate, int channelCount, int soxrQuality, int maxInputFrames = 8192);

    /// Real-time audio thread processing: interleaved Float32 in -> interleaved Float32 out.
    /// Zero heap allocations, zero locks. Returns number of output frames written.
    int process(const float* inBuf, int inFrames, float* outBuf, int outCapFrames) noexcept;

    /// Drains any buffered frames remaining in libsoxr at end-of-stream and runs steps 3-11.
    /// Returns number of output frames written (0 when fully drained).
    int drain(float* outBuf, int outCapFrames) noexcept;

    /// Clears libsoxr delay state and resets DSP delay lines / filter states (seek / track change).
    void flush() noexcept;

    /// Updates target quality atomic (takes effect on next configure()).
    void setQuality(int quality) noexcept;

    /// Updates global bypass atomic (true forces bit-exact pass-through).
    void setBypass(bool bypass) noexcept;

    /// Updates Phase 4b DSP chain toggle atomic (default: enabled).
    void setDspEnabled(bool enabled) noexcept;

    /// Thread-safe UI/control-thread snapshot publishers (guarded by writer mutex).
    void updatePEQ(const dsp::PEQParameters& params) noexcept;
    dsp::ISO226Readout updateISO226(
        const dsp::ISO226LoudnessSettings& settings,
        double appVolDB,
        double sysVolDB,
        bool sysVolAvailable,
        double rgDeltaDB,
        double stage1PreampDB = 0.0,
        double peqPreampDB = 0.0,
        double peqMaxBoostDB = 0.0,
        bool force = false
    ) noexcept;
    void updateReverb(const dsp::ReverbParameters& params, bool enabled) noexcept;
    void setReverbPreset(int preset) noexcept;
    void setReverbEnabled(bool enabled) noexcept;
    void updatePreampGain(float linearGain) noexcept;
    void updateStereoWidth(double sliderValue, bool bypassed) noexcept;
    void updateBalance(float balance) noexcept;
    void updateMasterVolume(float volume) noexcept;

    dsp::StereoWidthTelemetry readTelemetry(bool consumeLimiterGR = true) const noexcept {
        return stereoWidthState_.readTelemetry(consumeLimiterGR);
    }
    float consumeLimiterGainReductionDB() const noexcept {
        return stereoWidthState_.consumeLimiterGainReductionDB();
    }

    int inputSampleRate() const noexcept { return inputSampleRate_; }
    int channelCount() const noexcept { return channelCount_; }
    int targetSampleRate() const noexcept { return targetSampleRate_.load(std::memory_order_relaxed); }
    int quality() const noexcept { return soxrQuality_.load(std::memory_order_relaxed); }
    bool isBypassed() const noexcept { return bypass_.load(std::memory_order_relaxed); }
    bool isDspEnabled() const noexcept { return dspEnabled_.load(std::memory_order_relaxed); }
    bool isSoxrBypassed() const noexcept { return soxr_ == nullptr; }
    bool isReverbTankDirty() const noexcept { return reverb_.isTankDirty(); }
    int reverbPreset() const noexcept { return reverbPreset_.load(std::memory_order_relaxed); }

private:
    void destroySoxr() noexcept;
    void runPostResampleChain(float* outBuf, int outFrames) noexcept;

    // Writer-side mutex protecting DoubleBufferMailbox<T>::publish() calls from concurrent UI threads.
    // NEVER acquired on the real-time audio thread.
    std::mutex stateWriterMutex_;

    std::atomic<bool> bypass_{false};
    std::atomic<bool> dspEnabled_{true};
    std::atomic<int> soxrQuality_{kQualityHQ};
    std::atomic<int> targetSampleRate_{kDefaultTargetSampleRate};
    std::atomic<int> reverbPreset_{0};
    dsp::ReverbParameters currentReverbParams_ = dsp::ReverbParameters::concreteLounge();

    int inputSampleRate_ = 0;
    int channelCount_ = 0;
    int configuredQuality_ = kQualityHQ;

    uint64_t totalInputFrames_ = 0;
    uint64_t totalOutputFrames_ = 0;

    soxr_t soxr_ = nullptr;

    // DSP states & kernels (all buffers pre-allocated in configure()).
    dsp::PEQDSPState peqState_{};
    dsp::ParametricEQKernel peq_{};

    dsp::ISO226DSPState iso226State_{};
    dsp::ISO226LoudnessKernel iso226_{};

    dsp::StereoWidthDSPState stereoWidthState_{};
    dsp::StereoWidthKernel stereoWidth_{};

    dsp::ReverbDSPState reverbState_{};
    dsp::DattorroPlateReverbKernel reverb_{};

    // Pre-allocated scratch buffers sized in configure() (never allocated in process()).
    std::vector<float> inScratch_;
    std::vector<float> outScratch_;
    std::vector<float> workL_;
    std::vector<float> workR_;
};

} // namespace booming
