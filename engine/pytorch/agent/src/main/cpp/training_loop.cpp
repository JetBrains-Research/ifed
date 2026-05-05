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
#include <functional>
#include <sstream>
#include <string>
#include <memory>
#include <filesystem>
#include <iostream>
#include <vector>
#include <unordered_map>


namespace {
  using namespace ifed::pytorch;

  thread_local std::string last_error;
  thread_local std::string gpu_device_cache;
  thread_local std::string gpu_device_name_cache;

  // Unit-buffer cout so TorchScript print() inside forward/loss/preprocess/Dataset.make()
  // reaches the parent process before exit (worker stdout is always a pipe).
  const bool _stdout_unitbuf_init = []{
    std::cout.setf(std::ios::unitbuf);
    return true;
  }();

  // Must match ifed.py's INCOMING / TRAINING / TRAINED module-level ints.
  constexpr int64_t EVAL_PHASE_INCOMING = 0;
  constexpr int64_t EVAL_PHASE_TRAINING = 1;
  constexpr int64_t EVAL_PHASE_TRAINED = 2;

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

  std::vector<torch::jit::IValue> build_args_from_ds(
      const std::vector<std::string>& ds_names,
      const std::unordered_map<std::string, std::unordered_map<std::string, torch::Tensor>>& ds_columns,
      const torch::Tensor& indices,
      const torch::Device device
  ) {
    std::vector<torch::jit::IValue> args;
    args.reserve(ds_names.size());
    for (const auto& ds_name : ds_names) {
      const auto it = ds_columns.find(ds_name);
      if (it == ds_columns.end()) {
        throw std::runtime_error("build_args_from_ds: dataset '" + ds_name + "' not loaded");
      }
      args.emplace_back(build_batch_dict(it->second, indices, device));
    }
    return args;
  }

  void eval_pass_full(
      torch::jit::Module& model,
      const std::unordered_map<std::string, std::unordered_map<std::string, torch::Tensor>>& ds_columns,
      const std::vector<std::string>& forward_params,
      int64_t min_records, int64_t batch_size,
      torch::Device dev, int64_t phase, bool dispatch_evaluate
  ) {
    torch::NoGradGuard no_grad;
    const bool was_training = model.is_training();
    model.eval();
    auto eval_guard = make_scope_guard([&] {
      if (was_training) model.train();
    });
    // Layout: [0]=output, [1..N]=forward args, [N+1]=phase. Reused across batches.
    std::vector<torch::jit::IValue> evaluate_args;
    if (dispatch_evaluate) {
      evaluate_args.resize(2 + forward_params.size());
      evaluate_args.back() = phase;
    }
    for (int64_t batch_start = 0; batch_start < min_records;
         batch_start += batch_size) {
      const int64_t batch_end = std::min(
          batch_start + batch_size, min_records
      );
      const auto indices = torch::arange(batch_start, batch_end, torch::kLong);
      auto forward_args = build_args_from_ds(forward_params, ds_columns, indices, dev);
      const auto output = model.forward(forward_args).toTensor();
      if (dispatch_evaluate) {
        evaluate_args[0] = output;
        for (size_t i = 0; i < forward_args.size(); ++i) {
          evaluate_args[1 + i] = forward_args[i];
        }
        (void)model.get_method("evaluate")(evaluate_args);
      }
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

    const std::string ds_dir(dataset_dir);
    if (!ds_dir.empty() && !config.datasets.empty()) {
      std::unordered_map<std::string, BinaryDataset> loaded_datasets;
      int64_t min_records = std::numeric_limits<int64_t>::max();
      for (const auto& [ds_name, ds_config] : config.datasets) {
        const auto ds_path = (std::filesystem::path(ds_dir) / (ds_name + ".safetensors")).string();
        auto ds = BinaryDataset::load(ds_path);
        if (ds.num_records() < min_records) {
          min_records = ds.num_records();
        }
        loaded_datasets.emplace(ds_name, std::move(ds));
      }

      if (min_records == 0) {
        // Empty dataset: no-op.
      } else {
        for (const auto& [ds_name, ds] : loaded_datasets) {
          if (ds.num_records() > min_records) {
            std::cerr << "Warning: dataset '" << ds_name << "' has " << ds.num_records()
                      << " records, truncating to " << min_records << " (min across datasets)" << std::endl;
          }
        }

        std::unordered_map<std::string, std::unordered_map<std::string, torch::Tensor>> ds_columns;
        for (const auto& [ds_name, ds_config] : config.datasets) {
          std::vector<std::string> field_names;
          for (const auto& f : ds_config.fields) {
            field_names.push_back(f.name);
          }
          if (!field_names.empty()) {
            ds_columns.emplace(
                ds_name,
                columns_from_dataset(loaded_datasets.at(ds_name), field_names, min_records)
            );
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
                  config.preprocess_params, ds_columns, idx, dev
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
            eval_pass_full(
                model, ds_columns, config.forward_params,
                min_records, config.batch_size, dev,
                EVAL_PHASE_INCOMING, config.evaluate_present
            );
            break;
          }
          case FlowKind::TRAIN: {
            if (config.eval_before && config.evaluate_present) {
              eval_pass_full(
                  model, ds_columns, config.forward_params,
                  min_records, config.batch_size, dev,
                  EVAL_PHASE_INCOMING, true
              );
            }

            if (!config.optimizer_present) {
              // FedSGD: accumulate grads across batches; zero once.
              for (auto& p : params) {
                if (p.grad().defined()) p.mutable_grad().zero_();
              }
            }

            // has_context: shuffle once per epoch and reuse indices for data+context
            // so paired rows stay aligned.
            for (int epoch = 0; epoch < config.local_epochs; epoch++) {
              torch::Tensor perm;
              if (config.has_context) {
                perm = torch::randperm(min_records, torch::kLong);
              }

              for (int64_t batch_start = 0; batch_start < min_records;
                   batch_start += config.batch_size) {
                const int64_t batch_end = std::min(
                    batch_start + static_cast<int64_t>(config.batch_size), min_records
                );
                torch::Tensor indices;
                if (config.has_context) {
                  indices = perm.slice(0, batch_start, batch_end);
                } else {
                  indices = torch::arange(batch_start, batch_end, torch::kLong);
                }

                if (config.optimizer_present) {
                  optimizer->zero_grad();
                }

                auto forward_args = build_args_from_ds(
                    config.forward_params, ds_columns, indices, dev);
                const auto output = model.forward(forward_args).toTensor();

                // loss(output, [ctx if RL,] *loss_data_args)
                std::vector<torch::jit::IValue> loss_args;
                loss_args.reserve(2 + config.loss_params.size());
                loss_args.emplace_back(output);
                if (config.has_context) {
                  loss_args.emplace_back(build_batch_dict(context_columns, indices, dev));
                }
                for (const auto& ds_name : config.loss_params) {
                  loss_args.emplace_back(build_batch_dict(ds_columns.at(ds_name), indices, dev));
                }

                const auto loss = model.get_method("loss")(loss_args).toTensor();
                loss.backward();

                // TRAINING phase: between backward() and step() so metrics see the
                // same weights as forward(). Detach output to keep autograd out of
                // evaluate()'s buffer updates.
                if (config.eval_running && config.evaluate_present) {
                  torch::NoGradGuard no_grad_eval;
                  std::vector<torch::jit::IValue> evaluate_args;
                  evaluate_args.reserve(2 + forward_args.size());
                  evaluate_args.emplace_back(output.detach());
                  for (const auto& a : forward_args) evaluate_args.emplace_back(a);
                  evaluate_args.emplace_back(EVAL_PHASE_TRAINING);
                  (void)model.get_method("evaluate")(evaluate_args);
                }

                if (config.optimizer_present) {
                  optimizer->step();
                }
              }
            }

            if (config.eval_after && config.evaluate_present) {
              eval_pass_full(
                  model, ds_columns, config.forward_params,
                  min_records, config.batch_size, dev,
                  EVAL_PHASE_TRAINED, true
              );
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

extern "C" int pytorch_run_builder_record_by_record(
  const char* builder_path,
  const char* base_dataset_path,
  const char* output_path,
  long generator_limit,
  const char* device_str
) {
  try {
    const torch::Device dev(device_str);
    auto builder = torch::jit::load(builder_path);
    builder.to(dev);

    std::vector<std::string> field_order;
    std::unordered_map<std::string, size_t> field_index;
    std::vector<std::vector<torch::Tensor>> rows;

    auto append_row = [&](const c10::Dict<c10::IValue, c10::IValue>& out_dict) {
      for (const auto& entry : out_dict) {
        const auto& key = entry.key().toStringRef();
        if (field_index.find(key) == field_index.end()) {
          field_index[key] = field_order.size();
          field_order.push_back(key);
          // Backfill prior rows when a new field appears late.
          for (auto& row : rows) row.emplace_back();
        }
      }
      std::vector<torch::Tensor> row(field_order.size());
      for (const auto& entry : out_dict) {
        const auto& key = entry.key().toStringRef();
        row[field_index[key]] = entry.value().toTensor();
      }
      rows.push_back(std::move(row));
    };

    const std::string base_path(base_dataset_path);
    if (!base_path.empty()) {
      // Transformer: iterate base dataset records, call builder per record.
      const auto cpu_tensors = load_safetensors(base_path);
      if (cpu_tensors.empty()) {
        save_safetensors({}, output_path);
        return 0;
      }
      // Bulk-transfer to device once, then slice on-device per record.
      std::unordered_map<std::string, torch::Tensor> tensors;
      for (const auto& [name, tensor] : cpu_tensors) {
        tensors[name] = tensor.to(dev);
      }
      const long num_records = tensors.begin()->second.size(0);

      for (long i = 0; i < num_records; i++) {
        c10::Dict<std::string, torch::Tensor> record_dict;
        for (const auto& [name, tensor] : tensors) {
          record_dict.insert(name, tensor[i]);
        }

        auto result = builder.forward({record_dict});
        if (result.isNone()) continue;  // filtered
        append_row(result.toGenericDict());
      }
    } else {
      // Generator: call builder repeatedly until None or limit
      for (long i = 0; i < generator_limit; i++) {
        c10::Dict<std::string, torch::Tensor> empty_dict;
        auto result = builder.forward({empty_dict});
        if (result.isNone()) break;  // stop
        append_row(result.toGenericDict());
      }
    }

    // Stack per-row tensors into columns; drop entirely-empty placeholder columns.
    std::unordered_map<std::string, torch::Tensor> output_tensors;
    for (size_t f = 0; f < field_order.size(); f++) {
      std::vector<torch::Tensor> col;
      col.reserve(rows.size());
      for (const auto& row : rows) {
        if (row.size() > f && row[f].defined()) col.push_back(row[f]);
      }
      if (col.empty()) continue;
      output_tensors[field_order[f]] = torch::stack(col);
    }

    save_safetensors(output_tensors, output_path);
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
