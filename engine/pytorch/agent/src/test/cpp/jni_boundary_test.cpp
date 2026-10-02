#include "org_jetbrains_ifed_engine_pytorch_agent_NativeBridge.h"
#include "training_loop.h"
#include <array>
#include <iostream>
#include <new>
#include <stdexcept>
#include <string>
#include <utility>

namespace {

void require(bool condition, const char* message) {
    if (!condition) throw std::runtime_error(message);
}

enum class Fault { NONE, ALLOCATION, STANDARD, UNKNOWN };
enum class Site { TRAIN, CONTEXT, DEVICE, DEVICE_NAME, VERSION, STRING };
struct State {
    Fault fault = Fault::NONE;
    Site site = Site::TRAIN;
    bool pending = false;
    bool callback_failure = false;
    bool lookup_failure = false;
    bool class_failure = false;
    bool throw_class_failure = false;
    bool string_failure = false;
    int conversion_failure = -1;
    int acquired = 0;
    int released = 0;
    int local_refs = 0;
    int trained = 0;
    int callbacks = 0;
    int throws = 0;
    std::string exception_type;
    std::string message;
    std::string result;
    std::array<bool, 6> active{};
} state;

std::array<_jstring, 6> inputs;
_jobject observer;
_jclass klass;
_jstring output;
const std::array<const char*, 6> values{"model", "config", "input", "dataset", "output", "cpu"};
pytorch_stage_observer stage_observer = nullptr;
void* stage_context = nullptr;

void inject(Site site) {
    if (state.site != site) return;
    switch (state.fault) {
        case Fault::ALLOCATION: throw std::bad_alloc();
        case Fault::STANDARD: throw std::runtime_error("PRIVATE_NATIVE_ERROR");
        case Fault::UNKNOWN: throw 42;
        case Fault::NONE: return;
    }
}

jboolean JNICALL exception_check(JNIEnv*) { return state.pending; }

const char* JNICALL get_utf(JNIEnv*, jstring value, jboolean*) {
    require(!state.pending, "Conversion attempted with a pending exception");
    for (size_t i = 0; i < inputs.size(); ++i) {
        if (value != &inputs[i]) continue;
        if (static_cast<int>(i) == state.conversion_failure) {
            state.pending = true;
            state.exception_type = "original/OutOfMemoryError";
            return nullptr;
        }
        state.active[i] = true;
        ++state.acquired;
        return values[i];
    }
    throw std::runtime_error("Unexpected string argument");
}

void JNICALL release_utf(JNIEnv*, jstring value, const char* chars) {
    for (size_t i = 0; i < inputs.size(); ++i) {
        if (value != &inputs[i]) continue;
        require(state.active[i] && chars == values[i], "Invalid UTF buffer release");
        state.active[i] = false;
        ++state.released;
        return;
    }
    throw std::runtime_error("Unexpected release");
}

jclass JNICALL object_class(JNIEnv*, jobject) {
    if (state.class_failure) {
        state.pending = true;
        state.exception_type = "original/ClassError";
        return nullptr;
    }
    ++state.local_refs;
    return &klass;
}

jmethodID JNICALL method_id(JNIEnv*, jclass, const char*, const char*) {
    if (state.lookup_failure) {
        state.pending = true;
        state.exception_type = "original/NoSuchMethodError";
        return nullptr;
    }
    return reinterpret_cast<jmethodID>(&observer);
}

jstring JNICALL new_string(JNIEnv*, const char* value) {
    require(!state.pending, "String creation attempted with a pending exception");
    inject(Site::STRING);
    if (state.string_failure) {
        state.pending = true;
        state.exception_type = "original/OutOfMemoryError";
        return nullptr;
    }
    state.result = value;
    ++state.local_refs;
    return &output;
}

void JNICALL delete_ref(JNIEnv*, jobject) { --state.local_refs; }

void JNICALL call_void(JNIEnv*, jobject, jmethodID, va_list) {
    ++state.callbacks;
    if (state.callback_failure) {
        state.pending = true;
        state.exception_type = "original/CallbackError";
    }
}

jclass JNICALL find_class(JNIEnv*, const char* type) {
    require(!state.pending, "Exception translation replaced a pending exception");
    if (state.throw_class_failure) {
        state.pending = true;
        state.exception_type = "original/ExceptionClassError";
        return nullptr;
    }
    state.exception_type = type;
    ++state.local_refs;
    return &klass;
}

jint JNICALL throw_new(JNIEnv*, jclass, const char* message) {
    state.pending = true;
    state.message = message;
    ++state.throws;
    return JNI_OK;
}

JNIEnv_ env;

jstring train(int null_argument = -1, bool null_observer = false) {
    std::array<jstring, 6> args;
    for (size_t i = 0; i < args.size(); ++i) args[i] = static_cast<int>(i) == null_argument ? nullptr : &inputs[i];
    return Java_org_jetbrains_ifed_engine_pytorch_agent_NativeBridge_train(
        &env, nullptr, args[0], args[1], args[2], args[3], args[4], args[5], false, null_observer ? nullptr : &observer);
}

void clean() {
    require(state.acquired == state.released, "Leaked UTF buffer");
    for (bool active : state.active) require(!active, "UTF buffer still active");
    require(state.local_refs == 0, "Leaked local reference");
    require(!stage_observer && !stage_context, "Dangling stage observer");
}

void reset() {
    clean();
    state = State{};
}

void test_training() {
    for (int index = 0; index < 6; ++index) {
        reset();
        state.conversion_failure = index;
        require(train() == nullptr, "Conversion failure returned a result");
        require(state.exception_type == "original/OutOfMemoryError" && state.throws == 0,
                "Lost original JVM exception");
        require(state.acquired == index && state.trained == 0, "Training continued after conversion failure");
        clean();

        reset();
        require(train(index) == nullptr, "Null argument accepted");
        require(state.exception_type == "java/lang/IllegalArgumentException" && state.trained == 0,
                "Null argument was not rejected safely");
        clean();
    }
    reset();
    require(train(-1, true) == nullptr && state.exception_type == "java/lang/IllegalArgumentException",
            "Null observer accepted");
    clean();

    for (int failure = 0; failure < 4; ++failure) {
        reset();
        state.class_failure = failure == 0;
        state.lookup_failure = failure == 1;
        state.callback_failure = failure == 2;
        state.string_failure = failure == 3;
        require(train() == nullptr && state.pending && state.throws == 0, "JVM exception not preserved");
        require(state.trained == (failure >= 2 ? 1 : 0), "Unexpected training invocation");
        require(state.callbacks == (failure == 2 ? 1 : 0), "Callback invoked after JNI failure");
        clean();
    }

    for (auto fault : {Fault::ALLOCATION, Fault::STANDARD, Fault::UNKNOWN}) {
        reset();
        state.fault = fault;
        require(train() == nullptr && state.trained == 1, "Native failure was not contained");
        require(state.exception_type == (fault == Fault::ALLOCATION ? "java/lang/OutOfMemoryError" :
                                         "java/lang/IllegalStateException"), "Wrong translated exception");
        require(state.message.find("PRIVATE") == std::string::npos, "Native exception text leaked");
        clean();
        reset();
        require(train() == nullptr && !state.pending && state.callbacks == 2, "Next call failed after recovery");
        clean();
    }

    reset();
    state.callback_failure = true;
    state.fault = Fault::ALLOCATION;
    require(train() == nullptr && state.exception_type == "original/CallbackError" && state.throws == 0,
            "Native exception replaced pending callback exception");
    clean();

    reset();
    state.fault = Fault::ALLOCATION;
    state.throw_class_failure = true;
    require(train() == nullptr && state.exception_type == "original/ExceptionClassError", "Exception lookup failure lost");
    clean();
}

void test_exports() {
    using Entry = jstring (*)(JNIEnv*, jclass);
    const std::array<std::pair<Entry, Site>, 5> entries{{
        {Java_org_jetbrains_ifed_engine_pytorch_agent_NativeBridge_abi, Site::STRING},
        {Java_org_jetbrains_ifed_engine_pytorch_agent_NativeBridge_torchVersion, Site::VERSION},
        {Java_org_jetbrains_ifed_engine_pytorch_agent_NativeBridge_failureContext, Site::CONTEXT},
        {Java_org_jetbrains_ifed_engine_pytorch_agent_NativeBridge_gpuDevice, Site::DEVICE},
        {Java_org_jetbrains_ifed_engine_pytorch_agent_NativeBridge_gpuDeviceName, Site::DEVICE_NAME},
    }};
    for (auto [entry, site] : entries) {
        for (auto fault : {Fault::ALLOCATION, Fault::STANDARD, Fault::UNKNOWN}) {
            reset();
            state.site = site;
            state.fault = fault;
            require(entry(&env, nullptr) == nullptr && state.pending && state.throws == 1,
                    "Exception escaped native entry point");
            require(state.message.find("PRIVATE") == std::string::npos, "Exception text leaked");
            clean();
        }
        reset();
        state.string_failure = true;
        require(entry(&env, nullptr) == nullptr && state.throws == 0 && state.pending, "Result allocation failure lost");
        reset();
        state.pending = true;
        require(entry(&env, nullptr) == nullptr && state.throws == 0, "Pending exception ignored");
        reset();
        auto result = entry(&env, nullptr);
        require(result && !state.pending, "Successful entry point failed");
        env.DeleteLocalRef(result);
        clean();
    }
}

} // namespace

extern "C" {
int pytorch_train(const char* model, const char* config, const char* input, const char* dataset,
                  const char* result, const char* device, int progress, int allow_cpu_fallback) {
    ++state.trained;
    const std::array<const char*, 6> args{model, config, input, dataset, result, device};
    for (size_t i = 0; i < args.size(); ++i) require(args[i] == values[i], "UTF buffer was copied or released early");
    require(progress == 1 && stage_observer && stage_context, "Missing progress observer");
    stage_observer("MODEL_LOADING", stage_context);
    inject(Site::TRAIN);
    stage_observer("TRAINING", stage_context);
    return 0;
}
void pytorch_set_stage_observer(pytorch_stage_observer callback, void* context) {
    stage_observer = callback;
    stage_context = context;
}
const char* get_last_training_warnings() { return "[]"; }
const char* get_last_training_reason() { return "UNKNOWN"; }
const char* get_last_training_context() { inject(Site::CONTEXT); return "null"; }
const char* pytorch_gpu_device() { inject(Site::DEVICE); return "cpu"; }
const char* pytorch_gpu_device_name() { inject(Site::DEVICE_NAME); return ""; }
const char* pytorch_agent_torch_version() { inject(Site::VERSION); return "2.14.0"; }
}

int main() {
    JNINativeInterface_ functions{};
    functions.ExceptionCheck = exception_check;
    functions.GetStringUTFChars = get_utf;
    functions.ReleaseStringUTFChars = release_utf;
    functions.GetObjectClass = object_class;
    functions.GetMethodID = method_id;
    functions.NewStringUTF = new_string;
    functions.DeleteLocalRef = delete_ref;
    functions.CallVoidMethodV = call_void;
    functions.FindClass = find_class;
    functions.ThrowNew = throw_new;
    env.functions = &functions;
    try {
        test_training();
        test_exports();
        clean();
        std::cout << "JNI boundary tests passed\n";
        return 0;
    } catch (const std::exception& error) {
        std::cerr << error.what() << '\n';
        return 1;
    }
}
