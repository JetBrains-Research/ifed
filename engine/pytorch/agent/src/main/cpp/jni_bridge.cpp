#include "org_jetbrains_ifed_engine_pytorch_agent_NativeBridge.h"
#include "native_abi_config.h"
#include "training_loop.h"
#include <new>

namespace {

struct JavaExceptionPending {};

void throw_java(JNIEnv* env, const char* type, const char* message) {
    if (env->ExceptionCheck()) return;
    auto cls = env->FindClass(type);
    if (!cls) return;
    env->ThrowNew(cls, message);
    env->DeleteLocalRef(cls);
}

template<class F>
jstring jni_call(JNIEnv* env, F&& call) noexcept {
    if (env->ExceptionCheck()) return nullptr;
    try {
        return call();
    } catch (const JavaExceptionPending&) {
        throw_java(env, "java/lang/IllegalStateException", "JNI operation failed.");
    } catch (const std::bad_alloc&) {
        throw_java(env, "java/lang/OutOfMemoryError", "Native bridge allocation failed.");
    } catch (...) {
        throw_java(env, "java/lang/IllegalStateException", "Native bridge operation failed.");
    }
    return nullptr;
}

void require_argument(JNIEnv* env, jobject value) {
    if (value) return;
    throw_java(env, "java/lang/IllegalArgumentException", "Native bridge argument must not be null.");
    throw JavaExceptionPending{};
}

class UtfChars {
public:
    UtfChars(JNIEnv* env, jstring value) : env_(env), value_(value) {
        require_argument(env, value);
        chars_ = env->GetStringUTFChars(value, nullptr);
        if (!chars_) throw JavaExceptionPending{};
    }
    ~UtfChars() { env_->ReleaseStringUTFChars(value_, chars_); }
    UtfChars(const UtfChars&) = delete;
    UtfChars& operator=(const UtfChars&) = delete;
    const char* get() const { return chars_; }
private:
    JNIEnv* env_;
    jstring value_;
    const char* chars_;
};

class StageObserver {
public:
    StageObserver(JNIEnv* env, jobject observer) : env_(env), observer_(observer) {
        require_argument(env, observer);
        auto cls = env->GetObjectClass(observer);
        if (!cls) throw JavaExceptionPending{};
        accept_ = env->GetMethodID(cls, "accept", "(Ljava/lang/Object;)V");
        env->DeleteLocalRef(cls);
        if (!accept_ || env->ExceptionCheck()) throw JavaExceptionPending{};
        pytorch_set_stage_observer([](const char* stage, void* context) {
            auto* self = static_cast<StageObserver*>(context);
            if (self->env_->ExceptionCheck()) return;
            auto value = self->env_->NewStringUTF(stage);
            if (!value) return;
            self->env_->CallVoidMethod(self->observer_, self->accept_, value);
            self->env_->DeleteLocalRef(value);
        }, this);
    }
    ~StageObserver() { pytorch_set_stage_observer(nullptr, nullptr); }
    StageObserver(const StageObserver&) = delete;
    StageObserver& operator=(const StageObserver&) = delete;
private:
    JNIEnv* env_;
    jobject observer_;
    jmethodID accept_;
};

} // namespace

extern "C" {

JNIEXPORT jstring JNICALL
Java_org_jetbrains_ifed_engine_pytorch_agent_NativeBridge_abi(JNIEnv* env, jclass cls) {
    return jni_call(env, [&] { return env->NewStringUTF(IFED_JNI_ABI); });
}

JNIEXPORT jstring JNICALL
Java_org_jetbrains_ifed_engine_pytorch_agent_NativeBridge_torchVersion(JNIEnv* env, jclass cls) {
    return jni_call(env, [&] { return env->NewStringUTF(pytorch_agent_torch_version()); });
}

JNIEXPORT jstring JNICALL
Java_org_jetbrains_ifed_engine_pytorch_agent_NativeBridge_train(
    JNIEnv* env, jclass cls,
    jstring modelPath, jstring configPath,
    jstring inputStatePath, jstring datasetDir,
    jstring outputStatePath, jstring device, jboolean allowCpuFallback, jobject observer
) {
    return jni_call(env, [&]() -> jstring {
        const UtfChars model(env, modelPath), config(env, configPath), input(env, inputStatePath),
                       ds_dir(env, datasetDir), output(env, outputStatePath), dev(env, device);
        const StageObserver callback(env, observer);
        const int result = pytorch_train(model.get(), config.get(), input.get(), ds_dir.get(),
                                         output.get(), dev.get(), 1, allowCpuFallback);
        if (env->ExceptionCheck()) return nullptr;
        return result == 0 ? nullptr : env->NewStringUTF(get_last_training_reason());
    });
}

JNIEXPORT jstring JNICALL
Java_org_jetbrains_ifed_engine_pytorch_agent_NativeBridge_failureContext(JNIEnv* env, jclass cls) {
    return jni_call(env, [&] { return env->NewStringUTF(get_last_training_context()); });
}

JNIEXPORT jstring JNICALL
Java_org_jetbrains_ifed_engine_pytorch_agent_NativeBridge_warnings(JNIEnv* env, jclass cls) {
    return jni_call(env, [&] { return env->NewStringUTF(get_last_training_warnings()); });
}

JNIEXPORT jstring JNICALL
Java_org_jetbrains_ifed_engine_pytorch_agent_NativeBridge_gpuDevice(JNIEnv* env, jclass cls) {
    return jni_call(env, [&] { return env->NewStringUTF(pytorch_gpu_device()); });
}

JNIEXPORT jstring JNICALL
Java_org_jetbrains_ifed_engine_pytorch_agent_NativeBridge_gpuDeviceName(JNIEnv* env, jclass cls) {
    return jni_call(env, [&] { return env->NewStringUTF(pytorch_gpu_device_name()); });
}

} // extern "C"
