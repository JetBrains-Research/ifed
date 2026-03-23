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
