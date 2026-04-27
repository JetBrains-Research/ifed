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

private:
  int64_t num_records_ = 0;
  std::unordered_map<std::string, torch::Tensor> fields_;
};

/**
 * Slice a named set of columns along dim 0 using an arbitrary index tensor
 * (as returned by e.g. torch::randperm), then move the results to `device`.
 * Used for per-batch data/context selection in the training loop. The returned
 * c10::Dict can be passed directly as an IValue to a TorchScript method.
 */
DictTensor build_batch_dict(
    const std::unordered_map<std::string, torch::Tensor>& columns,
    const torch::Tensor& indices,
    torch::Device device
);

/**
 * Concatenate a sequence of c10::Dict chunks along dim 0. All chunks must
 * share the same set of keys. The result is returned as a std::unordered_map
 * (host-side storage, CPU tensors) suitable for later indexing.
 */
std::unordered_map<std::string, torch::Tensor> concat_dicts(
    const std::vector<DictTensor>& chunks
);
