#include "training_loop.h"
#include "safetensors.h"
#include "config.h"
#include "dataset_reader.h"

#include <torch/script.h>
#include <torch/optim.h>
#include <string>
#include <memory>

namespace {
  using namespace ifed::pytorch;

  thread_local std::string last_error;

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
  const char* dataset_path,
  const char* output_state_path
) {
  try {
    auto model = torch::jit::load(model_path);
    model.train();
    const std::string input_path(input_state_path);
    if (!input_path.empty()) {
      const auto tensors = load_safetensors(input_path);
      for (const auto& param : model.named_parameters()) {
        const auto it = tensors.find(param.name);
        if (it != tensors.end()) {
          torch::NoGradGuard no_grad;
          param.value.data().copy_(it->second);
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
    const std::string ds_path(dataset_path);
    if (!ds_path.empty()) {
      const auto dataset = BinaryDataset::load(ds_path);
      if (config.datasets.empty()) {
        throw std::runtime_error("No datasets configured in config");
      }
      if (config.datasets.size() > 1) {
        throw std::runtime_error("Multiple datasets not yet supported, got " + std::to_string(config.datasets.size()));
      }

      const auto& [ds_name, ds_config] = *config.datasets.begin();
      std::vector<std::string> input_fields;
      torch::ScalarType input_dtype = torch::kFloat32;
      for (const auto& field : ds_config.input) {
        input_fields.push_back(field.name);
        auto dtype = to_scalar_type(field.dtype);
        if (input_fields.size() == 1) {
          input_dtype = dtype;
        } else if (dtype != input_dtype) {
          throw std::runtime_error("Mixed input dtypes: " + field.name + " has different dtype than previous fields");
        }
      }
      std::string target_field;
      torch::ScalarType target_dtype = torch::kInt64;
      if (ds_config.has_target) {
        target_field = ds_config.target.name;
        target_dtype = to_scalar_type(ds_config.target.dtype);
      }

      const auto batches = dataset.batches(input_fields, input_dtype, target_field, target_dtype, config.batch_size);
      for (int epoch = 0; epoch < config.local_epochs; epoch++) {
        for (auto& batch : batches) {
          optimizer->zero_grad();
          const auto loss = has_custom_loss
            ? model.run_method("loss", batch.input, batch.target).toTensor()
            : loss_fn(model.forward({batch.input}).toTensor(), batch.target);
          loss.backward();
          optimizer->step();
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
  long generator_limit
) {
  try {
    auto builder = torch::jit::load(builder_path);

    // Accumulate output tensors per field: name -> list of per-record tensors
    std::unordered_map<std::string, std::vector<torch::Tensor>> columns;
    std::vector<std::string> field_order;

    const std::string base_path(base_dataset_path);
    if (!base_path.empty()) {
      // Transformer: iterate base dataset records, call builder per record
      const auto tensors = load_safetensors(base_path);
      if (tensors.empty()) {
        save_safetensors({}, output_path);
        return 0;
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
