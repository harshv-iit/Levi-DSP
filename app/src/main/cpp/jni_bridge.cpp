#include <jni.h>

#include "native_audio_engine.h"

#include <cstdint>

namespace {

inline booming::NativeAudioEngine* fromHandle(jlong handle) noexcept {
    return reinterpret_cast<booming::NativeAudioEngine*>(static_cast<uintptr_t>(handle));
}

} // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_mardous_booming_playback_dsp_NativeDspAudioProcessor_nativeCreate(
    JNIEnv* /*env*/,
    jobject /*thiz*/
) {
    auto* engine = new booming::NativeAudioEngine();
    return static_cast<jlong>(reinterpret_cast<uintptr_t>(engine));
}

JNIEXPORT void JNICALL
Java_com_mardous_booming_playback_dsp_NativeDspAudioProcessor_nativeDestroy(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jlong handle
) {
    delete fromHandle(handle);
}

JNIEXPORT jboolean JNICALL
Java_com_mardous_booming_playback_dsp_NativeDspAudioProcessor_nativeConfigure(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jlong handle,
    jint sampleRate,
    jint channels,
    jint soxrQuality
) {
    auto* engine = fromHandle(handle);
    if (engine == nullptr) {
        return JNI_FALSE;
    }
    return engine->configure(sampleRate, channels, soxrQuality) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jint JNICALL
Java_com_mardous_booming_playback_dsp_NativeDspAudioProcessor_nativeProcess(
    JNIEnv* env,
    jobject /*thiz*/,
    jlong handle,
    jobject inDirectBuf,
    jint inFrames,
    jobject outDirectBuf,
    jint outCapFrames
) {
    auto* engine = fromHandle(handle);
    if (engine == nullptr || inDirectBuf == nullptr || outDirectBuf == nullptr) {
        return 0;
    }
    auto* inPtr = static_cast<const float*>(env->GetDirectBufferAddress(inDirectBuf));
    auto* outPtr = static_cast<float*>(env->GetDirectBufferAddress(outDirectBuf));
    if (inPtr == nullptr || outPtr == nullptr) {
        return 0;
    }
    return static_cast<jint>(engine->process(inPtr, inFrames, outPtr, outCapFrames));
}

JNIEXPORT jint JNICALL
Java_com_mardous_booming_playback_dsp_NativeDspAudioProcessor_nativeDrain(
    JNIEnv* env,
    jobject /*thiz*/,
    jlong handle,
    jobject outDirectBuf,
    jint outCapFrames
) {
    auto* engine = fromHandle(handle);
    if (engine == nullptr || outDirectBuf == nullptr) {
        return 0;
    }
    auto* outPtr = static_cast<float*>(env->GetDirectBufferAddress(outDirectBuf));
    if (outPtr == nullptr) {
        return 0;
    }
    return static_cast<jint>(engine->drain(outPtr, outCapFrames));
}

JNIEXPORT void JNICALL
Java_com_mardous_booming_playback_dsp_NativeDspAudioProcessor_nativeFlush(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jlong handle
) {
    auto* engine = fromHandle(handle);
    if (engine != nullptr) {
        engine->flush();
    }
}

JNIEXPORT void JNICALL
Java_com_mardous_booming_playback_dsp_NativeDspAudioProcessor_nativeSetQuality(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jlong handle,
    jint quality
) {
    auto* engine = fromHandle(handle);
    if (engine != nullptr) {
        engine->setQuality(quality);
    }
}

JNIEXPORT void JNICALL
Java_com_mardous_booming_playback_dsp_NativeDspAudioProcessor_nativeSetDspEnabled(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jlong handle,
    jboolean enabled
) {
    auto* engine = fromHandle(handle);
    if (engine != nullptr) {
        engine->setDspEnabled(enabled == JNI_TRUE);
    }
}

JNIEXPORT void JNICALL
Java_com_mardous_booming_playback_dsp_NativeDspAudioProcessor_nativeSetReverbPreset(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jlong handle,
    jint preset
) {
    auto* engine = fromHandle(handle);
    if (engine != nullptr) {
        engine->setReverbPreset(preset);
    }
}

JNIEXPORT void JNICALL
Java_com_mardous_booming_playback_dsp_NativeDspAudioProcessor_nativeSetReverbEnabled(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jlong handle,
    jboolean enabled
) {
    auto* engine = fromHandle(handle);
    if (engine != nullptr) {
        engine->setReverbEnabled(enabled == JNI_TRUE);
    }
}

JNIEXPORT void JNICALL
Java_com_mardous_booming_playback_dsp_NativeDspAudioProcessor_nativeSetReverbParams(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jlong handle,
    jdouble damp,
    jdouble filter,
    jdouble fade,
    jdouble preDelay,
    jdouble preDelayMix,
    jdouble size,
    jdouble mix,
    jdouble wetHpfHz,
    jboolean enabled
) {
    auto* engine = fromHandle(handle);
    if (engine != nullptr) {
        booming::dsp::ReverbParameters p{damp, filter, fade, preDelay, preDelayMix, size, mix, wetHpfHz};
        engine->updateReverb(p, enabled == JNI_TRUE);
    }
}

JNIEXPORT void JNICALL
Java_com_mardous_booming_playback_dsp_NativeDspAudioProcessor_nativeSetPreampGain(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jlong handle,
    jfloat linearGain
) {
    auto* engine = fromHandle(handle);
    if (engine != nullptr) {
        engine->updatePreampGain(linearGain);
    }
}

JNIEXPORT void JNICALL
Java_com_mardous_booming_playback_dsp_NativeDspAudioProcessor_nativeSetStereoWidth(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jlong handle,
    jfloat width
) {
    auto* engine = fromHandle(handle);
    if (engine != nullptr) {
        const double clamped = booming::dsp::StereoWidthGainLaw::clamped(static_cast<double>(width));
        engine->updateStereoWidth(clamped, false);
    }
}

JNIEXPORT void JNICALL
Java_com_mardous_booming_playback_dsp_NativeDspAudioProcessor_nativeSetBalance(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jlong handle,
    jfloat balance
) {
    auto* engine = fromHandle(handle);
    if (engine != nullptr) {
        engine->updateBalance(balance);
    }
}

JNIEXPORT void JNICALL
Java_com_mardous_booming_playback_dsp_NativeDspAudioProcessor_nativeSetMasterVolume(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jlong handle,
    jfloat volume
) {
    auto* engine = fromHandle(handle);
    if (engine != nullptr) {
        engine->updateMasterVolume(volume);
    }
}

JNIEXPORT void JNICALL
Java_com_mardous_booming_playback_dsp_NativeDspAudioProcessor_nativeSetToneAndPeq(
    JNIEnv* env,
    jobject /*thiz*/,
    jlong handle,
    jboolean eqEnabled,
    jboolean toneEnabled,
    jdouble eqPreampDb,
    jdouble bassDb,
    jdouble trebleDb,
    jdoubleArray freqs,
    jdoubleArray gains,
    jdoubleArray qs,
    jintArray types,
    jintArray routings,
    jbooleanArray enableds
) {
    auto* engine = fromHandle(handle);
    if (engine == nullptr) {
        return;
    }

    booming::dsp::PEQParameters params{};
    params.eqEnabled = (eqEnabled == JNI_TRUE);
    params.toneEnabled = (toneEnabled == JNI_TRUE);
    params.eqPreampDB = eqPreampDb;
    params.bassDB = bassDb;
    params.trebleDB = trebleDb;

    if (freqs != nullptr && gains != nullptr && qs != nullptr &&
        types != nullptr && routings != nullptr && enableds != nullptr) {
        const jsize n = env->GetArrayLength(freqs);
        const int count = (n > booming::dsp::PEQConstants::kMaxBands)
            ? booming::dsp::PEQConstants::kMaxBands
            : static_cast<int>(n);
        if (count > 0 &&
            env->GetArrayLength(gains) >= count &&
            env->GetArrayLength(qs) >= count &&
            env->GetArrayLength(types) >= count &&
            env->GetArrayLength(routings) >= count &&
            env->GetArrayLength(enableds) >= count) {
            jdouble* fPtr = env->GetDoubleArrayElements(freqs, nullptr);
            jdouble* gPtr = env->GetDoubleArrayElements(gains, nullptr);
            jdouble* qPtr = env->GetDoubleArrayElements(qs, nullptr);
            jint* tPtr = env->GetIntArrayElements(types, nullptr);
            jint* rPtr = env->GetIntArrayElements(routings, nullptr);
            jboolean* ePtr = env->GetBooleanArrayElements(enableds, nullptr);
            if (fPtr && gPtr && qPtr && tPtr && rPtr && ePtr) {
                params.bandCount = count;
                for (int i = 0; i < count; ++i) {
                    auto& band = params.bands[static_cast<std::size_t>(i)];
                    band.enabled = (ePtr[i] == JNI_TRUE);
                    band.type = static_cast<booming::dsp::FilterType>(tPtr[i]);
                    band.routing = static_cast<booming::dsp::PEQChannelRouting>(rPtr[i]);
                    band.freqHz = fPtr[i];
                    band.gainDB = gPtr[i];
                    band.q = qPtr[i];
                }
            }
            if (fPtr) env->ReleaseDoubleArrayElements(freqs, fPtr, JNI_ABORT);
            if (gPtr) env->ReleaseDoubleArrayElements(gains, gPtr, JNI_ABORT);
            if (qPtr) env->ReleaseDoubleArrayElements(qs, qPtr, JNI_ABORT);
            if (tPtr) env->ReleaseIntArrayElements(types, tPtr, JNI_ABORT);
            if (rPtr) env->ReleaseIntArrayElements(routings, rPtr, JNI_ABORT);
            if (ePtr) env->ReleaseBooleanArrayElements(enableds, ePtr, JNI_ABORT);
        }
    }

    engine->updatePEQ(params);
}

JNIEXPORT void JNICALL
Java_com_mardous_booming_playback_dsp_NativeDspAudioProcessor_nativeSetIso226Config(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jlong handle,
    jboolean enabled,
    jboolean useManualSpl,
    jdouble manualSpl,
    jdouble referencePhon,
    jdouble strengthPercent,
    jint compensationMode,
    jboolean bassEnabled,
    jdouble bassScalePercent,
    jboolean trebleEnabled,
    jdouble trebleScalePercent,
    jdouble maxBoostDb,
    jdouble maxCutDb,
    jboolean autoHeadroom,
    jdouble smoothingMs,
    jdouble appVolDb,
    jdouble sysVolDb,
    jboolean sysVolAvailable,
    jdouble rgDeltaDb
) {
    auto* engine = fromHandle(handle);
    if (engine == nullptr) {
        return;
    }

    booming::dsp::ISO226LoudnessSettings s{};
    s.enabled = (enabled == JNI_TRUE);
    s.useManualSPL = (useManualSpl == JNI_TRUE);
    s.manualSPL = manualSpl;
    s.referencePhon = referencePhon;
    s.strengthPercent = strengthPercent;
    s.compensationMode = static_cast<booming::dsp::ISO226CompensationMode>(compensationMode);
    s.bassEnabled = (bassEnabled == JNI_TRUE);
    s.bassScalePercent = bassScalePercent;
    s.trebleEnabled = (trebleEnabled == JNI_TRUE);
    s.trebleScalePercent = trebleScalePercent;
    s.maxBoostDB = maxBoostDb;
    s.maxCutDB = maxCutDb;
    s.autoHeadroom = (autoHeadroom == JNI_TRUE);
    s.smoothingMs = smoothingMs;

    engine->updateISO226(s, appVolDb, sysVolDb, sysVolAvailable == JNI_TRUE, rgDeltaDb);
}

JNIEXPORT jboolean JNICALL
Java_com_mardous_booming_playback_dsp_NativeDspAudioProcessor_nativeGetTelemetry(
    JNIEnv* env,
    jobject /*thiz*/,
    jlong handle,
    jfloatArray outArray
) {
    auto* engine = fromHandle(handle);
    if (engine == nullptr || outArray == nullptr) {
        return JNI_FALSE;
    }
    const jsize len = env->GetArrayLength(outArray);
    if (len < 2) {
        return JNI_FALSE;
    }
    if (len >= 3) {
        const auto telemetry = engine->readTelemetry(/*consumeLimiterGR=*/true);
        const jfloat values[3] = {
            telemetry.correlation,
            telemetry.sideMidDB,
            telemetry.limiterGainReductionDB
        };
        env->SetFloatArrayRegion(outArray, 0, 3, values);
    } else {
        const auto telemetry = engine->readTelemetry(/*consumeLimiterGR=*/false);
        const jfloat values[2] = {telemetry.correlation, telemetry.sideMidDB};
        env->SetFloatArrayRegion(outArray, 0, 2, values);
    }
    return JNI_TRUE;
}

} // extern "C"
