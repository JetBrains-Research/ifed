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

std::vector<DatasetBatch> BinaryDataset::batches(
    const std::vector<std::string>& input_fields,
    const torch::ScalarType input_dtype,
    const std::string& target_field,
    const torch::ScalarType target_dtype,
    const int batch_size
) const {
  std::vector<torch::Tensor> input_parts;
  for (const auto& f : input_fields) {
    auto t = field(f).to(input_dtype);
    if (t.dim() == 1) t = t.unsqueeze(1);
    input_parts.push_back(t);
  }
  const auto all_input = torch::cat(input_parts, 1);
  const auto all_target = field(target_field).to(target_dtype);

  std::vector<DatasetBatch> result;
  result.reserve(static_cast<size_t>((num_records_ + batch_size - 1) / batch_size));
  for (int64_t start = 0; start < num_records_; start += batch_size) {
    const int64_t end = std::min(start + static_cast<int64_t>(batch_size), num_records_);
    result.push_back({
        all_input.slice(0, start, end),
        all_target.slice(0, start, end),
    });
  }
  return result;
}
