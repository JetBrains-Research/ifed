#include "config.h"
#include "failure_detail.h"
#include <limits>
#include <fstream>
#include <regex>
#include <stdexcept>

namespace ifed::pytorch {

static OptimizerType parse_optimizer_type(const std::string& s) {
  if (s == "sgd" || s == "SGD") return OptimizerType::SGD;
  if (s == "adam" || s == "ADAM") return OptimizerType::ADAM;
  if (s == "adamw" || s == "ADAMW") return OptimizerType::ADAMW;
  throw std::runtime_error("Unknown optimizer type: " + s);
}

static int64_t read_integer(const nlohmann::json& object, const char* name, int64_t fallback) {
  if (!object.contains(name)) return fallback;
  const auto& value = object.at(name);
  IFED_CHECK(value.is_number_integer(), "INVALID_CONFIGURATION", "Configuration requires an integer.");
  IFED_CHECK(!value.is_number_unsigned() || value.get<uint64_t>() <= uint64_t(std::numeric_limits<int64_t>::max()),
             "INVALID_CONFIGURATION", "Configuration integer exceeds the supported range.");
  return value.get<int64_t>();
}

FederateConfig load_config(const std::string& path) try {
  std::ifstream file(path);
  if (!file) throw std::runtime_error("Cannot open config: " + path);

  nlohmann::json j;
  file >> j;

  FederateConfig config;

  if (!j.contains("flow")) {
    throw std::runtime_error("config: missing required `flow` block");
  }
  const auto& flow = j["flow"];
  if (!flow.contains("kind")) {
    throw std::runtime_error("config.flow: missing `kind`");
  }
  const auto kind = flow["kind"].get<std::string>();
  if (kind == "train") {
    config.flow_kind = FlowKind::TRAIN;
    if (flow.contains("optimizer") && !flow["optimizer"].is_null()) {
      const auto& opt = flow["optimizer"];
      config.optimizer_present = true;
      config.optimizer.lr = opt.value("lr", 0.01);
      if (opt.contains("type")) {
        config.optimizer.type = parse_optimizer_type(opt["type"].get<std::string>());
      }
      if (opt.contains("params")) {
        const auto& p = opt["params"];
        switch (config.optimizer.type) {
          case OptimizerType::SGD:
            config.optimizer.sgd.momentum = p.value("momentum", 0.0);
            config.optimizer.sgd.weight_decay = p.value("weight_decay", 0.0);
            break;
          case OptimizerType::ADAM:
            config.optimizer.adam.beta1 = p.value("beta1", 0.9);
            config.optimizer.adam.beta2 = p.value("beta2", 0.999);
            config.optimizer.adam.weight_decay = p.value("weight_decay", 0.0);
            break;
          case OptimizerType::ADAMW:
            config.optimizer.adamw.beta1 = p.value("beta1", 0.9);
            config.optimizer.adamw.beta2 = p.value("beta2", 0.999);
            config.optimizer.adamw.weight_decay = p.value("weight_decay", 0.0);
            break;
        }
      }
    } else {
      config.optimizer_present = false;
    }
    const auto epochs = read_integer(flow, "local_epochs", 1);
    IFED_CHECK(epochs >= 1 && epochs <= std::numeric_limits<int>::max(),
               "INVALID_CONFIGURATION", "Training epochs must be a positive supported integer.");
    IFED_CHECK(config.optimizer_present || epochs == 1,
               "INVALID_CONFIGURATION", "Training without an optimizer requires exactly one epoch.");
    config.local_epochs = static_cast<int>(epochs);
    config.shuffle = flow.value("shuffle", true);

    if (flow.contains("evaluate") && !flow["evaluate"].is_null()) {
      const auto& eval_block = flow["evaluate"];
      const auto stage = read_integer(eval_block, "stage", 0);
      IFED_CHECK(stage >= 1 && stage <= 7, "INVALID_CONFIGURATION", "Evaluation stage must be a bitmask in 1..7.");
      config.evaluate_stage = static_cast<int>(stage);
      IFED_CHECK(eval_block.contains("dataset_frac") && eval_block.at("dataset_frac").is_number(),
                 "INVALID_CONFIGURATION", "Holdout fraction must be a number in (0, 1).");
      config.dataset_frac = eval_block.value("dataset_frac", 0.0);
      IFED_CHECK(config.dataset_frac > 0.0 && config.dataset_frac < 1.0,
                 "INVALID_CONFIGURATION", "Holdout fraction must be a number in (0, 1).");
    }
  } else if (kind == "evaluate") {
    config.flow_kind = FlowKind::EVALUATE;
    config.optimizer_present = false;
    config.local_epochs = 1;
  } else if (kind == "collect") {
    config.flow_kind = FlowKind::COLLECT;
    config.optimizer_present = false;
    config.local_epochs = 1;
  } else {
    throw std::runtime_error("config.flow.kind must be 'train', 'evaluate', or 'collect'; got '" + kind + "'");
  }

  config.batch_size = read_integer(j, "batch_size", 32);
  IFED_CHECK(config.batch_size == -1 || config.batch_size > 0,
             "INVALID_CONFIGURATION", "Batch size must be positive or the full-batch marker.");

  if (j.contains("model_class")) {
    config.model_class = j["model_class"].get<std::string>();
  }

  static const std::regex dataset_name_re("^[A-Za-z][A-Za-z0-9_]*$");
  if (j.contains("datasets")) {
    for (const auto& [name, _] : j["datasets"].items()) {
      if (!std::regex_match(name, dataset_name_re)) {
        throw std::runtime_error(
            "dataset name '" + name +
            "' must match [A-Za-z][A-Za-z0-9_]*"
        );
      }
      config.dataset_names.push_back(name);
    }
  }

  return config;
} catch (const nlohmann::json::exception&) {
  ifed_failure::fail("INVALID_CONFIGURATION", "Task configuration is invalid.");
}

} // namespace ifed::pytorch
