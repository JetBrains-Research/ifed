#pragma once

#include <torch/torch.h>
#include <string>
#include <unordered_map>
#include <vector>

using DictTensor = c10::Dict<std::string, torch::Tensor>;

/**
 * Dataset stored as safetensors file. Each field is a named tensor:
 * shape [numRecords] for scalars, [numRecords, elementsPerRecord] for vectors.
 * Produced by DatasetMaterializer (Kotlin).
 */
class BinaryDataset {
public:
  static BinaryDataset load(const std::string& path);

  int64_t num_records() const { return num_records_; }

  torch::Tensor field(const std::string& name) const;

  DictTensor extract_dict(
      const std::vector<std::string>& field_names,
      int64_t max_records
  ) const;

private:
  int64_t num_records_ = 0;
  std::unordered_map<std::string, torch::Tensor> fields_;
};

std::vector<std::vector<DictTensor>> batch_dicts(
    const std::vector<DictTensor>& dicts,
    int batch_size,
    int64_t num_records
);
