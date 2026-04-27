#include "config.h"
#include <cctype>
#include <fstream>
#include <regex>
#include <stdexcept>

namespace ifed::pytorch {

static DType parse_dtype(const std::string& s) {
  if (s == "float32" || s == "FLOAT32") return DType::FLOAT32;
  if (s == "float64" || s == "FLOAT64") return DType::FLOAT64;
  if (s == "int32" || s == "INT32") return DType::INT32;
  if (s == "int64" || s == "INT64") return DType::INT64;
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

  config.local_epochs = j.value("local_epochs", 1);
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

  // Dotted prefixes. Reject entries that are empty, whitespace-only, or
  // that don't end with '.'. A lone '' would match every param; a name
  // without '.' is meant for the exact list. See CRIT-1, CRIT-3.
  if (j.contains("exclude_param_prefixes")) {
    for (const auto& p : j["exclude_param_prefixes"]) {
      const auto s = p.get<std::string>();
      if (s.empty()) {
        throw std::runtime_error(
            "exclude_param_prefixes: empty string is not allowed (it would match every param)"
        );
      }
      bool all_ws = true;
      for (const char c : s) {
        if (!std::isspace(static_cast<unsigned char>(c))) { all_ws = false; break; }
      }
      if (all_ws) {
        throw std::runtime_error(
            "exclude_param_prefixes: whitespace-only entry is not allowed"
        );
      }
      if (s.back() != '.') {
        throw std::runtime_error(
            "exclude_param_prefixes entry '" + s + "' must end with '.'; "
            "use exclude_param_exact for full parameter names"
        );
      }
      config.exclude_param_prefixes.push_back(s);
    }
  }

  // Exact names. Must match the same identifier shape we accept for dataset
  // names (leading letter, [A-Za-z0-9_], and optional dotted path). The
  // regex accepts dotted nested names (e.g. "ref_model.w") as well as flat
  // ones ("w") so an exact-match rule can still target a leaf deep in a
  // module tree. See CRIT-2.
  static const std::regex exact_name_re("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z_][A-Za-z0-9_]*)*$");
  if (j.contains("exclude_param_exact")) {
    for (const auto& p : j["exclude_param_exact"]) {
      const auto s = p.get<std::string>();
      if (s.empty()) {
        throw std::runtime_error("exclude_param_exact: empty string is not allowed");
      }
      if (!std::regex_match(s, exact_name_re)) {
        throw std::runtime_error(
            "exclude_param_exact entry '" + s +
            "' must be a valid identifier path (letters, digits, underscore, optional dots)"
        );
      }
      config.exclude_param_exact.push_back(s);
    }
  }

  // preprocess_params names must match the dataset-name shape — see W2.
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
    default: throw std::runtime_error("Unsupported DType");
  }
}

} // namespace ifed::pytorch
