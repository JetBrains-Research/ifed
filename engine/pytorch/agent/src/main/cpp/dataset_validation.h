#pragma once

#include <torch/torch.h>
#include "failure_detail.h"

namespace ifed_data {

inline void check_tensor(const torch::Tensor& tensor) {
  IFED_CHECK(tensor.defined() && tensor.layout() == torch::kStrided && tensor.device().is_cpu(),
              "DATASET_TENSOR_INVALID", "DATASET_TENSOR_INVALID: Expected a dense CPU tensor.");
  IFED_CHECK(!tensor.is_conj() && !tensor.is_neg(),
              "DATASET_TENSOR_INVALID", "DATASET_TENSOR_INVALID: Unresolved tensor views are unsupported.");
  if (tensor.numel() == 0) return;
  const auto capacity = tensor.storage().nbytes() / tensor.element_size();
  const auto offset = tensor.storage_offset();
  IFED_CHECK(offset >= 0 && static_cast<uint64_t>(offset) < capacity,
              "DATASET_STORAGE_INVALID", "DATASET_STORAGE_INVALID: Tensor storage is too small.");
  auto remaining = capacity - 1 - offset;
  for (int64_t dim = 0; dim < tensor.dim(); ++dim) {
    const auto stride = tensor.stride(dim);
    const auto steps = tensor.size(dim) - 1;
    IFED_CHECK(stride >= 0 && (steps == 0 || static_cast<uint64_t>(stride) <= remaining / steps),
                "DATASET_STORAGE_INVALID", "DATASET_STORAGE_INVALID: Tensor storage is too small.");
    remaining -= static_cast<size_t>(steps) * stride;
  }
}

inline void check_mask(const torch::Tensor& mask, int64_t rows) {
  check_tensor(mask);
  IFED_CHECK(mask.scalar_type() == torch::kBool && mask.dim() == 1 && mask.size(0) == rows,
              "DATASET_MASK_INVALID", "DATASET_MASK_INVALID: Expected a one-dimensional boolean mask matching the row count.");
}

inline void check_index(int64_t index, int64_t rows) {
  IFED_CHECK(index >= -1 && index < rows,
              "DATASET_INDEX_INVALID", "DATASET_INDEX_INVALID: Row index is out of range.");
}

}  // namespace ifed_data
