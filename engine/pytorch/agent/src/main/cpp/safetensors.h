#pragma once

#include <torch/torch.h>
#include <ATen/core/ivalue.h>
#include <string>
#include <unordered_map>

std::unordered_map<std::string, torch::Tensor> load_safetensors(const std::string& path);

// Returns (tensors, metadata); metadata is empty if the file has no `__metadata__` block.
std::pair<std::unordered_map<std::string, torch::Tensor>, std::unordered_map<std::string, std::string>>
load_safetensors_with_metadata(const std::string& path);

void save_safetensors(
    const std::unordered_map<std::string, torch::Tensor>& tensors,
    const std::string& path
);

void save_safetensors_with_metadata(
    const std::unordered_map<std::string, torch::Tensor>& tensors,
    const std::unordered_map<std::string, std::string>& metadata,
    const std::string& path
);

// Single-blob with IFED magic + version; consumed by `runner.py::_load_state`'s IFED branch.
void write_state_for_server(const c10::IValue& value, const std::string& path);

// Reads the TorchScript zip-archive `runner.py::_save_state` writes.
c10::IValue read_state_from_server(const std::string& path);
