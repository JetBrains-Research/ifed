#include "config.h"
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

FederateConfig load_config(const std::string& path) {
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
    config.local_epochs = flow.value("local_epochs", 1);
    config.shuffle = flow.value("shuffle", true);
    config.report_delta =
        flow.value("report", std::string("weights")) == "delta";

    if (flow.contains("evaluate") && !flow["evaluate"].is_null()) {
      const auto& eval_block = flow["evaluate"];
      config.evaluate_stage = eval_block.value("stage", 0);
      if (config.evaluate_stage < 1 || config.evaluate_stage > 7) {
        throw std::runtime_error("evaluate.stage must be a bitmask in 1..7; got " + std::to_string(config.evaluate_stage));
      }
      config.dataset_frac = eval_block.value("dataset_frac", 0.0);
      if (!(config.dataset_frac > 0.0 && config.dataset_frac < 1.0)) {
        throw std::runtime_error("dataset_frac must be in (0, 1); got " + std::to_string(config.dataset_frac));
      }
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

  config.batch_size = j.value("batch_size", 32);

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
}

} // namespace ifed::pytorch
