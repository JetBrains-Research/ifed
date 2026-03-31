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

torch::Tensor BinaryDataset::extract_inputs(
    const std::vector<std::string>& input_fields,
    const torch::ScalarType dtype,
    const int64_t max_records
) const {
  const int64_t n = std::min(num_records_, max_records);
  std::vector<torch::Tensor> parts;
  for (const auto& f : input_fields) {
    auto t = field(f).slice(0, 0, n).to(dtype);
    if (t.dim() == 1) t = t.unsqueeze(1);
    parts.push_back(t);
  }
  return torch::cat(parts, 1);
}

torch::Tensor BinaryDataset::extract_target(
    const std::string& target_field,
    const torch::ScalarType dtype,
    const int64_t max_records
) const {
  const int64_t n = std::min(num_records_, max_records);
  return field(target_field).slice(0, 0, n).to(dtype);
}

std::vector<DatasetBatch> combine_and_batch(
    const std::vector<torch::Tensor>& input_parts,
    const torch::Tensor& target,
    const int batch_size
) {
  if (input_parts.empty() || target.size(0) == 0) {
    return {};
  }
  const auto all_input = torch::cat(input_parts, 1);
  const int64_t num_records = all_input.size(0);

  std::vector<DatasetBatch> result;
  result.reserve(static_cast<size_t>((num_records + batch_size - 1) / batch_size));
  for (int64_t start = 0; start < num_records; start += batch_size) {
    const int64_t end = std::min(start + static_cast<int64_t>(batch_size), num_records);
    result.push_back({
        all_input.slice(0, start, end),
        target.slice(0, start, end),
    });
  }
  return result;
}
