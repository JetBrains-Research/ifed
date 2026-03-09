#include <jni.h>
#include <string>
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
    jstring inputStatePath, jstring datasetPath,
    jstring outputStatePath
) {
    const auto model = jstring_to_string(env, modelPath);
    const auto config = jstring_to_string(env, configPath);
    const auto input = jstring_to_string(env, inputStatePath);
    const auto dataset = jstring_to_string(env, datasetPath);
    const auto output = jstring_to_string(env, outputStatePath);

    const int result = pytorch_train(
        model.c_str(), config.c_str(), input.c_str(),
        dataset.c_str(), output.c_str()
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
