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

  if (!tensors.empty()) {
    dataset.num_records_ = tensors.begin()->second.size(0);
  } else {
    dataset.num_records_ = dataset.string_fields_.begin()->second->len();
  }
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

  // Reject chunks with mismatched keysets — guards against silently dropping
  // extra keys that chunks[1..] have but chunks[0] does not.
  const size_t expected_size = chunks.front().size();
  for (size_t i = 1; i < chunks.size(); ++i) {
    if (chunks[i].size() != expected_size) {
      throw std::runtime_error(
          "concat_dicts: chunk " + std::to_string(i) + " has " +
          std::to_string(chunks[i].size()) + " keys, expected " +
          std::to_string(expected_size)
      );
    }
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

