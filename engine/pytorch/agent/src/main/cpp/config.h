#pragma once

#include <nlohmann/json.hpp>
#include <torch/torch.h>
#include <string>
#include <vector>
#include <unordered_map>

namespace ifed::pytorch {

enum class OptimizerType { SGD, ADAM, ADAMW };
enum class FlowKind { TRAIN, EVALUATE, COLLECT };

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

struct FederateConfig {
  FlowKind flow_kind = FlowKind::TRAIN;
  bool optimizer_present = false;
  OptimizerConfig optimizer;
  int local_epochs = 1;
  bool shuffle = true;
  bool report_delta = false;
  int evaluate_stage = 0;
  double dataset_frac = 0.0;
  int batch_size = 32;
  std::string model_class;
  std::vector<std::string> dataset_names;
};

FederateConfig load_config(const std::string& path);

} // namespace ifed::pytorch
