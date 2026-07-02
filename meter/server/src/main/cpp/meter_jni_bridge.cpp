#include <jni.h>
#include <string>
#include "python_embed.h"

static std::string jstring_to_string(JNIEnv* env, jstring str) {
    if (!str) return "";
    const char* utf = env->GetStringUTFChars(str, nullptr);
    if (!utf) return "";  // JVM OOM pending
    std::string result(utf);
    env->ReleaseStringUTFChars(str, utf);
    return result;
}

extern "C" {

JNIEXPORT void JNICALL
Java_org_jetbrains_ifed_meter_server_EmbeddedPythonBridge_nativePreloadLibpython(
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
Java_org_jetbrains_ifed_meter_server_EmbeddedPythonBridge_nativeInvoke(
    JNIEnv* env, jclass cls,
    jstring venvPath, jstring pythonHome, jstring funcName, jstring contextJson
) {
    auto v = jstring_to_string(env, venvPath);
    auto h = jstring_to_string(env, pythonHome);
    auto f = jstring_to_string(env, funcName);
    auto c = jstring_to_string(env, contextJson);

    int init_result = ensure_python_initialized(v.c_str(), "import ifed_meter", h.empty() ? nullptr : h.c_str());
    if (init_result != 0) {
        env->ThrowNew(
            env->FindClass("java/lang/RuntimeException"),
            get_last_python_error()
        );
        return;
    }

    int result = run_ifed_meter(f.c_str(), c.c_str());
    if (result != 0) {
        env->ThrowNew(
            env->FindClass("java/lang/RuntimeException"),
            get_last_python_error()
        );
    }
}

} // extern "C"
