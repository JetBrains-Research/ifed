#include "config.h"
#include "config_enums.h"
#include <cstddef>
#include <cstdint>
#include <fstream>
#include <regex>
#include <stdexcept>
#include <string>
#include <string_view>

namespace ifed::pytorch {

static OptimizerType parse_optimizer_type(const std::string& s) {
  const std::string_view sv(s);
  if (sv == "sgd") return OptimizerType::SGD;
  if (sv == "adam") return OptimizerType::ADAM;
  if (sv == "adamw") return OptimizerType::ADAMW;
  throw std::runtime_error("Unknown optimizer type: " + s);
}

FederateConfig load_config(const std::string& path) {
  std::ifstream file(path);
  if (!file) throw std::runtime_error("Cannot open config: " + path);

  // ordered_json: the default json SORTS object keys; datasets bind POSITIONALLY to source() in declaration order.
  nlohmann::ordered_json j;
  file >> j;

  FederateConfig config;

  // version gate: the native lane is the sole reader for ifed-player, so enforce the contract major here too.
  const auto contract_major = j.at("contract_major").get<int64_t>();
  if (contract_major != contract::CONTRACT_MAJOR) {
    throw std::runtime_error("config.contract_major " + std::to_string(contract_major) +
                             " != supported contract major " + std::to_string(contract::CONTRACT_MAJOR));
  }

  const auto& flow = j.at("flow");
  const auto kind = flow.at("kind").get<std::string>();
  const std::string_view kind_sv(kind);
  if (kind_sv == "train") {
    config.flow_kind = FlowKind::TRAIN;
    const auto& opt = flow.at("optimizer");
    if (!opt.is_null()) {
      config.optimizer_present = true;
      config.optimizer.lr = opt.at("lr").get<double>();
      config.optimizer.type = parse_optimizer_type(opt.at("type").get<std::string>());
      const auto& p = opt.at("params");
      switch (config.optimizer.type) {
        case OptimizerType::SGD:
          config.optimizer.sgd.momentum = p.at("momentum").get<double>();
          config.optimizer.sgd.weight_decay = p.at("weight_decay").get<double>();
          break;
        case OptimizerType::ADAM:
          config.optimizer.adam.beta1 = p.at("beta1").get<double>();
          config.optimizer.adam.beta2 = p.at("beta2").get<double>();
          config.optimizer.adam.weight_decay = p.at("weight_decay").get<double>();
          break;
        case OptimizerType::ADAMW:
          config.optimizer.adamw.beta1 = p.at("beta1").get<double>();
          config.optimizer.adamw.beta2 = p.at("beta2").get<double>();
          config.optimizer.adamw.weight_decay = p.at("weight_decay").get<double>();
          break;
      }
    } else {
      config.optimizer_present = false;
    }
    const auto local_epochs = flow.at("local_epochs").get<int64_t>();
    if (local_epochs < 1 || local_epochs > 2147483647) {
      throw std::runtime_error("local_epochs must be in [1, 2147483647]; got " + std::to_string(local_epochs));
    }
    config.local_epochs = static_cast<int>(local_epochs);
    config.shuffle = flow.at("shuffle").get<bool>();

    if (flow.contains("evaluate") && !flow["evaluate"].is_null()) {
      const auto& eval_block = flow.at("evaluate");
      config.evaluate_stage = eval_block.at("stage").get<int>();
      if (config.evaluate_stage < contract::EVAL_STAGE_MIN || config.evaluate_stage > contract::EVAL_STAGE_MAX) {
        throw std::runtime_error("evaluate.stage must be a bitmask in " + std::to_string(contract::EVAL_STAGE_MIN) +
                                 ".." + std::to_string(contract::EVAL_STAGE_MAX) + "; got " +
                                 std::to_string(config.evaluate_stage));
      }
      config.dataset_frac = eval_block.at("dataset_frac").get<double>();
      if (!(config.dataset_frac > contract::DATASET_FRAC_EXCLUSIVE_MIN &&
            config.dataset_frac < contract::DATASET_FRAC_EXCLUSIVE_MAX)) {
        throw std::runtime_error("dataset_frac must be in (0, 1); got " + std::to_string(config.dataset_frac));
      }
    }
  } else if (kind_sv == "evaluate") {
    config.flow_kind = FlowKind::EVALUATE;
    config.optimizer_present = false;
    config.local_epochs = 1;
  } else if (kind_sv == "collect") {
    config.flow_kind = FlowKind::COLLECT;
    config.optimizer_present = false;
    config.local_epochs = 1;
  } else {
    throw std::runtime_error("config.flow.kind must be 'train', 'evaluate', or 'collect'; got '" + kind + "'");
  }

  // batch_size: positive integer, or the string "full" -> the <=0 full-batch sentinel (training_loop.cpp).
  const auto& bs = j.at("batch_size");
  if (bs.is_string()) {
    const auto bs_str = bs.get<std::string>();
    if (bs_str != "full") throw std::runtime_error("batch_size string must be 'full'; got '" + bs_str + "'");
    config.batch_size = 0;
  } else if (bs.is_number_integer()) {
    const auto bs_int = bs.get<int64_t>();
    if (bs_int < 1 || bs_int > 2147483647) {
      throw std::runtime_error("batch_size must be in [1, 2147483647] or 'full'; got " + std::to_string(bs_int));
    }
    config.batch_size = static_cast<int>(bs_int);
  } else {
    throw std::runtime_error("batch_size must be a positive integer or 'full'");
  }

  if (j.contains("model_class")) {
    config.model_class = j.at("model_class").get<std::string>();
  }

  static const std::regex dataset_name_re("^[A-Za-z][A-Za-z0-9_]*$");
  for (const auto& [name, _] : j.at("datasets").items()) {
    if (!std::regex_match(name, dataset_name_re)) {
      throw std::runtime_error(
          "dataset name '" + name +
          "' must match [A-Za-z][A-Za-z0-9_]*"
      );
    }
    config.dataset_names.push_back(name);
  }

  return config;
}

} // namespace ifed::pytorch
