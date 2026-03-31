#pragma once

#include <torch/torch.h>
#include <string>
#include <unordered_map>
#include <vector>

struct DatasetBatch {
  torch::Tensor input;
  torch::Tensor target;
};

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

  torch::Tensor extract_inputs(
      const std::vector<std::string>& input_fields,
      torch::ScalarType dtype,
      int64_t max_records
  ) const;

  torch::Tensor extract_target(
      const std::string& target_field,
      torch::ScalarType dtype,
      int64_t max_records
  ) const;

private:
  int64_t num_records_ = 0;
  std::unordered_map<std::string, torch::Tensor> fields_;
};

std::vector<DatasetBatch> combine_and_batch(
    const std::vector<torch::Tensor>& input_parts,
    const torch::Tensor& target,
    int batch_size
);
