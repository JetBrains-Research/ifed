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
#include <string>
#include <memory>
#include <filesystem>
#include <iostream>
#include <deque>
#include <vector>
#include <unordered_map>


namespace {
  using namespace ifed::pytorch;

  thread_local std::string last_error;
  thread_local std::string gpu_device_cache;
  thread_local std::string gpu_device_name_cache;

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

}

extern "C" int pytorch_train(
  const char* model_path,
  const char* config_path,
  const char* input_state_path,
  const char* dataset_dir,
  const char* output_state_path,
  const char* device_str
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
    if (!model.find_method("loss").has_value()) {
      throw std::runtime_error("Model must define a loss() method");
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

        // Extract dict tensors for each dataset referenced by forward/loss
        std::unordered_map<std::string, DictTensor> ds_dicts;
        for (const auto& [ds_name, ds_config] : config.datasets) {
          const auto& ds = loaded_datasets.at(ds_name);
          std::vector<std::string> field_names;
          for (const auto& f : ds_config.fields) {
            field_names.push_back(f.name);
          }
          if (!field_names.empty()) {
            ds_dicts.emplace(ds_name, ds.extract_dict(field_names, min_records));
          }
        }

        // Build forward arg dicts and loss arg dicts
        std::vector<DictTensor> forward_dicts;
        for (const auto& ds_name : config.forward_params) {
          forward_dicts.push_back(ds_dicts.at(ds_name));
        }
        std::vector<DictTensor> loss_dicts;
        for (const auto& ds_name : config.loss_params) {
          loss_dicts.push_back(ds_dicts.at(ds_name));
        }

        // Batch all dicts together (same batch boundaries)
        // Combine forward + loss dicts for batching
        std::vector<DictTensor> all_dicts;
        all_dicts.insert(all_dicts.end(), forward_dicts.begin(), forward_dicts.end());
        all_dicts.insert(all_dicts.end(), loss_dicts.begin(), loss_dicts.end());
        const auto batched = batch_dicts(all_dicts, config.batch_size, min_records);

        const size_t n_forward = forward_dicts.size();

        for (int epoch = 0; epoch < config.local_epochs; epoch++) {
          for (const auto& batch : batched) {
            optimizer->zero_grad();

            // Build forward IValues — move tensors to device
            std::vector<torch::jit::IValue> forward_args;
            for (size_t i = 0; i < n_forward; i++) {
              DictTensor dev_dict;
              for (const auto& entry : batch[i]) {
                dev_dict.insert(entry.key(), entry.value().to(dev));
              }
              forward_args.emplace_back(dev_dict);
            }
            const auto output = model.forward(forward_args).toTensor();

            // Build loss IValues — output + loss dataset dicts
            std::vector<torch::jit::IValue> loss_args;
            loss_args.emplace_back(output);
            for (size_t i = n_forward; i < batch.size(); i++) {
              DictTensor dev_dict;
              for (const auto& entry : batch[i]) {
                dev_dict.insert(entry.key(), entry.value().to(dev));
              }
              loss_args.emplace_back(dev_dict);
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
  long tail_size,
  const char* device_str
) {
  try {
    const torch::Device dev(device_str);
    auto builder = torch::jit::load(builder_path);
    builder.to(dev);

    // Each row is a vector of tensors aligned with field_order.
    // When tail_size > 0 we keep at most tail_size rows; older rows are evicted
    // from the front of the deque so peak memory is O(tail_size).
    std::vector<std::string> field_order;
    std::unordered_map<std::string, size_t> field_index;
    std::deque<std::vector<torch::Tensor>> rows;
    const bool bounded = tail_size > 0;
    const size_t cap = bounded ? static_cast<size_t>(tail_size) : 0;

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
      if (bounded && rows.size() == cap) {
        rows.pop_front();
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
