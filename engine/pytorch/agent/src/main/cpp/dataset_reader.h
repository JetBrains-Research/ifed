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

  /**
   * Generate batches combining specified input fields (cast to input_dtype)
   * and the target field (cast to target_dtype).
   */
  std::vector<DatasetBatch> batches(
      const std::vector<std::string>& input_fields,
      torch::ScalarType input_dtype,
      const std::string& target_field,
      torch::ScalarType target_dtype,
      int batch_size
  ) const;

private:
  int64_t num_records_ = 0;
  std::unordered_map<std::string, torch::Tensor> fields_;
};
