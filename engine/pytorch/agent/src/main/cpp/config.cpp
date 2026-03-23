#include "config.h"
#include <fstream>
#include <stdexcept>

namespace ifed::pytorch {

static DType parse_dtype(const std::string& s) {
  if (s == "float32" || s == "FLOAT32") return DType::FLOAT32;
  if (s == "float64" || s == "FLOAT64") return DType::FLOAT64;
  if (s == "int32" || s == "INT32") return DType::INT32;
  if (s == "int64" || s == "INT64") return DType::INT64;
  throw std::runtime_error("Unknown dtype: " + s);
}

static LossType parse_loss(const std::string& s) {
  if (s == "cross_entropy" || s == "CROSS_ENTROPY") return LossType::CROSS_ENTROPY;
  if (s == "mse" || s == "MSE") return LossType::MSE;
  if (s == "bce_with_logits" || s == "BCE_WITH_LOGITS") return LossType::BCE_WITH_LOGITS;
  throw std::runtime_error("Unknown loss type: " + s);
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

  if (j.contains("optimizer")) {
    const auto& opt = j["optimizer"];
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
  }

  if (j.contains("loss")) {
    config.loss = parse_loss(j["loss"].get<std::string>());
  }

  config.local_epochs = j.value("local_epochs", 1);
  config.batch_size = j.value("batch_size", 32);

  if (j.contains("model_class")) {
    config.model_class = j["model_class"].get<std::string>();
  }

  if (j.contains("datasets")) {
    for (const auto& [name, ds_json] : j["datasets"].items()) {
      DatasetConfig ds;
      if (ds_json.contains("input")) {
        for (const auto& field_json : ds_json["input"]) {
          ds.input.push_back(parse_field(field_json));
        }
      }
      if (ds_json.contains("target") && !ds_json["target"].is_null()) {
        ds.target = parse_field(ds_json["target"]);
        ds.has_target = true;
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
    default: throw std::runtime_error("Unsupported DType");
  }
}

} // namespace ifed::pytorch
