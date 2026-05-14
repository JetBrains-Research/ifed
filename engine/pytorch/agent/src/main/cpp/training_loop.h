#pragma once

#include <string>

#ifdef __cplusplus
extern "C" {
#endif

/**
 * Core training function. Loads a TorchScript model, applies weights from safetensors,
 * runs training loop on a dataset (safetensors), and saves updated weights.
 *
 * Returns 0 on success, -1 on failure.
 * On failure, get_last_training_error() returns the error message.
 */
int pytorch_train(
    const char* model_path,         // TorchScript model (.pt)
    const char* config_path,        // training config (.json)
    const char* input_state_path,   // input weights (safetensors)
    const char* dataset_dir,        // directory with per-dataset safetensors files, "" for none
    const char* output_state_path,  // output weights (safetensors)
    const char* device,             // "cpu", "cuda", or "mps"
    const char* cache_dir           // stable dir for cross-iteration preprocess cache ("" = off)
);

/**
 * Get the last training error message after a failed call.
 */
const char* get_last_training_error();

/**
 * Detect the best available GPU device.
 * Returns "cuda" if CUDA is available, "mps" if MPS is available, "cpu" otherwise.
 */
const char* pytorch_gpu_device();

/**
 * Get the name of the available GPU device.
 * Returns CUDA device name, "Apple Metal GPU", or empty string.
 */
const char* pytorch_gpu_device_name();

int pytorch_run_batch_converter(
    const char* converter_path,
    const char* source_datasets_json,
    const char* output_path,
    const char* device
);

#ifdef __cplusplus
}
#endif
