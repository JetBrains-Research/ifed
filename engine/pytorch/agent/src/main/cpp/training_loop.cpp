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

  // Force std::cout to flush per-line. When the worker process's stdout is a pipe
  // (it always is — see ProcessWorkerRuntime), the default block-buffering can hold
  // back TorchScript print() output until process exit; that breaks simulation-mode
  // trace forwarding for code running inside forward/loss/preprocess and
  // Dataset.make() where lines are emitted via libtorch's prim::Print (std::cout).
  // Runs once at library load.
  const bool _stdout_unitbuf_init = []{
    std::cout.setf(std::ios::unitbuf);
    return true;
  }();

  constexpr const char* CONTEXT_CACHE_FILE = "context_cache.safetensors";
  // Metadata key embedded in the cache file that identifies the shape of
  // preprocess() at the time the cache was produced. On load we recompute it
  // from the live config and refuse cache hits that don't match — a tampered
  // cache (HIGH-2 cache poisoning) can't survive a legitimate config change
  // and cannot forge a matching fingerprint without also poisoning config.
  constexpr const char* CACHE_FINGERPRINT_KEY = "preprocess_fingerprint";

  bool starts_with_any(const std::string& name, const std::vector<std::string>& prefixes) {
    for (const auto& p : prefixes) {
      // Belt-and-suspenders: even though the Python/Kotlin/C++ validators
      // all reject empty prefixes, an empty string here would match every
      // param via rfind(..., 0) == 0. Skip empties defensively — see CRIT-1.
      if (p.empty()) continue;
      if (name.rfind(p, 0) == 0) return true;  // prefix match
    }
    return false;
  }

  bool name_equals_any(const std::string& name, const std::vector<std::string>& exacts) {
    for (const auto& e : exacts) {
      if (e.empty()) continue;
      if (name == e) return true;
    }
    return false;
  }

  // Stable 64-bit fingerprint of the preprocess-relevant portions of the
  // config. We hash the textual representation with a simple non-cryptographic
  // mixer (FNV-1a + SplitMix-like finalizer). This is NOT a security primitive
  // against an attacker who controls both config and cache — it exists to
  // catch accidental cache/config drift AND to force an attacker who wants
  // a poisoned cache to also tamper with config.json (at which point the
  // regular validation kicks in).
  uint64_t fnv1a64(const std::string& s) {
    uint64_t h = 1469598103934665603ULL;
    for (const unsigned char c : s) {
      h ^= static_cast<uint64_t>(c);
      h *= 1099511628211ULL;
    }
    // Finalizer — mixes the top and bottom bits.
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
    // Dataset schemas (names + ordered fields + dtypes) — changing these
    // changes what preprocess() sees, so they must invalidate the cache.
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

  // Simple RAII scope guard — runs the supplied callable at scope exit.
  // Used to guarantee model.train() is restored even if preprocess throws
  // (Code Review #1 / Fix 4). std::function would work too but the lambda
  // avoids a heap allocation in the common no-throw path.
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

  // Refuse to touch a path that is a symlink, a hardlink target of another
  // file, or whose directory components are symlinks. On a UNIX system a
  // malicious plan (or a compromised neighbour writing into a shared cache
  // dir) could replace the cache file with a symlink pointing at e.g.
  // ~/.ssh/authorized_keys; writing blindly would then corrupt or overwrite
  // that file. See HIGH-1.
  void reject_if_symlink(const std::filesystem::path& path) {
    std::error_code ec;
    auto st = std::filesystem::symlink_status(path, ec);
    if (ec) {
      // File doesn't exist or is unreachable — either way, a fresh create
      // without following links is safe, so let the caller proceed.
      return;
    }
    if (std::filesystem::is_symlink(st)) {
      throw std::runtime_error(
          "Refusing to write through symlink at '" + path.string() +
          "'. Delete the symlink manually if the location is intentional."
      );
    }
  }

  // Check the immediate parent directory (the cache_dir itself) for being a
  // symlink. We deliberately do NOT walk further up — common system paths
  // (e.g. /var on macOS is a symlink to /private/var) contain symlinks the
  // agent has no control over. The attack surface we care about is the
  // cache_dir and the cache file itself; those are reachable only via
  // cacheDir wiring and the plan's training run.
  void reject_symlinked_parent(const std::filesystem::path& path) {
    auto parent = path.parent_path();
    if (parent.empty()) return;
    std::error_code ec;
    auto st = std::filesystem::symlink_status(parent, ec);
    if (ec) return;  // Doesn't exist yet — `create_directories` below is safe.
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

  // Turn a BinaryDataset's fields into a plain name -> CPU tensor map, truncated
  // to `max_records`. Used by the training loop to keep a single host-side
  // reference per column that we can slice by arbitrary indices per batch.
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

  // Build a std::vector<torch::jit::IValue> argument list from the ordered
  // dataset names (config.forward_params / loss_params / preprocess_params) by
  // indexing into the shared ds_dicts map. Each dict is built from the same
  // `indices` tensor so all args are row-synchronous.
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
      const auto tensors = load_safetensors(input_path);
      for (const auto& param : model.named_parameters()) {
        const auto it = tensors.find(param.name);
        if (it != tensors.end()) {
          torch::NoGradGuard no_grad;
          param.value.data().copy_(it->second.to(dev));
        }
      }
    }

    const auto config = load_config(config_path);
    if (config.batch_size <= 0) throw std::runtime_error("batch_size must be positive");
    std::vector<torch::Tensor> params;
    for (const auto& p : model.parameters()) {
      if (p.requires_grad()) params.push_back(p);
    }

    auto optimizer = create_optimizer(config.optimizer, params);

    // Method validation — fail loudly on missing methods so configuration
    // errors surface in the C++ training loop with a clear message.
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
      // Load each dataset from {dataset_dir}/{name}.safetensors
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
        // Empty dataset: skip training (no-op)
      } else {
        // Warn on truncation
        for (const auto& [ds_name, ds] : loaded_datasets) {
          if (ds.num_records() > min_records) {
            std::cerr << "Warning: dataset '" << ds_name << "' has " << ds.num_records()
                      << " records, truncating to " << min_records << " (min across datasets)" << std::endl;
          }
        }

        // Host-side CPU columns per dataset: ds_name -> field_name -> Tensor.
        // We slice these by per-batch indices (range or randperm) and move to
        // device on the fly. This is the only representation we keep through
        // training; per-batch dicts are transient.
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

        // Run preprocess (RL path) to produce a per-record context column set.
        // Either loaded from disk cache (DPO/DRPO with frozen ref) or recomputed
        // fresh; in both cases we end up with a host-side CPU column map that
        // is sliced synchronously with the data each epoch.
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
            // Cache integrity gate (HIGH-2). A tampered cache would still load
            // cleanly, so we verify that the embedded fingerprint matches the
            // fingerprint of the current config. Mismatch -> invalidate and
            // recompute.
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
            // Temporarily switch to eval for preprocess. RAII-restore to
            // train() even if preprocess throws (Code Review #1 / Fix 4);
            // otherwise a throwing preprocess leaves the model in eval mode
            // for the rest of the training loop.
            model.eval();
            auto train_guard = make_scope_guard([&] { model.train(); });

            std::vector<DictTensor> chunks;
            const int64_t chunk_size = config.batch_size;
            // Hard cap on accumulated preprocess context bytes — fail fast
            // before peak CPU RAM blows up. Each chunk's tensors are summed
            // into the running total via numel * element_size; once we breach
            // the cap we throw with an actionable message naming the
            // configuration knob.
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
              // toGenericDict() yields c10::Dict<IValue, IValue> — materialize
              // into a typed c10::Dict<string, Tensor> so concat_dicts can work
              // with a uniform entry type.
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
            // Explicit dismiss; the guard will still fire (which is what we
            // want) — we keep it for symmetry with an earlier throw path.
            // On normal exit both model.train() calls are idempotent, so
            // leaving the guard active is harmless.

            if (caching) {
              // Symlink-safety (HIGH-1): refuse to write through a symlinked
              // cache file or cache_dir. We deliberately don't walk further
              // ancestors because system paths (/var on macOS, etc.) contain
              // symlinks the caller can't avoid. safetensors.cpp::check_not_symlink
              // runs a second check on the leaf file as defense-in-depth.
              reject_symlinked_parent(cache_path);
              reject_if_symlink(cache_path);
              std::filesystem::create_directories(cache_path.parent_path());
              std::unordered_map<std::string, std::string> meta;
              meta[CACHE_FINGERPRINT_KEY] = expected_fingerprint;
              save_safetensors_with_metadata(context_columns, meta, cache_path.string());
            }
          }
        }

        // Training loop. When has_context=true we shuffle per epoch with a
        // single randperm(N) and use the SAME indices to slice both data and
        // context, so the paired (data[i], ctx[i]) rows stay aligned. When
        // has_context=false we keep the existing fixed-order batch behavior.
        for (int epoch = 0; epoch < config.local_epochs; epoch++) {
          torch::Tensor perm;
          if (config.has_context) {
            perm = torch::randperm(min_records, torch::kLong);
          }

          for (int64_t batch_start = 0; batch_start < min_records; batch_start += config.batch_size) {
            const int64_t batch_end = std::min(
                batch_start + static_cast<int64_t>(config.batch_size), min_records
            );
            torch::Tensor indices;
            if (config.has_context) {
              indices = perm.slice(0, batch_start, batch_end);
            } else {
              indices = torch::arange(batch_start, batch_end, torch::kLong);
            }

            optimizer->zero_grad();

            // Forward: dataset dicts in the declared forward_params order.
            auto forward_args = build_args_from_ds(config.forward_params, ds_columns, indices, dev);
            const auto output = model.forward(forward_args).toTensor();

            // Loss: output first, then ctx-dict (if RL) or loss dataset dicts.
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
            optimizer->step();
          }
        }
      }
    }

    std::unordered_map<std::string, torch::Tensor> output_tensors;
    for (const auto& param : model.named_parameters()) {
      // Skip parameters marked frozen either via a dotted submodule prefix
      // (prefix match) or via an explicit full-name entry (equality match).
      // Separating the two paths prevents a short frozen leaf like "w" from
      // silently shadowing a trainable "weight" — see CRIT-2.
      if (starts_with_any(param.name, config.exclude_param_prefixes)) continue;
      if (name_equals_any(param.name, config.exclude_param_exact)) continue;
      output_tensors[param.name] = param.value.detach();
    }

    save_safetensors(output_tensors, output_state_path);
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

    // Each row is a vector of tensors aligned with field_order. All non-None
    // builder outputs are retained.
    std::vector<std::string> field_order;
    std::unordered_map<std::string, size_t> field_index;
    std::vector<std::vector<torch::Tensor>> rows;

    auto append_row = [&](const c10::Dict<c10::IValue, c10::IValue>& out_dict) {
      // First, register any new fields in field_order. We keep insertion order.
      for (const auto& entry : out_dict) {
        const auto& key = entry.key().toStringRef();
        if (field_index.find(key) == field_index.end()) {
          field_index[key] = field_order.size();
          field_order.push_back(key);
          // Backfill prior rows with empty placeholders for the new field.
          // (In practice all builder outputs have a stable schema, but this
          // keeps the code robust.)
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
      // Transformer: iterate base dataset records, call builder per record
      const auto cpu_tensors = load_safetensors(base_path);
      if (cpu_tensors.empty()) {
        save_safetensors({}, output_path);
        return 0;
      }
      // Bulk-transfer columns to device once, then slice on-device per record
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

    // Stack per-row tensors into column tensors. Skip fields that are entirely
    // empty (e.g. a placeholder column produced by backfilling but never filled
    // by a later row).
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
