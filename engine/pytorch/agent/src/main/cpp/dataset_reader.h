#pragma once

#include "string_column.h"
#include <torch/torch.h>
#include <string>
#include <unordered_map>
#include <unordered_set>
#include <vector>

using DictTensor = c10::Dict<std::string, torch::Tensor>;

class BinaryDataset {
public:
  static BinaryDataset load(const std::string& path);

  int64_t num_records() const { return num_records_; }

  torch::Tensor field(const std::string& name) const;

  const std::unordered_map<std::string, torch::Tensor>& tensor_fields() const { return fields_; }

  const std::unordered_map<std::string, c10::intrusive_ptr<StringColumn>>& string_fields() const {
    return string_fields_;
  }

  const std::unordered_map<std::string, torch::Tensor>& null_masks() const {
    return null_masks_;
  }

  const std::unordered_set<std::string>& categorical_columns() const { return categorical_columns_; }

private:
  int64_t num_records_ = 0;
  std::unordered_map<std::string, torch::Tensor> fields_;
  std::unordered_map<std::string, c10::intrusive_ptr<StringColumn>> string_fields_;
  std::unordered_map<std::string, torch::Tensor> null_masks_;
  std::unordered_set<std::string> categorical_columns_;
};

DictTensor build_batch_dict(
    const DictTensor& columns,
    const torch::Tensor& indices,
    torch::Device device
);

std::unordered_map<std::string, torch::Tensor> concat_dicts(
    const std::vector<DictTensor>& chunks
);
