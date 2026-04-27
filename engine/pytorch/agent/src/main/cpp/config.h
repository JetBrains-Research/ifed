#pragma once

#include <nlohmann/json.hpp>
#include <torch/torch.h>
#include <string>
#include <vector>
#include <unordered_map>

namespace ifed::pytorch {

enum class OptimizerType { SGD, ADAM, ADAMW };
enum class DType { FLOAT32, FLOAT64, INT32, INT64 };

struct SgdParams {
  double momentum = 0.0;
  double weight_decay = 0.0;
};

struct AdamParams {
  double beta1 = 0.9;
  double beta2 = 0.999;
  double weight_decay = 0.0;
};

struct OptimizerConfig {
  double lr = 0.01;
  OptimizerType type = OptimizerType::SGD;
  SgdParams sgd;
  AdamParams adam;
  AdamParams adamw;
};

struct Field {
  std::string name;
  DType dtype = DType::FLOAT32;
  std::vector<int> dims;
};

struct DatasetConfig {
  std::vector<Field> fields;
};

struct FederateConfig {
  OptimizerConfig optimizer;
  int local_epochs = 1;
  int batch_size = 32;
  std::unordered_map<std::string, DatasetConfig> datasets;
  std::vector<std::string> forward_params;
  std::vector<std::string> loss_params;
  std::string model_class;
  bool has_context = false;
  // Dotted submodule prefixes ending with '.' — matched via startswith in the
  // save filter. Validated at load time; an empty or un-terminated entry is
  // rejected because it would collapse into a match-everything rule (CRIT-1
  // / CRIT-3 from the Phase-5 pentest).
  std::vector<std::string> exclude_param_prefixes;
  // Exact parameter names matched via EQUALITY in the save filter. Used for
  // flat frozen leaves (e.g. "w") that could otherwise accidentally prefix-
  // match a longer trainable param ("weight") — see CRIT-2.
  std::vector<std::string> exclude_param_exact;
  std::vector<std::string> preprocess_params;
  bool preprocess_cache = false;
  // Hard cap on the cumulative byte size of preprocess() context tensors
  // accumulated in CPU RAM during the chunked preprocess pass. The C++
  // training loop checks the running total after each chunk and throws a
  // clear error before allocating beyond the cap, replacing the silent OOM.
  // Default 4 GiB; configurable per plan via FederateConfig.
  int64_t preprocess_context_size_limit_bytes = 4'000'000'000;
};

FederateConfig load_config(const std::string& path);
torch::ScalarType to_scalar_type(DType dtype);

} // namespace ifed::pytorch
