#pragma once

#include <nlohmann/json.hpp>
#include <torch/torch.h>
#include <string>
#include <vector>
#include <unordered_map>

namespace ifed::pytorch {

enum class OptimizerType { SGD, ADAM, ADAMW };
enum class LossType { CROSS_ENTROPY, MSE, BCE_WITH_LOGITS };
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
  std::vector<Field> input;
  Field target;
  bool has_target = false;
};

struct FederateConfig {
  OptimizerConfig optimizer;
  LossType loss = LossType::CROSS_ENTROPY;
  int local_epochs = 1;
  int batch_size = 32;
  std::unordered_map<std::string, DatasetConfig> datasets;
  std::string model_class;
};

FederateConfig load_config(const std::string& path);
torch::ScalarType to_scalar_type(DType dtype);

} // namespace ifed::pytorch
