#pragma once

#include <string>

#ifdef __cplusplus
extern "C" {
#endif

int pytorch_train(
    const char* model_path,
    const char* config_path,
    const char* input_state_path,
    const char* dataset_dir,
    const char* output_state_path,
    const char* device,
    const char* cache_dir
);

const char* get_last_training_error();

const char* pytorch_gpu_device();

const char* pytorch_gpu_device_name();

#ifdef __cplusplus
}
#endif
