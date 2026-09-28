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
    const char* device
);

const char* get_last_training_error();
const char* get_last_training_reason();
const char* get_last_training_context();
const char* get_last_training_stage();
void pytorch_set_stage_observer(void (*observer)(const char*, void*), void* context);

const char* pytorch_gpu_device();

const char* pytorch_gpu_device_name();

#ifdef __cplusplus
}
#endif
