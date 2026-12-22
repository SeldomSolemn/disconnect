// Text between Java and the native side, for llama_jni.cpp and voice_jni.cpp. It crosses as UTF-8 bytes in both
// directions: JNI's own string calls use a modified UTF-8 that garbles characters outside the basic plane.
#pragma once

#include <jni.h>

#include <string>

namespace disconnect {

inline std::string text_of(JNIEnv * env, jbyteArray bytes) {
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

inline jbyteArray bytes_of(JNIEnv * env, const std::string & text) {
    jbyteArray bytes = env->NewByteArray((jsize) text.size());
    if (bytes != nullptr && !text.empty()) {
        env->SetByteArrayRegion(bytes, 0, (jsize) text.size(), reinterpret_cast<const jbyte *>(text.data()));
    }
    return bytes;
}

} // namespace disconnect
