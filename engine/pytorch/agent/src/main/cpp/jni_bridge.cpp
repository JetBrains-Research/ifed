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

JNIEXPORT jint JNICALL
Java_org_jetbrains_ifed_engine_pytorch_agent_LibtorchBridge_nativeRunBuilder(
    JNIEnv* env, jclass cls,
    jstring builderPath, jstring outputPath,
    jobjectArray fieldNames, jobjectArray fieldDtypes,
    jobjectArray fieldShapes, jobjectArray fieldData
) {
    const auto builder = jstring_to_string(env, builderPath);
    const auto output = jstring_to_string(env, outputPath);
    const int field_count = env->GetArrayLength(fieldNames);

    // Convert field metadata from Java arrays
    std::vector<std::string> names(field_count), dtypes(field_count);
    std::vector<const char*> name_ptrs(field_count), dtype_ptrs(field_count);
    std::vector<std::vector<int>> shapes(field_count);
    std::vector<const int*> shape_ptrs(field_count);
    std::vector<int> shape_dims(field_count);
    std::vector<const void*> data_ptrs(field_count);
    std::vector<long> data_sizes(field_count);
    std::vector<jintArray> shape_arrays(field_count);
    std::vector<jbyteArray> data_arrays(field_count);
    std::vector<jint*> shape_elements(field_count);
    std::vector<jbyte*> data_elements(field_count);

    for (int i = 0; i < field_count; i++) {
        names[i] = jstring_to_string(env, (jstring)env->GetObjectArrayElement(fieldNames, i));
        name_ptrs[i] = names[i].c_str();
        dtypes[i] = jstring_to_string(env, (jstring)env->GetObjectArrayElement(fieldDtypes, i));
        dtype_ptrs[i] = dtypes[i].c_str();

        shape_arrays[i] = (jintArray)env->GetObjectArrayElement(fieldShapes, i);
        shape_dims[i] = env->GetArrayLength(shape_arrays[i]);
        shape_elements[i] = env->GetIntArrayElements(shape_arrays[i], nullptr);
        shapes[i].assign(shape_elements[i], shape_elements[i] + shape_dims[i]);
        shape_ptrs[i] = shapes[i].data();

        data_arrays[i] = (jbyteArray)env->GetObjectArrayElement(fieldData, i);
        data_sizes[i] = env->GetArrayLength(data_arrays[i]);
        data_elements[i] = env->GetByteArrayElements(data_arrays[i], nullptr);
        data_ptrs[i] = data_elements[i];
    }

    const int result = pytorch_run_builder(
        builder.c_str(), output.c_str(), field_count,
        name_ptrs.data(), dtype_ptrs.data(),
        shape_ptrs.data(), shape_dims.data(),
        data_ptrs.data(), data_sizes.data()
    );

    // Release JNI arrays
    for (int i = 0; i < field_count; i++) {
        env->ReleaseIntArrayElements(shape_arrays[i], shape_elements[i], JNI_ABORT);
        env->ReleaseByteArrayElements(data_arrays[i], data_elements[i], JNI_ABORT);
    }

    if (result != 0) {
        env->ThrowNew(
            env->FindClass("java/lang/RuntimeException"),
            get_last_training_error()
        );
    }
    return result;
}

JNIEXPORT jint JNICALL
Java_org_jetbrains_ifed_engine_pytorch_agent_LibtorchBridge_nativeRunBuilderFromFile(
    JNIEnv* env, jclass cls,
    jstring builderPath, jstring baseDatasetPath, jstring outputPath
) {
    const auto builder = jstring_to_string(env, builderPath);
    const auto baseDataset = jstring_to_string(env, baseDatasetPath);
    const auto output = jstring_to_string(env, outputPath);

    const int result = pytorch_run_builder_from_file(
        builder.c_str(), baseDataset.c_str(), output.c_str()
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
