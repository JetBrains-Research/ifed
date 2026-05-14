#include "training_loop.h"
#include "safetensors.h"
#include "config.h"
#include "dataset_reader.h"

#include <torch/script.h>
#include <torch/optim.h>
#include <torch/cuda.h>
#ifdef USE_CUDA
#include <ATen/cuda/CUDAContext.h>
#endif
#ifdef __APPLE__
#include <torch/mps.h>
#endif
#include <cstdint>
#include <fstream>
#include <functional>
#include <sstream>
#include <string>
#include <memory>
#include <filesystem>
#include <iostream>
#include <vector>
#include <unordered_map>
#include <unordered_set>


namespace {
  using namespace ifed::pytorch;

  thread_local std::string last_error;
  thread_local std::string gpu_device_cache;
  thread_local std::string gpu_device_name_cache;

  struct StringField {
    torch::Tensor data;     // [total_bytes] INT8
    torch::Tensor offsets;  // [N+1] INT64
  };

  std::vector<char> read_file_bytes(const std::string& path) {
    std::ifstream f(path, std::ios::binary | std::ios::ate);
    if (!f) throw std::runtime_error("Cannot open: " + path);
    auto size = f.tellg();
    f.seekg(0);
    std::vector<char> buf(size);
    f.read(buf.data(), size);
    return buf;
  }

  // Unit-buffer cout so TorchScript print() inside forward/loss/preprocess/Dataset.make()
  // reaches the parent process before exit (worker stdout is always a pipe).
  const bool _stdout_unitbuf_init = []{
    std::cout.setf(std::ios::unitbuf);
    return true;
  }();

  constexpr int64_t EVAL_STAGE_BEFORE_TRAIN = 1;
  constexpr int64_t EVAL_STAGE_AFTER_EPOCH = 2;
  constexpr int64_t EVAL_STAGE_AFTER_TRAIN = 4;

  constexpr const char* CONTEXT_CACHE_FILE = "context_cache.safetensors";
  constexpr const char* CACHE_FINGERPRINT_KEY = "preprocess_fingerprint";

  // FNV-1a is deterministic across runs; std::hash isn't (libstdc++/libc++
  // randomize it). Cache fingerprint is persisted, so determinism matters.
  uint64_t fnv1a64(const std::string& s) {
    uint64_t h = 1469598103934665603ULL;
    for (const unsigned char c : s) {
      h ^= static_cast<uint64_t>(c);
      h *= 1099511628211ULL;
    }
    h ^= h >> 33;
    h *= 0xff51afd7ed558ccdULL;
    h ^= h >> 33;
    return h;
  }

  std::string compute_cache_fingerprint(const FederateConfig& cfg) {
    std::ostringstream oss;
    oss << "has_context=" << (cfg.has_context ? 1 : 0) << "\n";
    oss << "batch_size=" << cfg.batch_size << "\n";
    oss << "preprocess_params=";
    for (const auto& p : cfg.preprocess_params) oss << p << ",";
    oss << "\n";
    // Dataset schemas affect preprocess() output, so changes must invalidate the cache.
    std::vector<std::string> ds_names;
    ds_names.reserve(cfg.datasets.size());
    for (const auto& [name, _] : cfg.datasets) ds_names.push_back(name);
    std::sort(ds_names.begin(), ds_names.end());
    for (const auto& name : ds_names) {
      oss << "ds[" << name << "]={";
      for (const auto& f : cfg.datasets.at(name).fields) {
        oss << f.name << ":" << static_cast<int>(f.dtype) << ";";
      }
      oss << "}\n";
    }
    const auto hex = fnv1a64(oss.str());
    std::ostringstream hex_oss;
    hex_oss << std::hex << hex;
    return hex_oss.str();
  }

  // RAII scope guard; lambda-templated to avoid std::function heap alloc in common path.
  template <class F>
  class ScopeGuard {
   public:
    explicit ScopeGuard(F f) : fn_(std::move(f)), active_(true) {}
    ~ScopeGuard() { if (active_) fn_(); }
    void dismiss() { active_ = false; }
    ScopeGuard(const ScopeGuard&) = delete;
    ScopeGuard& operator=(const ScopeGuard&) = delete;
   private:
    F fn_;
    bool active_;
  };

  template <class F>
  ScopeGuard<F> make_scope_guard(F f) { return ScopeGuard<F>(std::move(f)); }

  // HIGH-1: reject symlinks on cache write paths to block redirection attacks
  // (e.g. symlink pointing at ~/.ssh/authorized_keys).
  void reject_if_symlink(const std::filesystem::path& path) {
    std::error_code ec;
    auto st = std::filesystem::symlink_status(path, ec);
    if (ec) return;
    if (std::filesystem::is_symlink(st)) {
      throw std::runtime_error(
          "Refusing to write through symlink at '" + path.string() +
          "'. Delete the symlink manually if the location is intentional."
      );
    }
  }

  // Only checks the immediate parent; system paths above (e.g. /var on macOS) may
  // legitimately be symlinks outside the agent's control.
  void reject_symlinked_parent(const std::filesystem::path& path) {
    auto parent = path.parent_path();
    if (parent.empty()) return;
    std::error_code ec;
    auto st = std::filesystem::symlink_status(parent, ec);
    if (ec) return;
    if (std::filesystem::is_symlink(st)) {
      throw std::runtime_error(
          "Refusing to write into symlinked cache directory '" + parent.string() +
          "'. Replace the symlink with a real directory."
      );
    }
  }

  std::unique_ptr<torch::optim::Optimizer> create_optimizer(const OptimizerConfig& opt, std::vector<torch::Tensor> params) {
    switch (opt.type) {
      case OptimizerType::SGD: {
        auto options = torch::optim::SGDOptions(opt.lr)
            .momentum(opt.sgd.momentum)
            .weight_decay(opt.sgd.weight_decay);
        return std::make_unique<torch::optim::SGD>(std::move(params), options);
      }
      case OptimizerType::ADAM: {
        auto options = torch::optim::AdamOptions(opt.lr)
            .betas({opt.adam.beta1, opt.adam.beta2})
            .weight_decay(opt.adam.weight_decay);
        return std::make_unique<torch::optim::Adam>(std::move(params), options);
      }
      case OptimizerType::ADAMW: {
        auto options = torch::optim::AdamWOptions(opt.lr)
            .betas({opt.adamw.beta1, opt.adamw.beta2})
            .weight_decay(opt.adamw.weight_decay);
        return std::make_unique<torch::optim::AdamW>(std::move(params), options);
      }
      default:
        throw std::runtime_error("Unsupported optimizer type");
    }
  }

  std::unordered_map<std::string, torch::Tensor> columns_from_dataset(
      const BinaryDataset& ds,
      const std::vector<std::string>& field_names,
      const int64_t max_records
  ) {
    std::unordered_map<std::string, torch::Tensor> result;
    for (const auto& name : field_names) {
      result[name] = ds.field(name).slice(0, 0, max_records).contiguous();
    }
    return result;
  }

  void append_string_fields_to_dict(
      DictTensor& dict,
      const std::unordered_map<std::string, StringField>& string_fields,
      const torch::Tensor& indices,
      const torch::Device device
  ) {
    const auto idx_accessor = indices.accessor<int64_t, 1>();
    const int64_t batch_size = indices.size(0);
    for (const auto& [field_name, sf] : string_fields) {
      const auto off_acc = sf.offsets.accessor<int64_t, 1>();
      const auto data_ptr = sf.data.data_ptr<int8_t>();
      std::vector<int8_t> cat_data;
      std::vector<int64_t> new_offsets;
      new_offsets.reserve(batch_size + 1);
      int64_t running = 0;
      new_offsets.push_back(0);
      for (int64_t b = 0; b < batch_size; ++b) {
        const int64_t i = idx_accessor[b];
        const int64_t start = off_acc[i];
        const int64_t end = off_acc[i + 1];
        const int64_t len = end - start;
        cat_data.insert(cat_data.end(), data_ptr + start, data_ptr + end);
        running += len;
        new_offsets.push_back(running);
      }
      auto data_t = torch::from_blob(cat_data.data(), {(int64_t)cat_data.size()}, torch::kInt8).clone().to(device);
      auto off_t = torch::from_blob(new_offsets.data(), {(int64_t)new_offsets.size()}, torch::kInt64).clone().to(device);
      dict.insert(field_name + "__data", data_t);
      dict.insert(field_name + "__offsets", off_t);
    }
  }

  std::vector<torch::jit::IValue> build_args_from_ds(
      const std::vector<std::string>& ds_names,
      const std::unordered_map<std::string, std::unordered_map<std::string, torch::Tensor>>& ds_columns,
      const torch::Tensor& indices,
      const torch::Device device,
      const std::unordered_map<std::string, std::unordered_map<std::string, StringField>>& ds_strings = {}
  ) {
    std::vector<torch::jit::IValue> args;
    args.reserve(ds_names.size());
    for (const auto& ds_name : ds_names) {
      const auto it = ds_columns.find(ds_name);
      if (it == ds_columns.end()) {
        throw std::runtime_error("build_args_from_ds: dataset '" + ds_name + "' not loaded");
      }
      auto dict = build_batch_dict(it->second, indices, device);
      const auto str_it = ds_strings.find(ds_name);
      if (str_it != ds_strings.end()) {
        append_string_fields_to_dict(dict, str_it->second, indices, device);
      }
      args.emplace_back(std::move(dict));
    }
    return args;
  }

  void eval_pass(
      torch::jit::Module& model,
      const std::unordered_map<std::string, std::unordered_map<std::string, torch::Tensor>>& ds_columns,
      const std::unordered_map<std::string, std::unordered_map<std::string, StringField>>& ds_strings,
      const std::vector<std::string>& forward_params,
      int64_t start, int64_t end, int64_t batch_size,
      torch::Device dev, int64_t stage
  ) {
    torch::NoGradGuard no_grad;
    const bool was_training = model.is_training();
    model.eval();
    auto eval_guard = make_scope_guard([&] {
      if (was_training) model.train();
    });
    std::vector<torch::jit::IValue> evaluate_args;
    evaluate_args.resize(2 + forward_params.size());
    evaluate_args.back() = stage;
    for (int64_t batch_start = start; batch_start < end; batch_start += batch_size) {
      const int64_t batch_end = std::min(batch_start + batch_size, end);
      const auto indices = torch::arange(batch_start, batch_end, torch::kLong);
      auto forward_args = build_args_from_ds(forward_params, ds_columns, indices, dev, ds_strings);
      const auto output = model.forward(forward_args).toTensor();
      evaluate_args[0] = output;
      for (size_t i = 0; i < forward_args.size(); ++i) {
        evaluate_args[1 + i] = forward_args[i];
      }
      (void)model.get_method("evaluate")(evaluate_args);
    }
  }
}

extern "C" int pytorch_train(
  const char* model_path,
  const char* config_path,
  const char* input_state_path,
  const char* dataset_dir,
  const char* output_state_path,
  const char* device_str,
  const char* cache_dir
) {
  try {
    const torch::Device dev(device_str);
    auto model = torch::jit::load(model_path);
    model.to(dev);
    model.train();
    const std::string input_path(input_state_path);
    if (!input_path.empty()) {
      auto state = read_state_from_server(input_path);

      // Re-tag the loaded tuple with the model's AgentState type — server-side
      // wrapper modules use a different qualified name that TorchScript rejects.
      const auto& load_schema = model.get_method("load").function().getSchema();
      auto expected_type = load_schema.arguments()[1].type();
      if (auto tuple = state.toTuple()) {
        auto tuple_type = expected_type->expect<c10::TupleType>();
        state = c10::ivalue::Tuple::createNamed(
            std::move(*tuple).elements(), std::move(tuple_type));
      }

      model.run_method("load", state);
    }

    const auto config = load_config(config_path);
    if (config.batch_size <= 0) throw std::runtime_error("batch_size must be positive");
    std::vector<torch::Tensor> params;
    for (const auto& p : model.parameters()) {
      if (p.requires_grad()) params.push_back(p);
    }

    std::unique_ptr<torch::optim::Optimizer> optimizer;
    if (config.flow_kind == FlowKind::TRAIN && config.optimizer_present) {
      optimizer = create_optimizer(config.optimizer, params);
    }

    if (!model.find_method("forward").has_value()) {
      throw std::runtime_error("Model must define a forward() method");
    }
    if (!model.find_method("loss").has_value()) {
      throw std::runtime_error("Model must define a loss() method");
    }
    if (config.has_context && !model.find_method("preprocess").has_value()) {
      throw std::runtime_error(
          "Model was compiled with preprocess() but the scripted artifact does not expose it — recompile the plan."
      );
    }
    const bool evaluate_present = model.find_method("evaluate").has_value();

    const std::string ds_dir(dataset_dir);
    if (!ds_dir.empty() && !config.datasets.empty()) {
      std::unordered_map<std::string, BinaryDataset> loaded_datasets;
      int64_t min_records = std::numeric_limits<int64_t>::max();

      std::unordered_set<std::string> needed;
      for (const auto& p : config.forward_params) needed.insert(p);
      for (const auto& p : config.loss_params) needed.insert(p);
      for (const auto& p : config.preprocess_params) needed.insert(p);

      std::unordered_map<std::string, std::unordered_map<std::string, StringField>> ds_strings;
      for (const auto& [ds_name, ds_config] : config.datasets) {
        if (needed.find(ds_name) == needed.end()) continue;
        bool has_numeric = false;
        for (const auto& f : ds_config.fields) {
          if (f.dtype != DType::INT8) { has_numeric = true; break; }
        }
        if (has_numeric) {
          const auto ds_path = (std::filesystem::path(ds_dir) / (ds_name + ".safetensors")).string();
          auto ds = BinaryDataset::load(ds_path);
          if (ds.num_records() < min_records) {
            min_records = ds.num_records();
          }
          loaded_datasets.emplace(ds_name, std::move(ds));
        }
        for (const auto& f : ds_config.fields) {
          if (f.dtype != DType::INT8) continue;
          const auto base = std::filesystem::path(ds_dir) / ds_name;
          const std::string strings_path = base.string() + "." + f.name + ".strings";
          const std::string offsets_path = base.string() + "." + f.name + ".offsets";
          if (!std::filesystem::exists(strings_path)) continue;
          auto str_bytes = read_file_bytes(strings_path);
          auto data_t = torch::from_blob(str_bytes.data(), {(int64_t)str_bytes.size()}, torch::kInt8).clone();
          auto off_bytes = read_file_bytes(offsets_path);
          int64_t num_offsets = (int64_t)(off_bytes.size() / sizeof(int64_t));
          auto off_t = torch::from_blob(off_bytes.data(), {num_offsets}, torch::kInt64).clone();
          ds_strings[ds_name][f.name] = StringField{data_t, off_t};
          if (!has_numeric && num_offsets > 1) {
            int64_t str_records = num_offsets - 1;
            if (str_records < min_records) min_records = str_records;
          }
        }
      }

      if (min_records == 0 || min_records == std::numeric_limits<int64_t>::max()) {
        // Empty dataset or no datasets: no-op.
      } else {
        for (const auto& [ds_name, ds] : loaded_datasets) {
          if (ds.num_records() > min_records) {
            std::cerr << "Warning: dataset '" << ds_name << "' has " << ds.num_records()
                      << " records, truncating to " << min_records << " (min across datasets)" << std::endl;
          }
        }

        std::unordered_map<std::string, std::unordered_map<std::string, torch::Tensor>> ds_columns;
        for (const auto& [ds_name, ds_config] : config.datasets) {
          if (needed.find(ds_name) == needed.end()) continue;
          std::vector<std::string> field_names;
          for (const auto& f : ds_config.fields) {
            if (f.dtype != DType::INT8) field_names.push_back(f.name);
          }
          if (!field_names.empty()) {
            ds_columns.emplace(
                ds_name,
                columns_from_dataset(loaded_datasets.at(ds_name), field_names, min_records)
            );
          } else {
            ds_columns.emplace(ds_name, std::unordered_map<std::string, torch::Tensor>{});
          }
        }

        std::unordered_map<std::string, torch::Tensor> context_columns;
        if (config.has_context) {
          const std::string cache_dir_s(cache_dir ? cache_dir : "");
          const bool caching = config.preprocess_cache && !cache_dir_s.empty();
          std::filesystem::path cache_path;
          if (caching) {
            cache_path = std::filesystem::path(cache_dir_s) / CONTEXT_CACHE_FILE;
          }

          const std::string expected_fingerprint = compute_cache_fingerprint(config);

          bool cache_hit = false;
          if (caching && std::filesystem::exists(cache_path)) {
            // HIGH-2: verify embedded fingerprint matches current config; mismatch invalidates.
            auto [loaded, meta] = load_safetensors_with_metadata(cache_path.string());
            const auto it = meta.find(CACHE_FINGERPRINT_KEY);
            if (it != meta.end() && it->second == expected_fingerprint) {
              context_columns = std::move(loaded);
              cache_hit = true;
            } else {
              std::cerr << "Warning: preprocess cache at '" << cache_path.string()
                        << "' has mismatched/absent fingerprint; recomputing." << std::endl;
              std::error_code rm_ec;
              std::filesystem::remove(cache_path, rm_ec);
            }
          }

          if (!cache_hit) {
            torch::NoGradGuard no_grad;
            // RAII-restore train() even if preprocess throws.
            model.eval();
            auto train_guard = make_scope_guard([&] { model.train(); });

            std::vector<DictTensor> chunks;
            const int64_t chunk_size = config.batch_size;
            int64_t accumulated_bytes = 0;
            const int64_t bytes_limit = config.preprocess_context_size_limit_bytes;
            for (int64_t start = 0; start < min_records; start += chunk_size) {
              const int64_t end = std::min(start + chunk_size, min_records);
              auto idx = torch::arange(start, end, torch::kLong);
              std::vector<torch::jit::IValue> preprocess_args = build_args_from_ds(
                  config.preprocess_params, ds_columns, idx, dev, ds_strings
              );
              auto result = model.get_method("preprocess")(preprocess_args);
              if (!result.isGenericDict()) {
                throw std::runtime_error(
                    "preprocess() must return a Dict[str, Tensor]"
                );
              }
              DictTensor chunk_dict;
              for (const auto& entry : result.toGenericDict()) {
                const auto t = entry.value().toTensor();
                accumulated_bytes += t.numel() * t.element_size();
                chunk_dict.insert(entry.key().toStringRef(), t);
              }
              if (accumulated_bytes > bytes_limit) {
                throw std::runtime_error(
                    "preprocess context size exceeded limit: " +
                    std::to_string(accumulated_bytes) + " bytes > " +
                    std::to_string(bytes_limit) +
                    " bytes (configurable via "
                    "FederateConfig.preprocess_context_size_limit_bytes)"
                );
              }
              chunks.push_back(std::move(chunk_dict));
            }
            context_columns = concat_dicts(chunks);

            if (caching) {
              reject_symlinked_parent(cache_path);
              reject_if_symlink(cache_path);
              std::filesystem::create_directories(cache_path.parent_path());
              std::unordered_map<std::string, std::string> meta;
              meta[CACHE_FINGERPRINT_KEY] = expected_fingerprint;
              save_safetensors_with_metadata(context_columns, meta, cache_path.string());
            }
          }
        }

        switch (config.flow_kind) {
          case FlowKind::EVALUATE: {
            if (!evaluate_present) {
              throw std::runtime_error(
                  "Flow.Evaluate requires the model to define an evaluate() method");
            }
            eval_pass(model, ds_columns, ds_strings, config.forward_params,
                      0, min_records, config.batch_size, dev,
                      EVAL_STAGE_BEFORE_TRAIN);
            break;
          }
          case FlowKind::TRAIN: {
            int64_t train_records = min_records;
            int64_t test_start = min_records;
            const bool has_eval = config.evaluate_stage > 0 && evaluate_present;
            if (has_eval && config.dataset_frac > 0.0) {
              train_records = std::max(int64_t(1),
                  static_cast<int64_t>(min_records * (1.0 - config.dataset_frac)));
              test_start = train_records;
            }

            if (has_eval && (config.evaluate_stage & EVAL_STAGE_BEFORE_TRAIN)) {
              eval_pass(model, ds_columns, ds_strings, config.forward_params,
                        test_start, min_records, config.batch_size, dev,
                        EVAL_STAGE_BEFORE_TRAIN);
            }

            if (!config.optimizer_present) {
              for (auto& p : params) {
                if (p.grad().defined()) p.mutable_grad().zero_();
              }
            }

            for (int epoch = 0; epoch < config.local_epochs; epoch++) {
              torch::Tensor perm;
              if (config.shuffle) {
                perm = torch::randperm(train_records, torch::kLong);
              }

              for (int64_t batch_start = 0; batch_start < train_records;
                   batch_start += config.batch_size) {
                const int64_t batch_end = std::min(
                    batch_start + static_cast<int64_t>(config.batch_size), train_records
                );
                torch::Tensor indices;
                if (config.shuffle) {
                  indices = perm.slice(0, batch_start, batch_end);
                } else {
                  indices = torch::arange(batch_start, batch_end, torch::kLong);
                }

                if (config.optimizer_present) {
                  optimizer->zero_grad();
                }

                auto forward_args = build_args_from_ds(
                    config.forward_params, ds_columns, indices, dev, ds_strings);
                const auto output = model.forward(forward_args).toTensor();

                std::vector<torch::jit::IValue> loss_args;
                loss_args.reserve(2 + config.loss_params.size());
                loss_args.emplace_back(output);
                if (config.has_context) {
                  loss_args.emplace_back(build_batch_dict(context_columns, indices, dev));
                }
                for (const auto& ds_name : config.loss_params) {
                  auto loss_dict = build_batch_dict(ds_columns.at(ds_name), indices, dev);
                  const auto str_it = ds_strings.find(ds_name);
                  if (str_it != ds_strings.end()) {
                    append_string_fields_to_dict(loss_dict, str_it->second, indices, dev);
                  }
                  loss_args.emplace_back(std::move(loss_dict));
                }

                const auto loss = model.get_method("loss")(loss_args).toTensor();
                loss.backward();

                if (config.optimizer_present) {
                  optimizer->step();
                }
              }

              // AFTER_EPOCH
              if (has_eval && (config.evaluate_stage & EVAL_STAGE_AFTER_EPOCH)) {
                eval_pass(model, ds_columns, ds_strings, config.forward_params,
                          test_start, min_records, config.batch_size, dev,
                          EVAL_STAGE_AFTER_EPOCH);
              }
            }

            // Hygiene
            if (config.optimizer_present) {
              for (auto& p : params) {
                if (p.grad().defined()) p.mutable_grad().zero_();
              }
            }

            if (has_eval && (config.evaluate_stage & EVAL_STAGE_AFTER_TRAIN)) {
              eval_pass(model, ds_columns, ds_strings, config.forward_params,
                        test_start, min_records, config.batch_size, dev,
                        EVAL_STAGE_AFTER_TRAIN);
            }
            break;
          }
          default:
            throw std::runtime_error(
                "Unknown FlowKind enum value: " +
                std::to_string(static_cast<int>(config.flow_kind)));
        }
      }
    }

    const auto dumped = model.run_method("dump");
    write_state_for_server(dumped, output_state_path);
    return 0;
  } catch (const std::exception& e) {
    last_error = e.what();
    return -1;
  }
}

extern "C" int pytorch_run_batch_converter(
  const char* converter_path,
  const char* source_datasets_json,
  const char* output_path,
  const char* device_str
) {
  try {
    namespace fs = std::filesystem;
    const torch::Device dev(device_str);
    auto converter = torch::jit::load(converter_path);
    converter.to(dev);

    c10::Dict<std::string, torch::Tensor> source_dict;
    const std::string json_str(source_datasets_json);

    auto sources = nlohmann::json::parse(json_str.empty() ? "{}" : json_str);
    const bool multi_source = sources.size() > 1;

    for (const auto& [param_name, path_val] : sources.items()) {
      const std::string src_path = path_val.get<std::string>();
      if (src_path.empty()) continue;
      const auto cpu_tensors = load_safetensors(src_path);
      const std::string prefix = multi_source ? (param_name + "__") : "";
      for (const auto& [name, tensor] : cpu_tensors) {
        source_dict.insert(prefix + name, tensor.to(dev));
      }
      const std::string base = fs::path(src_path).stem().string();
      const std::string dir = fs::path(src_path).parent_path().string();
      for (const auto& entry : fs::directory_iterator(dir)) {
        const std::string fname = entry.path().filename().string();
        const std::string suffix = ".strings";
        if (fname.rfind(base + ".", 0) == 0 && fname.size() > suffix.size()
            && fname.compare(fname.size() - suffix.size(), suffix.size(), suffix) == 0) {
          const std::string field = fname.substr(base.size() + 1, fname.size() - base.size() - 1 - suffix.size());
          auto str_bytes = read_file_bytes(entry.path().string());
          auto data_t = torch::from_blob(str_bytes.data(), {(int64_t)str_bytes.size()}, torch::kInt8).clone().to(dev);
          source_dict.insert(prefix + field + "__data", data_t);
          const std::string offsets_path = dir + "/" + base + "." + field + ".offsets";
          auto off_bytes = read_file_bytes(offsets_path);
          auto off_t = torch::from_blob(off_bytes.data(), {(int64_t)(off_bytes.size() / 8)}, torch::kInt64).clone().to(dev);
          source_dict.insert(prefix + field + "__offsets", off_t);
        }
      }
    }

    auto result = sources.empty()
      ? converter.forward({})
      : converter.forward({source_dict});

    std::unordered_map<std::string, torch::Tensor> numeric_tensors;
    std::unordered_map<std::string, torch::Tensor> string_data;
    std::unordered_map<std::string, torch::Tensor> string_offsets;
    if (result.isGenericDict()) {
      for (const auto& entry : result.toGenericDict()) {
        const auto key = entry.key().toStringRef();
        auto t = entry.value().toTensor().cpu();
        if (key.size() > 6 && key.substr(key.size() - 6) == "__data") {
          string_data[key.substr(0, key.size() - 6)] = std::move(t);
        } else if (key.size() > 9 && key.substr(key.size() - 9) == "__offsets") {
          string_offsets[key.substr(0, key.size() - 9)] = std::move(t);
        } else {
          numeric_tensors[key] = std::move(t);
        }
      }
    }

    save_safetensors(numeric_tensors, output_path);

    const std::string out_base = fs::path(output_path).stem().string();
    const std::string out_dir = fs::path(output_path).parent_path().string();
    for (const auto& [field_name, data_t] : string_data) {
      const std::string strings_file = out_dir + "/" + out_base + "." + field_name + ".strings";
      const auto data_ptr = data_t.data_ptr<int8_t>();
      const int64_t data_size = data_t.numel();
      std::ofstream sf(strings_file, std::ios::binary);
      sf.write(reinterpret_cast<const char*>(data_ptr), data_size);

      const auto off_it = string_offsets.find(field_name);
      if (off_it != string_offsets.end()) {
        const std::string offsets_file = out_dir + "/" + out_base + "." + field_name + ".offsets";
        const auto off_ptr = off_it->second.data_ptr<int64_t>();
        const int64_t off_size = off_it->second.numel();
        std::ofstream of(offsets_file, std::ios::binary);
        of.write(reinterpret_cast<const char*>(off_ptr), off_size * sizeof(int64_t));
      }
    }

    return 0;
  } catch (const std::exception& e) {
    last_error = e.what();
    return -1;
  }
}

extern "C" const char* get_last_training_error() {
  return last_error.c_str();
}

extern "C" const char* pytorch_gpu_device() {
  try {
    if (torch::cuda::is_available()) {
      gpu_device_cache = "cuda";
      return gpu_device_cache.c_str();
    }
  } catch (...) {}
#ifdef __APPLE__
  try {
    if (torch::mps::is_available()) {
      gpu_device_cache = "mps";
      return gpu_device_cache.c_str();
    }
  } catch (...) {}
#endif
  gpu_device_cache = "cpu";
  return gpu_device_cache.c_str();
}

extern "C" const char* pytorch_gpu_device_name() {
#ifdef USE_CUDA
  try {
    if (torch::cuda::is_available() && torch::cuda::device_count() > 0) {
      const auto* prop = at::cuda::getDeviceProperties(0);
      gpu_device_name_cache = prop->name;
      return gpu_device_name_cache.c_str();
    }
  } catch (...) {}
#endif
#ifdef __APPLE__
  try {
    if (torch::mps::is_available()) {
      gpu_device_name_cache = "Apple Metal GPU";
      return gpu_device_name_cache.c_str();
    }
  } catch (...) {}
#endif
  gpu_device_name_cache.clear();
  return gpu_device_name_cache.c_str();
}
