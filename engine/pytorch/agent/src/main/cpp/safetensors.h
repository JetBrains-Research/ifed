#pragma once

#include <torch/torch.h>
#include <string>
#include <unordered_map>

/**
 * Load tensors from a safetensors file.
 * Returns a map of tensor name -> at::Tensor.
 */
std::unordered_map<std::string, torch::Tensor> load_safetensors(const std::string& path);

/**
 * Load tensors AND the free-form `__metadata__` block from a safetensors file.
 * Metadata is a string->string map (the safetensors spec only allows string
 * values). If the file has no `__metadata__` the returned map is empty.
 */
std::pair<std::unordered_map<std::string, torch::Tensor>, std::unordered_map<std::string, std::string>>
load_safetensors_with_metadata(const std::string& path);

/**
 * Save tensors to a safetensors file.
 * Writes the standard safetensors binary format:
 *   [8 bytes: u64 LE header_size]
 *   [header_size bytes: JSON header]
 *   [tensor data bytes]
 */
void save_safetensors(
    const std::unordered_map<std::string, torch::Tensor>& tensors,
    const std::string& path
);

/**
 * Save tensors AND a `__metadata__` block. Metadata is serialized as a
 * JSON object whose values must be strings (safetensors spec).
 */
void save_safetensors_with_metadata(
    const std::unordered_map<std::string, torch::Tensor>& tensors,
    const std::unordered_map<std::string, std::string>& metadata,
    const std::string& path
);
