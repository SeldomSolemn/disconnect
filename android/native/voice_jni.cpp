// The bridge between com.seldomsolemn.disconnect.LocalVoice and voice.cpp. Text crosses as UTF-8 bytes (jni_bytes.h), sound
// as arrays of floats.

#include "jni_bytes.h"
#include "voice.h"

#include <jni.h>

#include <string>
#include <vector>

namespace {

using disconnect::bytes_of;
using disconnect::text_of;
namespace voice = disconnect::voice;

// Hands pieces of sound to a LocalVoice.Sink. When the Java side throws, or says it wants no more, speaking
// ends; an exception is left pending for Java to see when the native method returns.
struct sound_sink {
    JNIEnv *  env;
    jobject   target = nullptr;
    jmethodID audio  = nullptr;
    bool      broken = false;

    sound_sink(JNIEnv * env, jobject target) : env(env), target(target) {
        if (target != nullptr) {
            jclass type = env->GetObjectClass(target);
            audio       = env->GetMethodID(type, "audio", "([F)Z");
            env->DeleteLocalRef(type);
            broken = audio == nullptr; // NoSuchMethodError is pending
        }
    }

    bool send(const float * pcm, size_t n) {
        if (broken || target == nullptr) {
            return !broken;
        }
        jfloatArray samples = env->NewFloatArray((jsize) n);
        if (samples == nullptr) {
            broken = true; // OutOfMemoryError is pending
            return false;
        }
        env->SetFloatArrayRegion(samples, 0, (jsize) n, pcm);
        const jboolean more = env->CallBooleanMethod(target, audio, samples);
        if (env->ExceptionCheck()) {
            broken = true;
            return false;
        }
        env->DeleteLocalRef(samples);
        return more == JNI_TRUE;
    }
};

} // namespace

extern "C" {

JNIEXPORT jbyteArray JNICALL Java_com_seldomsolemn_disconnect_LocalVoice_nativeSttLoad(JNIEnv * env, jclass, jbyteArray path) {
    return bytes_of(env, voice::stt_load(text_of(env, path)));
}

JNIEXPORT void JNICALL Java_com_seldomsolemn_disconnect_LocalVoice_nativeSttUnload(JNIEnv *, jclass) {
    voice::stt_unload();
}

JNIEXPORT jboolean JNICALL Java_com_seldomsolemn_disconnect_LocalVoice_nativeSttLoaded(JNIEnv *, jclass) {
    return voice::stt_loaded() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jbyteArray JNICALL Java_com_seldomsolemn_disconnect_LocalVoice_nativeSttTranscribe(JNIEnv * env, jclass, jfloatArray samples, jint n) {
    std::vector<float> sound;
    if (samples != nullptr && n > 0) {
        const jsize have = env->GetArrayLength(samples);
        sound.resize((size_t) (n < have ? n : have));
        env->GetFloatArrayRegion(samples, 0, (jsize) sound.size(), sound.data());
    }
    return bytes_of(env, voice::stt_transcribe(sound.data(), sound.size()));
}

JNIEXPORT void JNICALL Java_com_seldomsolemn_disconnect_LocalVoice_nativeSttCancel(JNIEnv *, jclass) {
    voice::stt_cancel();
}

JNIEXPORT jbyteArray JNICALL Java_com_seldomsolemn_disconnect_LocalVoice_nativeTtsLoad(JNIEnv * env, jclass, jbyteArray model, jbyteArray voices) {
    return bytes_of(env, voice::tts_load(text_of(env, model), text_of(env, voices)));
}

JNIEXPORT void JNICALL Java_com_seldomsolemn_disconnect_LocalVoice_nativeTtsUnload(JNIEnv *, jclass) {
    voice::tts_unload();
}

JNIEXPORT jboolean JNICALL Java_com_seldomsolemn_disconnect_LocalVoice_nativeTtsLoaded(JNIEnv *, jclass) {
    return voice::tts_loaded() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jbyteArray JNICALL Java_com_seldomsolemn_disconnect_LocalVoice_nativeTtsInfo(JNIEnv * env, jclass) {
    return bytes_of(env, voice::tts_info());
}

JNIEXPORT jbyteArray JNICALL Java_com_seldomsolemn_disconnect_LocalVoice_nativeTtsSpeak(JNIEnv * env, jclass, jbyteArray text, jbyteArray name, jobject target) {
    sound_sink out(env, target);
    if (out.broken) {
        return nullptr;
    }
    const std::string result =
        voice::tts_speak(text_of(env, text), text_of(env, name), [&out](const float * pcm, size_t n) { return out.send(pcm, n); });
    return out.broken ? nullptr : bytes_of(env, result);
}

JNIEXPORT void JNICALL Java_com_seldomsolemn_disconnect_LocalVoice_nativeTtsCancel(JNIEnv *, jclass) {
    voice::tts_cancel();
}

} // extern "C"
