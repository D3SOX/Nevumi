#pragma once
#include <jni.h>
#include <exception>
#include <mutex>
#include <utility>

#define NEVUMI_SYSTEM(type, name) extern "C" JNIEXPORT type JNICALL Java_me_d3sox_nevumi_system_SystemNative_##name

inline JavaVM* javaMachine = nullptr;

/** Gives system threads a JNI environment for as long as they live. */
inline JNIEnv* attachedEnvironment() {
    struct Attachment {
        JNIEnv* environment = nullptr;
        bool attached = false;
        Attachment() {
            if (javaMachine->GetEnv(reinterpret_cast<void**>(&environment), JNI_VERSION_1_8) == JNI_OK) return;
            attached = javaMachine->AttachCurrentThreadAsDaemon(reinterpret_cast<void**>(&environment), nullptr) == JNI_OK;
        }
        ~Attachment() { if (attached) javaMachine->DetachCurrentThread(); }
    };
    thread_local Attachment attachment;
    return attachment.environment;
}

inline void throwJava(JNIEnv* env, const char* message) {
    env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), message);
}

/** The commands in SystemNative.kt. */
enum class MediaCommand : jint { play = 1, pause, toggle, stop, previous, next, seek };

/** The states in SystemNative.kt. */
enum class MediaState : jint { stopped, playing, paused };

/** Passes the system's media commands to Kotlin until it is closed. */
class MediaListener {
    std::mutex mutex;
    jobject listener = nullptr;
    jmethodID method = nullptr;
public:
    void open(JNIEnv* env, jobject target) {
        std::lock_guard lock(mutex);
        listener = env->NewGlobalRef(target);
        method = env->GetMethodID(env->GetObjectClass(target), "onCommand", "(IJ)V");
    }
    void close(JNIEnv* env) {
        std::lock_guard lock(mutex);
        if (listener) env->DeleteGlobalRef(std::exchange(listener, nullptr));
    }
    void send(MediaCommand command, jlong positionMs = 0) {
        auto* env = attachedEnvironment();
        if (!env) return;
        jobject target = nullptr;
        {
            std::lock_guard lock(mutex);
            if (listener) target = env->NewLocalRef(listener);
        }
        if (!target) return;
        env->CallVoidMethod(target, method, static_cast<jint>(command), positionMs);
        if (env->ExceptionCheck()) env->ExceptionClear();
        env->DeleteLocalRef(target);
    }
};

inline MediaListener mediaListener;

/** Reads a NativeMedia field. */
struct MediaFields {
    JNIEnv* env;
    jobject media;
    jclass type = env->GetObjectClass(media);
    jstring text(const char* name) const {
        return static_cast<jstring>(env->GetObjectField(media, env->GetFieldID(type, name, "Ljava/lang/String;")));
    }
    jlong number(const char* name) const { return env->GetLongField(media, env->GetFieldID(type, name, "J")); }
    double decimal(const char* name) const { return env->GetDoubleField(media, env->GetFieldID(type, name, "D")); }
    bool flag(const char* name) const { return env->GetBooleanField(media, env->GetFieldID(type, name, "Z")); }
    MediaState state() const { return static_cast<MediaState>(env->GetIntField(media, env->GetFieldID(type, "state", "I"))); }
};
