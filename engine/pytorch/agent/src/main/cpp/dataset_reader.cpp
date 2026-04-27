#include "dataset_reader.h"
#include "safetensors.h"
#include <stdexcept>
#include <algorithm>

BinaryDataset BinaryDataset::load(const std::string& path) {
  auto tensors = load_safetensors(path);
  if (tensors.empty()) {
    throw std::runtime_error("Dataset file contains no tensors: " + path);
  }

  const int64_t num_records = tensors.begin()->second.size(0);

  BinaryDataset dataset;
  dataset.num_records_ = num_records;
  dataset.fields_ = std::move(tensors);
  return dataset;
}

torch::Tensor BinaryDataset::field(const std::string& name) const {
  const auto it = fields_.find(name);
  if (it == fields_.end()) {
    throw std::runtime_error("Field not found in dataset: " + name);
  }
  return it->second;
}

DictTensor build_batch_dict(
    const std::unordered_map<std::string, torch::Tensor>& columns,
    const torch::Tensor& indices,
    const torch::Device device
) {
  DictTensor dict;
  for (const auto& [name, tensor] : columns) {
    // index_select on dim 0 keeps the rest of the shape intact and works
    // for both 1D (scalar field) and N-D (vector field) columns.
    auto selected = tensor.index_select(0, indices);
    dict.insert(name, selected.to(device));
  }
  return dict;
}

std::unordered_map<std::string, torch::Tensor> concat_dicts(
    const std::vector<DictTensor>& chunks
) {
  std::unordered_map<std::string, torch::Tensor> result;
  if (chunks.empty()) return result;

  // Collect keys from the first chunk to determine output fields.
  std::vector<std::string> keys;
  for (const auto& entry : chunks.front()) {
    keys.push_back(entry.key());
  }

  for (const auto& key : keys) {
    std::vector<torch::Tensor> parts;
    parts.reserve(chunks.size());
    for (const auto& chunk : chunks) {
      // Look up by key; every chunk must have matching keys.
      const auto it = chunk.find(key);
      if (it == chunk.end()) {
        throw std::runtime_error(
            "concat_dicts: chunk missing expected key '" + key + "'"
        );
      }
      // Store host-side (CPU) for cacheable storage.
      parts.push_back(it->value().detach().cpu());
    }
    result[key] = torch::cat(parts, /*dim=*/0);
  }
  return result;
}

