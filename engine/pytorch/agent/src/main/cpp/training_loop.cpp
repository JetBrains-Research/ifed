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

  std::function<torch::Tensor(torch::Tensor, torch::Tensor)> create_loss(LossType loss) {
    switch (loss) {
      case LossType::CROSS_ENTROPY:
        return [](torch::Tensor output, torch::Tensor target) {
          return torch::nn::functional::cross_entropy(output, target.to(torch::kLong));
        };
      case LossType::MSE:
        return [](torch::Tensor output, torch::Tensor target) {
          return torch::mse_loss(output.squeeze(), target.to(torch::kFloat32));
        };
      case LossType::BCE_WITH_LOGITS:
        return [](torch::Tensor output, torch::Tensor target) {
          return torch::binary_cross_entropy_with_logits(output.squeeze(), target.to(torch::kFloat32));
        };
      default:
        throw std::runtime_error("Unsupported loss type");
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
    std::vector<torch::Tensor> params;
    for (const auto& p : model.parameters()) {
      if (p.requires_grad()) params.push_back(p);
    }

    auto optimizer = create_optimizer(config.optimizer, params);
    const auto loss_fn = create_loss(config.loss);
    const bool has_custom_loss = model.find_method("loss").has_value();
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

        // Collect inputs from all datasets, find target
        std::vector<torch::Tensor> all_input_parts;
        torch::Tensor target_tensor;
        bool target_found = false;
        for (const auto& [ds_name, ds_config] : config.datasets) {
          const auto& ds = loaded_datasets.at(ds_name);
          if (!ds_config.input.empty()) {
            std::vector<std::string> input_fields;
            for (const auto& field : ds_config.input) {
              input_fields.push_back(field.name);
            }
            all_input_parts.push_back(ds.extract_inputs(input_fields, torch::kFloat32, min_records));
          }
          if (ds_config.has_target) {
            target_tensor = ds.extract_target(ds_config.target.name, to_scalar_type(ds_config.target.dtype), min_records);
            target_found = true;
          }
        }

        if (!target_found) {
          throw std::runtime_error("No target field found in any dataset config");
        }

        const auto batches = combine_and_batch(all_input_parts, target_tensor, config.batch_size);
        for (int epoch = 0; epoch < config.local_epochs; epoch++) {
          for (auto& batch : batches) {
            optimizer->zero_grad();
            const auto input = batch.input.to(dev);
            const auto target = batch.target.to(dev);
            const auto loss = has_custom_loss
              ? model.run_method("loss", input, target).toTensor()
              : loss_fn(model.forward({input}).toTensor(), target);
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
  const char* device_str
) {
  try {
    const torch::Device dev(device_str);
    auto builder = torch::jit::load(builder_path);
    builder.to(dev);

    // Accumulate output tensors per field: name -> list of per-record tensors
    std::unordered_map<std::string, std::vector<torch::Tensor>> columns;
    std::vector<std::string> field_order;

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

        auto out_dict = result.toGenericDict();
        for (const auto& entry : out_dict) {
          const auto& key = entry.key().toStringRef();
          if (columns.find(key) == columns.end()) {
            field_order.push_back(key);
          }
          columns[key].push_back(entry.value().toTensor());
        }
      }
    } else {
      // Generator: call builder repeatedly until None or limit
      for (long i = 0; i < generator_limit; i++) {
        c10::Dict<std::string, torch::Tensor> empty_dict;
        auto result = builder.forward({empty_dict});
        if (result.isNone()) break;  // stop

        auto out_dict = result.toGenericDict();
        for (const auto& entry : out_dict) {
          const auto& key = entry.key().toStringRef();
          if (columns.find(key) == columns.end()) {
            field_order.push_back(key);
          }
          columns[key].push_back(entry.value().toTensor());
        }
      }
    }

    // Stack per-record tensors into column tensors
    std::unordered_map<std::string, torch::Tensor> output_tensors;
    for (const auto& name : field_order) {
      const auto& col = columns[name];
      if (col.empty()) continue;
      output_tensors[name] = torch::stack(col);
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
