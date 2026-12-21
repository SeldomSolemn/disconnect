// The bridge between local.qwenchat.LocalLlama and engine.cpp. Text crosses as UTF-8 bytes in both
// directions: JNI's own string calls use a modified UTF-8 that garbles characters outside the basic plane.

#include "engine.h"

#include <jni.h>

#include <string>

namespace {

std::string text_of(JNIEnv * env, jbyteArray bytes) {
    if (bytes == nullptr) {
        return "";
    }
    const jsize n = env->GetArrayLength(bytes);
    std::string text((size_t) n, '\0');
    if (n > 0) {
        env->GetByteArrayRegion(bytes, 0, n, reinterpret_cast<jbyte *>(&text[0]));
    }
    return text;
}

jbyteArray bytes_of(JNIEnv * env, const std::string & text) {
    jbyteArray bytes = env->NewByteArray((jsize) text.size());
    if (bytes != nullptr && !text.empty()) {
        env->SetByteArrayRegion(bytes, 0, (jsize) text.size(), reinterpret_cast<const jbyte *>(text.data()));
    }
    return bytes;
}

// Hands pieces to a LocalLlama.Sink. When the Java side throws, the generation is cancelled and the exception
// is left pending: no further JNI call is made, and Java sees it when the native method returns.
struct sink {
    JNIEnv *  env;
    jobject   target = nullptr;
    jmethodID piece  = nullptr;
    bool      broken = false;

    sink(JNIEnv * env, jobject target) : env(env), target(target) {
        if (target != nullptr) {
            jclass type = env->GetObjectClass(target);
            piece       = env->GetMethodID(type, "piece", "(I[B)V");
            env->DeleteLocalRef(type);
            broken = piece == nullptr; // NoSuchMethodError is pending
        }
    }

    void send(int kind, const std::string & text) {
        if (broken || target == nullptr) {
            return;
        }
        jbyteArray bytes = bytes_of(env, text);
        if (bytes != nullptr) {
            env->CallVoidMethod(target, piece, (jint) kind, bytes);
        }
        if (env->ExceptionCheck()) {
            broken = true;
            disconnect::cancel();
            return;
        }
        env->DeleteLocalRef(bytes);
    }
};

} // namespace

extern "C" {

JNIEXPORT void JNICALL Java_local_qwenchat_LocalLlama_nativeInit(JNIEnv * env, jclass, jbyteArray backend_dir) {
    disconnect::init(text_of(env, backend_dir));
}

JNIEXPORT jbyteArray JNICALL Java_local_qwenchat_LocalLlama_nativeLoad(JNIEnv * env, jclass, jbyteArray path, jint n_ctx, jint n_threads) {
    return bytes_of(env, disconnect::load(text_of(env, path), n_ctx, n_threads));
}

JNIEXPORT void JNICALL Java_local_qwenchat_LocalLlama_nativeUnload(JNIEnv *, jclass) {
    disconnect::unload();
}

JNIEXPORT jboolean JNICALL Java_local_qwenchat_LocalLlama_nativeIsLoaded(JNIEnv *, jclass) {
    return disconnect::is_loaded() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jbyteArray JNICALL Java_local_qwenchat_LocalLlama_nativeStats(JNIEnv * env, jclass) {
    return bytes_of(env, disconnect::stats());
}

JNIEXPORT jbyteArray JNICALL Java_local_qwenchat_LocalLlama_nativeGenerate(JNIEnv * env, jclass, jbyteArray prompt, jfloat temp, jfloat top_p,
                                                                           jint max_tokens, jobject target) {
    sink out(env, target);
    if (out.broken) {
        return nullptr;
    }
    const std::string result = disconnect::generate(text_of(env, prompt), temp, top_p, max_tokens,
                                                    [&out](const std::string & piece) { out.send(disconnect::DELTA_CONTENT, piece); });
    return out.broken ? nullptr : bytes_of(env, result);
}

JNIEXPORT jbyteArray JNICALL Java_local_qwenchat_LocalLlama_nativeChat(JNIEnv * env, jclass, jbyteArray messages, jbyteArray tools, jboolean thinking,
                                                                       jfloat temp, jfloat top_p, jint max_tokens, jobject target) {
    sink out(env, target);
    if (out.broken) {
        return nullptr;
    }
    const std::string result = disconnect::chat(text_of(env, messages), text_of(env, tools), thinking == JNI_TRUE, temp, top_p, max_tokens,
                                                [&out](int kind, const std::string & text) { out.send(kind, text); });
    return out.broken ? nullptr : bytes_of(env, result);
}

JNIEXPORT jbyteArray JNICALL Java_local_qwenchat_LocalLlama_nativeTemplate(JNIEnv * env, jclass, jbyteArray messages, jbyteArray tools, jboolean thinking) {
    return bytes_of(env, disconnect::apply_template(text_of(env, messages), text_of(env, tools), thinking == JNI_TRUE));
}

JNIEXPORT jbyteArray JNICALL Java_local_qwenchat_LocalLlama_nativeWarm(JNIEnv * env, jclass, jbyteArray system, jbyteArray tools, jboolean thinking) {
    return bytes_of(env, disconnect::warm(text_of(env, system), text_of(env, tools), thinking == JNI_TRUE));
}

JNIEXPORT void JNICALL Java_local_qwenchat_LocalLlama_nativeCancelWarm(JNIEnv *, jclass) {
    disconnect::cancel_warm();
}

JNIEXPORT void JNICALL Java_local_qwenchat_LocalLlama_nativeCancel(JNIEnv *, jclass) {
    disconnect::cancel();
}

JNIEXPORT void JNICALL Java_local_qwenchat_LocalLlama_nativeResume(JNIEnv * /* env */, jclass /* cls */) {
    disconnect::resume();
}

} // extern "C"
