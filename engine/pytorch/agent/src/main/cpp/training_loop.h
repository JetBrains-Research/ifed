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
    const char* device              // "cpu", "cuda", or "mps"
);

/**
 * Run a TorchScript builder record-by-record.
 *
 * For transformers (non-empty base_dataset_path): iterates each record in the base
 * dataset, calls builder.forward(single_record_dict) per record. If the result is
 * None (Optional), the record is skipped (filtered). Non-None results are collected
 * and stacked into column tensors.
 *
 * For generators (empty base_dataset_path): calls builder.forward({}) repeatedly
 * until the builder returns None or generator_limit is reached.
 *
 * tail_size: when > 0, only the last tail_size non-None outputs are retained
 * (Unix `tail` semantics). Implemented as a bounded ring buffer so peak memory
 * is O(tail_size) regardless of source length. When <= 0, all outputs are kept.
 *
 * Returns 0 on success, -1 on failure.
 */
int pytorch_run_builder_record_by_record(
    const char* builder_path,
    const char* base_dataset_path,  // safetensors file, or "" for generators
    const char* output_path,
    long generator_limit,            // max calls for generators (ignored for transformers)
    long tail_size,                  // keep only last N outputs; 0 or negative = keep all
    const char* device               // "cpu", "cuda", or "mps"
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

#ifdef __cplusplus
}
#endif
