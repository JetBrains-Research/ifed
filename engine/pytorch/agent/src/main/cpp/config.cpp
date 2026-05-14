#include "config.h"
#include <fstream>
#include <regex>
#include <stdexcept>

namespace ifed::pytorch {

static DType parse_dtype(const std::string& s) {
  if (s == "float32" || s == "FLOAT32") return DType::FLOAT32;
  if (s == "float64" || s == "FLOAT64") return DType::FLOAT64;
  if (s == "int32" || s == "INT32") return DType::INT32;
  if (s == "int64" || s == "INT64") return DType::INT64;
  if (s == "int8" || s == "INT8") return DType::INT8;
  throw std::runtime_error("Unknown dtype: " + s);
}

static OptimizerType parse_optimizer_type(const std::string& s) {
  if (s == "sgd" || s == "SGD") return OptimizerType::SGD;
  if (s == "adam" || s == "ADAM") return OptimizerType::ADAM;
  if (s == "adamw" || s == "ADAMW") return OptimizerType::ADAMW;
  throw std::runtime_error("Unknown optimizer type: " + s);
}

static Field parse_field(const nlohmann::json& j) {
  Field f;
  f.name = j.at("name").get<std::string>();
  f.dtype = parse_dtype(j.at("dtype").get<std::string>());
  if (j.contains("dims")) {
    for (const auto& d : j["dims"]) {
      f.dims.push_back(d.get<int>());
    }
  }
  return f;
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
  } else {
    throw std::runtime_error("config.flow.kind must be 'train' or 'evaluate'; got '" + kind + "'");
  }

  config.batch_size = j.value("batch_size", 32);

  if (j.contains("model_class")) {
    config.model_class = j["model_class"].get<std::string>();
  }

  if (j.contains("forward_params")) {
    for (const auto& p : j["forward_params"]) {
      config.forward_params.push_back(p.get<std::string>());
    }
  }

  if (j.contains("loss_params")) {
    for (const auto& p : j["loss_params"]) {
      config.loss_params.push_back(p.get<std::string>());
    }
  }

  config.has_context = j.value("has_context", false);
  config.preprocess_cache = j.value("preprocess_cache", false);
  config.preprocess_context_size_limit_bytes =
      j.value("preprocess_context_size_limit_bytes",
              static_cast<int64_t>(4'000'000'000));
  if (config.preprocess_context_size_limit_bytes <= 0) {
    throw std::runtime_error(
        "preprocess_context_size_limit_bytes must be > 0 (got " +
        std::to_string(config.preprocess_context_size_limit_bytes) + ")"
    );
  }

  // preprocess_params names follow the dataset-name shape (W2).
  static const std::regex dataset_name_re("^[A-Za-z][A-Za-z0-9_]*$");
  if (j.contains("preprocess_params")) {
    for (const auto& p : j["preprocess_params"]) {
      const auto s = p.get<std::string>();
      if (!std::regex_match(s, dataset_name_re)) {
        throw std::runtime_error(
            "preprocess_params entry '" + s +
            "' must match [A-Za-z][A-Za-z0-9_]* (same shape as a dataset name)"
        );
      }
      config.preprocess_params.push_back(s);
    }
  }

  if (j.contains("datasets")) {
    for (const auto& [name, ds_json] : j["datasets"].items()) {
      if (!std::regex_match(name, dataset_name_re)) {
        throw std::runtime_error("Invalid dataset name '" + name + "': must match [A-Za-z][A-Za-z0-9_]*");
      }
      DatasetConfig ds;
      if (ds_json.contains("fields")) {
        for (const auto& field_json : ds_json["fields"]) {
          ds.fields.push_back(parse_field(field_json));
        }
      }
      config.datasets[name] = std::move(ds);
    }
  }

  return config;
}

torch::ScalarType to_scalar_type(DType dtype) {
  switch (dtype) {
    case DType::FLOAT32: return torch::kFloat32;
    case DType::FLOAT64: return torch::kFloat64;
    case DType::INT32: return torch::kInt32;
    case DType::INT64: return torch::kInt64;
    case DType::INT8:  return torch::kInt8;
    default: throw std::runtime_error("Unsupported DType");
  }
}

} // namespace ifed::pytorch
