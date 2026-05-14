#include <jni.h>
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

JNIEXPORT jint JNICALL
Java_org_jetbrains_ifed_engine_pytorch_agent_LibtorchBridge_nativeTrain(
    JNIEnv* env, jclass cls,
    jstring modelPath, jstring configPath,
    jstring inputStatePath, jstring datasetDir,
    jstring outputStatePath, jstring device,
    jstring cacheDir
) {
    const auto model = jstring_to_string(env, modelPath);
    const auto config = jstring_to_string(env, configPath);
    const auto input = jstring_to_string(env, inputStatePath);
    const auto ds_dir = jstring_to_string(env, datasetDir);
    const auto output = jstring_to_string(env, outputStatePath);
    const auto dev = jstring_to_string(env, device);
    const auto cache = jstring_to_string(env, cacheDir);

    const int result = pytorch_train(
        model.c_str(), config.c_str(), input.c_str(),
        ds_dir.c_str(), output.c_str(), dev.c_str(),
        cache.c_str()
    );

    if (result != 0) {
        env->ThrowNew(
            env->FindClass("java/lang/RuntimeException"),
            get_last_training_error()
        );
    }
    return result;
}

JNIEXPORT jstring JNICALL
Java_org_jetbrains_ifed_engine_pytorch_agent_LibtorchBridge_nativeGpuDevice(
    JNIEnv* env, jclass cls
) {
    const char* device = pytorch_gpu_device();
    return env->NewStringUTF(device);
}

JNIEXPORT jstring JNICALL
Java_org_jetbrains_ifed_engine_pytorch_agent_LibtorchBridge_nativeGpuDeviceName(
    JNIEnv* env, jclass cls
) {
    const char* name = pytorch_gpu_device_name();
    return env->NewStringUTF(name);
}

JNIEXPORT jint JNICALL
Java_org_jetbrains_ifed_engine_pytorch_agent_LibtorchBridge_nativeRunBatchConverter(
    JNIEnv* env, jclass cls,
    jstring converterPath, jstring sourceDatasetsJson, jstring outputPath,
    jstring device
) {
    const auto converter = jstring_to_string(env, converterPath);
    const auto sources_json = jstring_to_string(env, sourceDatasetsJson);
    const auto output = jstring_to_string(env, outputPath);
    const auto dev = jstring_to_string(env, device);

    const int result = pytorch_run_batch_converter(
        converter.c_str(), sources_json.c_str(), output.c_str(), dev.c_str()
    );

    if (result != 0) {
        env->ThrowNew(
            env->FindClass("java/lang/RuntimeException"),
            get_last_training_error()
        );
    }
    return result;
}

} // extern "C"
