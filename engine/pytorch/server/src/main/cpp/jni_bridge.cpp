#include <jni.h>
#include <string>
#include "python_embed.h"

static std::string jstring_to_string(JNIEnv* env, jstring str) {
    if (!str) return "";
    const char* utf = env->GetStringUTFChars(str, nullptr);
    std::string result(utf);
    env->ReleaseStringUTFChars(str, utf);
    return result;
}

extern "C" {

JNIEXPORT void JNICALL
Java_org_jetbrains_ifed_engine_pytorch_server_PytorchServerBridge_nativePreloadLibpython(
    JNIEnv* env, jclass cls, jstring path
) {
    auto p = jstring_to_string(env, path);
    int result = preload_libpython_explicit(p.c_str());
    if (result != 0) {
        env->ThrowNew(
            env->FindClass("java/lang/RuntimeException"),
            get_last_python_error()
        );
    }
}

JNIEXPORT void JNICALL
Java_org_jetbrains_ifed_engine_pytorch_server_PytorchServerBridge_nativeRunPhase(
    JNIEnv* env, jclass cls,
    jstring phase, jstring serverPyPath, jstring contextJson, jstring venvPath, jstring runnerCode, jstring pythonHome
) {
    auto p = jstring_to_string(env, phase);
    auto s = jstring_to_string(env, serverPyPath);
    auto c = jstring_to_string(env, contextJson);
    auto v = jstring_to_string(env, venvPath);
    auto r = jstring_to_string(env, runnerCode);
    auto h = jstring_to_string(env, pythonHome);

    int init_result = ensure_python_initialized(v.c_str(), r.c_str(), h.empty() ? nullptr : h.c_str());
    if (init_result != 0) {
        env->ThrowNew(
            env->FindClass("java/lang/RuntimeException"),
            get_last_python_error()
        );
        return;
    }

    int result = run_server_phase(p.c_str(), s.c_str(), c.c_str());
    if (result != 0) {
        env->ThrowNew(
            env->FindClass("java/lang/RuntimeException"),
            get_last_python_error()
        );
    }
}

} // extern "C"
