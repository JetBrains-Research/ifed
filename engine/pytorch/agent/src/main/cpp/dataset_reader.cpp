#include "dataset_reader.h"
#include "safetensors.h"
#include <stdexcept>
#include <algorithm>
#include <sstream>

namespace {

std::vector<std::string> split_csv(const std::string& s) {
  std::vector<std::string> result;
  std::istringstream stream(s);
  std::string token;
  while (std::getline(stream, token, ',')) {
    if (!token.empty()) result.push_back(token);
  }
  return result;
}

}  // namespace

BinaryDataset BinaryDataset::load(const std::string& path) {
  auto [tensors, metadata] = load_safetensors_with_metadata(path);

  std::vector<std::string> string_col_names;
  const auto meta_it = metadata.find("string_columns");
  if (meta_it != metadata.end()) {
    string_col_names = split_csv(meta_it->second);
  }

  BinaryDataset dataset;

  for (const auto& col_name : string_col_names) {
    const std::string off_key = col_name + ".__offsets__";
    const std::string dat_key = col_name + ".__data__";
    auto off_it = tensors.find(off_key);
    auto dat_it = tensors.find(dat_key);
    if (off_it == tensors.end() || dat_it == tensors.end()) {
      throw std::runtime_error(
          "String column '" + col_name + "' declared in metadata but "
          "missing __offsets__/__data__ tensors in " + path);
    }
    dataset.string_fields_[col_name] =
        StringColumn::from_raw(off_it->second, dat_it->second);
    tensors.erase(off_it);
    tensors.erase(dat_it);
  }

  std::vector<std::string> null_col_names;
  const auto null_it = metadata.find("null_columns");
  if (null_it != metadata.end()) {
    null_col_names = split_csv(null_it->second);
  }
  for (const auto& col_name : null_col_names) {
    const std::string null_key = col_name + ".__null__";
    auto it = tensors.find(null_key);
    if (it != tensors.end()) {
      dataset.null_masks_[col_name] = it->second;
      tensors.erase(it);
    }
  }

  const auto cat_it = metadata.find("categorical_columns");
  if (cat_it != metadata.end()) {
    auto cat_names = split_csv(cat_it->second);
    dataset.categorical_columns_.insert(cat_names.begin(), cat_names.end());
  }

  if (tensors.empty() && dataset.string_fields_.empty()) {
    throw std::runtime_error("Dataset file contains no columns: " + path);
  }

  dataset.fields_ = std::move(tensors);
  return dataset;
}

DictTensor build_batch_dict(
    const DictTensor& columns,
    const torch::Tensor& indices,
    const torch::Device device
) {
  DictTensor dict;
  for (const auto& entry : columns) {
    auto selected = entry.value().index_select(0, indices);
    dict.insert(entry.key(), selected.to(device));
  }
  return dict;
}

DictTensor build_batch_dict(
    const DictTensor& columns,
    int64_t start,
    int64_t end,
    const torch::Device device
) {
  DictTensor dict;
  torch::Tensor indices;
  for (const auto& entry : columns) {
    const auto& source = entry.value();
    const bool contiguous_cpu = source.device().is_cpu() && device.is_cpu() && source.is_contiguous();
    if (source.layout() != torch::kStrided || contiguous_cpu) {
      if (!indices.defined()) indices = torch::arange(start, end, torch::kLong);
      dict.insert(entry.key(), source.index_select(0, indices).to(device));
      continue;
    }
    // Batches must not expose source storage to in-place model operations.
    auto selected = source.narrow(0, start, end - start).to(
        device, source.scalar_type(), false, true, torch::MemoryFormat::Contiguous);
    dict.insert(entry.key(), selected);
  }
  return dict;
}
