#include "org_jetbrains_ifed_engine_pytorch_agent_NativeBridge.h"
#include "native_abi_config.h"
#include <string>
#include <vector>
#include "training_loop.h"

static std::string jstring_to_string(JNIEnv* env, jstring str) {
    if (!str) return "";
    const char* utf = env->GetStringUTFChars(str, nullptr);
    std::string result(utf);
    env->ReleaseStringUTFChars(str, utf);
    return result;
}

extern "C" {

JNIEXPORT jstring JNICALL
Java_org_jetbrains_ifed_engine_pytorch_agent_NativeBridge_abi(JNIEnv* env, jclass cls) {
    return env->NewStringUTF(IFED_JNI_ABI);
}

JNIEXPORT jstring JNICALL
Java_org_jetbrains_ifed_engine_pytorch_agent_NativeBridge_torchVersion(JNIEnv* env, jclass cls) {
    return env->NewStringUTF(pytorch_agent_torch_version());
}


JNIEXPORT jstring JNICALL
Java_org_jetbrains_ifed_engine_pytorch_agent_NativeBridge_train(
    JNIEnv* env, jclass cls,
    jstring modelPath, jstring configPath,
    jstring inputStatePath, jstring datasetDir,
    jstring outputStatePath, jstring device, jobject observer
) {
    const auto model = jstring_to_string(env, modelPath);
    const auto config = jstring_to_string(env, configPath);
    const auto input = jstring_to_string(env, inputStatePath);
    const auto ds_dir = jstring_to_string(env, datasetDir);
    const auto output = jstring_to_string(env, outputStatePath);
    const auto dev = jstring_to_string(env, device);

    struct StageObserver { JNIEnv* env; jobject callback; jmethodID accept; };
    auto callback_class = env->GetObjectClass(observer);
    if (!callback_class) return nullptr;
    auto accept = env->GetMethodID(callback_class, "accept", "(Ljava/lang/Object;)V");
    env->DeleteLocalRef(callback_class);
    if (!accept || env->ExceptionCheck()) return nullptr;
    StageObserver callback{env, observer, accept};
    pytorch_set_stage_observer([](const char* stage, void* context) {
        auto* callback = static_cast<StageObserver*>(context);
        if (callback->env->ExceptionCheck()) return;
        auto value = callback->env->NewStringUTF(stage);
        if (!value) return;
        callback->env->CallVoidMethod(callback->callback, callback->accept, value);
        callback->env->DeleteLocalRef(value);
    }, &callback);
    const int result = pytorch_train(
        model.c_str(), config.c_str(), input.c_str(),
        ds_dir.c_str(), output.c_str(), dev.c_str(), 1
    );

    pytorch_set_stage_observer(nullptr, nullptr);
    if (env->ExceptionCheck()) return nullptr;
    return result == 0 ? nullptr : env->NewStringUTF(get_last_training_reason());
}

JNIEXPORT jstring JNICALL
Java_org_jetbrains_ifed_engine_pytorch_agent_NativeBridge_failureContext(JNIEnv* env, jclass cls) {
    return env->NewStringUTF(get_last_training_context());
}

JNIEXPORT jstring JNICALL
Java_org_jetbrains_ifed_engine_pytorch_agent_NativeBridge_gpuDevice(
    JNIEnv* env, jclass cls
) {
    const char* device = pytorch_gpu_device();
    return env->NewStringUTF(device);
}

JNIEXPORT jstring JNICALL
Java_org_jetbrains_ifed_engine_pytorch_agent_NativeBridge_gpuDeviceName(
    JNIEnv* env, jclass cls
) {
    const char* name = pytorch_gpu_device_name();
    return env->NewStringUTF(name);
}

} // extern "C"
