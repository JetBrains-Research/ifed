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
    const char* dataset_path,       // dataset file (safetensors), "" for none
    const char* output_state_path   // output weights (safetensors)
);

/**
 * Run a TorchScript builder function. Accepts column arrays as input,
 * produces a safetensors file as output.
 *
 * field_count: number of input fields (0 for generator builders)
 * field_names, field_dtypes: parallel arrays of field metadata
 * field_shapes, field_shape_dims: shape of each field (shape_dims[i] = number of dims for field i)
 * field_data, field_data_sizes: raw byte arrays for each field
 *
 * Returns 0 on success, -1 on failure.
 */
int pytorch_run_builder(
    const char* builder_path,
    const char* output_path,
    int field_count,
    const char** field_names,
    const char** field_dtypes,
    const int** field_shapes,
    const int* field_shape_dims,
    const void** field_data,
    const long* field_data_sizes
);

/**
 * Run a TorchScript builder function using file-based I/O.
 * Loads base dataset from a safetensors file (or empty dict if base_dataset_path is ""),
 * runs builder.forward({input_dict}), saves output to safetensors.
 *
 * Returns 0 on success, -1 on failure.
 */
int pytorch_run_builder_from_file(
    const char* builder_path,
    const char* base_dataset_path,  // safetensors file, or "" for generators
    const char* output_path
);

/**
 * Get the last training error message after a failed call.
 */
const char* get_last_training_error();

#ifdef __cplusplus
}
#endif
