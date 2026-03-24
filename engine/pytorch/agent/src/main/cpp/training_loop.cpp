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
    const bool has_custom_loss = model.find_method("compute_loss").has_value();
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
            ? model.run_method("compute_loss", batch.input, batch.target).toTensor()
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

extern "C" int pytorch_run_builder(
  const char* builder_path,
  const char* output_path,
  int field_count,
  const char** field_names,
  const char** field_dtypes,
  const int** field_shapes,
  const int* field_shape_dims,
  const void** field_data,
  const long* field_data_sizes
) {
  try {
    auto builder = torch::jit::load(builder_path);

    // Build input dict: Dict[str, Tensor]
    c10::Dict<std::string, torch::Tensor> input_dict;
    for (int i = 0; i < field_count; i++) {
      std::string dtype_str(field_dtypes[i]);
      torch::ScalarType dtype;
      if (dtype_str == "FLOAT32") dtype = torch::kFloat32;
      else if (dtype_str == "FLOAT64") dtype = torch::kFloat64;
      else if (dtype_str == "INT32") dtype = torch::kInt32;
      else if (dtype_str == "INT64") dtype = torch::kInt64;
      else throw std::runtime_error("Unsupported dtype in builder input: " + dtype_str);

      std::vector<int64_t> shape;
      for (int d = 0; d < field_shape_dims[i]; d++) {
        shape.push_back(field_shapes[i][d]);
      }

      auto tensor = torch::from_blob(
        const_cast<void*>(field_data[i]),
        shape,
        torch::TensorOptions().dtype(dtype)
      ).clone();

      input_dict.insert(std::string(field_names[i]), tensor);
    }

    // Call builder: forward(dict) -> dict
    auto result = builder.forward({input_dict});
    auto result_dict = result.toGenericDict();

    // Convert output to tensor map and save
    std::unordered_map<std::string, torch::Tensor> output_tensors;
    for (const auto& entry : result_dict) {
      output_tensors[entry.key().toStringRef()] = entry.value().toTensor();
    }

    save_safetensors(output_tensors, output_path);
    return 0;
  } catch (const std::exception& e) {
    last_error = e.what();
    return -1;
  }
}

extern "C" int pytorch_run_builder_from_file(
  const char* builder_path,
  const char* base_dataset_path,
  const char* output_path
) {
  try {
    auto builder = torch::jit::load(builder_path);

    // Build input dict from safetensors file (or empty if no base dataset)
    c10::Dict<std::string, torch::Tensor> input_dict;
    const std::string base_path(base_dataset_path);
    if (!base_path.empty()) {
      const auto tensors = load_safetensors(base_path);
      for (const auto& [name, tensor] : tensors) {
        input_dict.insert(name, tensor);
      }
    }

    // Call builder: forward(dict) -> dict
    auto result = builder.forward({input_dict});
    auto result_dict = result.toGenericDict();

    // Convert output to tensor map and save
    std::unordered_map<std::string, torch::Tensor> output_tensors;
    for (const auto& entry : result_dict) {
      output_tensors[entry.key().toStringRef()] = entry.value().toTensor();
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
