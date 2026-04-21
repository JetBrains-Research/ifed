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

DictTensor BinaryDataset::extract_dict(
    const std::vector<std::string>& field_names,
    const int64_t max_records
) const {
  const int64_t n = std::min(num_records_, max_records);
  DictTensor dict;
  for (const auto& name : field_names) {
    dict.insert(name, field(name).slice(0, 0, n));
  }
  return dict;
}

std::vector<std::vector<DictTensor>> batch_dicts(
    const std::vector<DictTensor>& dicts,
    const int batch_size,
    const int64_t num_records
) {
  std::vector<std::vector<DictTensor>> result;
  result.reserve(static_cast<size_t>((num_records + batch_size - 1) / batch_size));
  for (int64_t start = 0; start < num_records; start += batch_size) {
    const int64_t end = std::min(start + static_cast<int64_t>(batch_size), num_records);
    std::vector<DictTensor> batch;
    for (const auto& dict : dicts) {
      DictTensor sliced;
      for (const auto& entry : dict) {
        sliced.insert(entry.key(), entry.value().slice(0, start, end));
      }
      batch.push_back(std::move(sliced));
    }
    result.push_back(std::move(batch));
  }
  return result;
}

