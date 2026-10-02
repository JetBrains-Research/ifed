#include "failure_detail.h"
#include <nlohmann/json.hpp>
#include "training_loop.h"
#include "safetensors.h"
#include "config.h"
#include "dataset_reader.h"
#include "dataset_class.h"
#include "param_transfer.h"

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
#include <chrono>
#include <vector>
#include <unordered_map>


namespace {
  using namespace ifed::pytorch;

  thread_local std::string last_error;
  thread_local nlohmann::json training_warnings = nlohmann::json::array();
  thread_local std::string warnings_json;

  void precision_warning(const char* kind, const std::string& name) {
    nlohmann::json field = nullptr;
    if (ifed_failure::public_field(kind, name)) field = {{"kind", kind}, {"dataset", nullptr}, {"name", name}};
    const nlohmann::json warning = {{"reason", "MPS_PRECISION_REDUCED"}, {"stage", ifed_failure::stage}, {"field", field}};
    for (const auto& existing : training_warnings) if (existing == warning) return;
    if (training_warnings.size() >= 64) return;
    if (training_warnings.size() == 63) {
      training_warnings.push_back({{"reason", "DIAGNOSTICS_TRUNCATED"}, {"stage", "UNKNOWN"}, {"field", nullptr}});
      return;
    }
    training_warnings.push_back(warning);
  }

  void prepare_mps(torch::jit::Module& model, c10::Dict<std::string, torch::Tensor>& output) {
    for (auto parameter : model.named_parameters()) {
      if (parameter.value.scalar_type() != at::kDouble) continue;
      precision_warning("MODEL_PARAMETER", parameter.name);
      parameter.value.set_data(parameter.value.to(at::kFloat));
    }
    for (auto buffer : model.named_buffers()) {
      if (buffer.value.scalar_type() != at::kDouble) continue;
      precision_warning("MODEL_BUFFER", buffer.name);
      buffer.value.set_data(buffer.value.to(at::kFloat));
    }
    for (const auto& entry : output) {
      if (entry.value().scalar_type() != at::kDouble) continue;
      precision_warning("SOURCE_OUTPUT", entry.key());
      entry.setValue(entry.value().to(at::kFloat));
    }
  }
  thread_local std::string gpu_device_cache;
  thread_local std::string gpu_device_name_cache;

  constexpr int64_t EVAL_STAGE_NO_STAGE = 0;
  constexpr int64_t EVAL_STAGE_BEFORE_TRAIN = 1;
  constexpr int64_t EVAL_STAGE_AFTER_EPOCH = 2;
  constexpr int64_t EVAL_STAGE_AFTER_TRAIN = 4;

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

  std::unique_ptr<torch::optim::Optimizer> create_optimizer(
      const OptimizerConfig& opt, std::vector<torch::Tensor> params
  ) {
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

  void load_agent_state(torch::jit::Module& model, const std::string& path) {
    auto state = read_state_from_server(path);

    auto tuple = state.toTuple();
    if (!tuple) {
      throw std::runtime_error("input state must be a NamedTuple");
    }

    const auto& load_schema = model.get_method("load").function().getSchema();
    auto expected_type = load_schema.arguments()[1].type();
    auto tuple_type = expected_type->expect<c10::TupleType>();
    state = c10::ivalue::Tuple::createNamed(
        std::move(*tuple).elements(), std::move(tuple_type));

    model.run_method("load", state);
  }

  std::unordered_map<std::string, BinaryDataset> load_datasets(
      const std::string& ds_dir, const std::vector<std::string>& dataset_names
  ) {
    std::unordered_map<std::string, BinaryDataset> result;
    for (const auto& ds_name : dataset_names) {
      const auto ds_path = (std::filesystem::path(ds_dir) / (ds_name + ".safetensors")).string();
      result.emplace(ds_name, BinaryDataset::load(ds_path));
    }
    return result;
  }

  DictTensor run_source(
      torch::jit::Module& model,
      const std::unordered_map<std::string, BinaryDataset>& datasets,
      const std::vector<std::string>& dataset_names
  ) {
    torch::NoGradGuard no_grad;
    model.eval();
    auto train_guard = make_scope_guard([&] { model.train(); });

    std::vector<torch::jit::IValue> source_args;
    source_args.reserve(dataset_names.size());
    for (const auto& ds_name : dataset_names) {
      const auto& ds = datasets.at(ds_name);
      c10::Dict<std::string, torch::Tensor> tensor_dict;
      for (const auto& [name, tensor] : ds.tensor_fields()) {
        tensor_dict.insert(name, tensor.contiguous());
      }
      c10::Dict<std::string, c10::intrusive_ptr<StringColumn>> string_dict;
      for (const auto& [name, col] : ds.string_fields()) {
        string_dict.insert(name, col);
      }
      c10::Dict<std::string, torch::Tensor> null_dict;
      for (const auto& [name, mask] : ds.null_masks()) {
        null_dict.insert(name, mask);
      }
      c10::List<std::string> cat_list;
      for (const auto& name : ds.categorical_columns()) {
        cat_list.push_back(name);
      }
      auto dataset_obj = DatasetClass::create(
          std::move(tensor_dict), std::move(string_dict), std::move(null_dict), std::move(cat_list));
      source_args.emplace_back(dataset_obj);
    }

    if (!model.find_method("source_entry").has_value()) {
      ifed_failure::fail("MODEL_CONTRACT_INVALID", "Model is missing a required execution method.");
    }
    auto result = model.get_method("source_entry")(source_args);
    if (!result.isGenericDict()) {
      throw std::runtime_error("source() must return a Dict[str, Tensor]");
    }

    auto output = c10::impl::toTypedDict<std::string, torch::Tensor>(result.toGenericDict());
    return output;
  }

  void eval_pass(
      torch::jit::Module& model,
      const DictTensor& source_output,
      int64_t start, int64_t end, int64_t batch_size,
      torch::Device dev, int64_t stage, int64_t epoch = -1
  ) {
    ifed_failure::report_stage("EVALUATION");
    torch::NoGradGuard no_grad;
    const bool was_training = model.is_training();
    model.eval();
    auto eval_guard = make_scope_guard([&] {
      if (was_training) model.train();
    });

    // evaluate() receives a single EvalContext(stage, epoch) NamedTuple; build
    // it from the method schema so the tuple type matches the scripted param.
    const auto& eval_schema = model.get_method("evaluate").function().getSchema();
    auto ctx_type = eval_schema.arguments().back().type()->expect<c10::TupleType>();
    std::vector<c10::IValue> ctx_elems{c10::IValue(stage), c10::IValue(epoch)};
    // Derived flags, in EvalContext field order; scripted code cannot read enums.
    for (int64_t flag : {EVAL_STAGE_BEFORE_TRAIN, EVAL_STAGE_AFTER_EPOCH, EVAL_STAGE_AFTER_TRAIN}) {
      ctx_elems.emplace_back(c10::IValue((stage & flag) != 0));
    }
    ctx_elems.resize(ctx_type->elements().size(), c10::IValue(false));
    auto ctx = c10::ivalue::Tuple::createNamed(std::move(ctx_elems), ctx_type);

    for (int64_t batch_start = start; batch_start < end;) {
      const int64_t batch_end = batch_start + std::min(batch_size, end - batch_start);
      auto batch = build_batch_dict(source_output, batch_start, batch_end, dev);
      const auto output = model.forward({batch}).toTensor();
      (void)model.get_method("evaluate")({output, batch, ctx});
      batch_start = batch_end;
    }
  }

  void run_train(
      torch::jit::Module& model,
      const DictTensor& source_output,
      int64_t num_records, int64_t train_records,
      const FederateConfig& config,
      std::vector<torch::Tensor>& params,
      torch::optim::Optimizer* optimizer,
      bool evaluate_present,
      bool progress,
      torch::Device dev
  ) {
    const int64_t test_start = train_records;
    const bool has_eval = config.evaluate_stage > 0 && evaluate_present;

    if (has_eval && (config.evaluate_stage & EVAL_STAGE_BEFORE_TRAIN)) {
      eval_pass(model, source_output,
                test_start, num_records, config.batch_size, dev,
                EVAL_STAGE_BEFORE_TRAIN);
    }

    auto zero_grads = [&] {
      for (auto& p : params) {
        if (p.grad().defined()) p.mutable_grad().zero_();
      }
    };

    if (!optimizer) zero_grads();

    for (int epoch = 0; epoch < config.local_epochs; epoch++) {
      torch::Tensor perm;
      if (config.shuffle) {
        perm = torch::randperm(train_records, torch::kLong);
      }

      // Agent logs retain progress so a stalled epoch is diagnosable.
      const auto epoch_start = std::chrono::steady_clock::now();
      auto last_heartbeat = epoch_start;
      int64_t batches = 0;

      ifed_failure::report_stage("TRAINING");
      for (int64_t batch_start = 0; batch_start < train_records;) {
        const int64_t batch_end = batch_start + std::min(config.batch_size, train_records - batch_start);
        if (optimizer) {
          optimizer->zero_grad();
        }

        auto batch = config.shuffle
            ? build_batch_dict(source_output, perm.slice(0, batch_start, batch_end), dev)
            : build_batch_dict(source_output, batch_start, batch_end, dev);
        const auto output = model.forward({batch}).toTensor();

        const auto loss = model.get_method("loss")({output, batch}).toTensor();
        loss.backward();

        if (optimizer) {
          optimizer->step();
        }

        batches++;
        const auto now = std::chrono::steady_clock::now();
        if (progress && std::chrono::duration_cast<std::chrono::seconds>(now - last_heartbeat).count() >= 10) {
          last_heartbeat = now;
          std::cout << "[ifed] train epoch " << epoch << "/" << config.local_epochs
                    << " batch " << batch_start << "/" << train_records << std::endl;
        }
        batch_start = batch_end;
      }

      if (progress) {
        const auto epoch_ms = std::chrono::duration_cast<std::chrono::milliseconds>(
            std::chrono::steady_clock::now() - epoch_start).count();
        std::cout << "[ifed] train epoch " << epoch << "/" << config.local_epochs
                  << " done: " << batches << " batches, " << train_records
                  << " records, " << epoch_ms << " ms" << std::endl;
      }

      if (has_eval && (config.evaluate_stage & EVAL_STAGE_AFTER_EPOCH)) {
        eval_pass(model, source_output,
                  test_start, num_records, config.batch_size, dev,
                  EVAL_STAGE_AFTER_EPOCH, epoch);
      }
    }

    if (optimizer) zero_grads();

    if (has_eval && (config.evaluate_stage & EVAL_STAGE_AFTER_TRAIN)) {
      eval_pass(model, source_output,
                test_start, num_records, config.batch_size, dev,
                EVAL_STAGE_AFTER_TRAIN);
    }
  }

  [[noreturn]] void source_failure(const DictTensor& output, const char* reason, const char* message) {
    std::vector<std::string> names;
    for (const auto& entry : output) names.push_back(entry.key());
    std::sort(names.begin(), names.end());
    for (const auto& name : names) ifed_failure::source_tensor(name, output.at(name));
    ifed_failure::fail(reason, message);
  }

  int64_t validate_source(const DictTensor& output) {
    if (output.empty()) source_failure(output, "SOURCE_EMPTY", "Source output has no records.");
    for (const auto& entry : output) {
      if (!entry.value().defined() || entry.value().dim() < 1) {
        source_failure(output, "SOURCE_RANK_INVALID", "A source output tensor has no row dimension.");
      }
    }
    const int64_t rows = output.begin()->value().size(0);
    for (const auto& entry : output) {
      if (entry.value().size(0) != rows) {
        source_failure(output, "SOURCE_ROW_COUNT_MISMATCH", "Source outputs have inconsistent row counts.");
      }
    }
    if (rows == 0) source_failure(output, "SOURCE_EMPTY", "Source output has no records.");
    return rows;
  }

  int64_t training_rows(const DictTensor& output, int64_t rows, const FederateConfig& config) {
    if (config.flow_kind != FlowKind::TRAIN || config.evaluate_stage == 0) return rows;
    const auto split = static_cast<double>(rows) * (1.0 - config.dataset_frac);
    if (rows < 2 || split >= static_cast<double>(rows)) {
      source_failure(output, "INSUFFICIENT_ROWS_FOR_HOLDOUT",
                     "Source output cannot form nonempty training and holdout partitions.");
    }
    return std::max(int64_t(1), static_cast<int64_t>(split));
  }

  void validate_model_methods(const torch::jit::Module& model, FlowKind flow_kind) {
    if (!model.find_method("forward").has_value()) {
      ifed_failure::fail("MODEL_CONTRACT_INVALID", "Model must define a forward() method.");
    }
    if (flow_kind == FlowKind::TRAIN && !model.find_method("loss").has_value()) {
      ifed_failure::fail("MODEL_CONTRACT_INVALID", "Training requires a loss() method.");
    }
  }

  bool mps_dtype(at::ScalarType type) {
    switch (type) {
      case at::kDouble: return true; // Converted to float32 before MPS transfer.
      case at::kHalf: case at::kBFloat16: case at::kFloat: case at::kComplexFloat:
      case at::kChar: case at::kShort: case at::kInt: case at::kLong: case at::kByte: case at::kBool:
        return true;
      default: return false;
    }
  }

  bool mps_compatible(const torch::jit::Module& model, const DictTensor& output, bool describe) {
    bool compatible = true;
    for (const auto& parameter : model.named_parameters()) {
      if (mps_dtype(parameter.value.scalar_type())) continue;
      compatible = false;
      if (describe) ifed_failure::model_tensor("MODEL_PARAMETER", parameter.name, parameter.value);
    }
    for (const auto& buffer : model.named_buffers()) {
      if (mps_dtype(buffer.value.scalar_type())) continue;
      compatible = false;
      if (describe) ifed_failure::model_tensor("MODEL_BUFFER", buffer.name, buffer.value);
    }
    for (const auto& entry : output) {
      if (mps_dtype(entry.value().scalar_type())) continue;
      compatible = false;
      if (describe) ifed_failure::source_tensor(entry.key(), entry.value());
    }
    return compatible;
  }

  bool mps_double_error(const std::string& message) {
    return message.find("Cannot convert a MPS Tensor to float64 dtype as the MPS framework doesn't support float64.") != std::string::npos;
  }
}

static int train_once(
  const char* model_path,
  const char* config_path,
  const char* input_state_path,
  const char* dataset_dir,
  const char* output_state_path,
  const char* device_str,
  int progress,
  bool allow_cpu_fallback
) {
  training_warnings.clear();
  last_error.clear();
  ifed_failure::reason = "UNKNOWN";
  ifed_failure::report_stage("MODEL_LOADING");
  try {
    ifed_failure::reset_context(config_path);
    // Flush subnormal floats to zero: once weights drift into the subnormal range, CPU FP math
    // runs ~10-100x slower, which can push a single iteration's training past the worker deadline.
    // (No-op on non-x86; returns false there.)
    at::globalContext().setFlushDenormal(true);
    torch::Device dev(device_str);
    auto model = torch::jit::load(model_path, torch::kCPU);
    model.train();

    if (std::string(input_state_path).empty()) {
      throw std::runtime_error("input_state_path must not be empty");
    }

    auto config = load_config(config_path);
    // Config comes first so the guard below knows whether dump_params sends gradients.
    const bool dump_grads =
        config.flow_kind == FlowKind::TRAIN && !config.optimizer_present;
    ifed::CurrentModel published(model, dump_grads);

    ifed_failure::report_stage("STATE_LOADING");
    load_agent_state(model, input_state_path);

    if (std::string(dataset_dir).empty()) {
      throw std::runtime_error("dataset_dir must not be empty");
    }
    // Empty dataset_names is valid: a generator source() takes no Dataset
    // arguments and synthesizes the training dict itself.
    ifed_failure::report_stage("DATASET_LOADING");
    auto datasets = load_datasets(dataset_dir, config.dataset_names);
    ifed_failure::report_stage("SOURCE_PREPARATION");
    auto source_output = run_source(model, datasets, config.dataset_names);
    // Source outputs and model-held tensors retain shared storage independently.
    datasets.clear();

    if (config.flow_kind != FlowKind::COLLECT) {
      const int64_t num_records = validate_source(source_output);
      const int64_t train_records = training_rows(source_output, num_records, config);
      if (config.batch_size == -1) config.batch_size = num_records;
      validate_model_methods(model, config.flow_kind);
      const bool evaluate_present = model.find_method("evaluate").has_value();
      IFED_CHECK(evaluate_present || (config.flow_kind != FlowKind::EVALUATE && config.evaluate_stage == 0),
                 "MODEL_CONTRACT_INVALID", "Requested evaluation requires an evaluate() method.");

      ifed_failure::report_stage(config.flow_kind == FlowKind::EVALUATE ? "EVALUATION" : "TRAINING");
      if (dev.is_mps() && !mps_compatible(model, source_output, !allow_cpu_fallback)) {
        IFED_CHECK(allow_cpu_fallback, "MPS_DTYPE_UNSUPPORTED", "A tensor dtype is unsupported on MPS.");
        dev = torch::Device(torch::kCPU);
        if (progress) std::clog << "[ifed] MPS dtype is unsupported; executing on CPU\n";
      }
      if (dev.is_mps()) prepare_mps(model, source_output);
      model.to(dev);
      std::vector<torch::Tensor> params;
      for (const auto& p : ifed::trainable_parameters(model)) {
        params.push_back(p.value);
      }

      std::unique_ptr<torch::optim::Optimizer> optimizer;
      if (config.flow_kind == FlowKind::TRAIN && config.optimizer_present) {
        optimizer = create_optimizer(config.optimizer, params);
      }

      switch (config.flow_kind) {
        case FlowKind::EVALUATE: {
          eval_pass(model, source_output,
                    0, num_records, config.batch_size, dev,
                    EVAL_STAGE_NO_STAGE);
          break;
        }
        case FlowKind::TRAIN: {
          run_train(model, source_output, num_records, train_records, config,
                    params, optimizer.get(), evaluate_present, progress != 0, dev);
          break;
        }
        default:
          throw std::runtime_error(
              "Unknown FlowKind enum value: " +
              std::to_string(static_cast<int>(config.flow_kind)));
      }
    }

    ifed_failure::report_stage("OUTPUT_SERIALIZATION");
    const auto dumped = model.run_method("dump");
    write_state_for_server(dumped, output_state_path);
    return 0;
  } catch (const c10::OutOfMemoryError&) {
    ifed_failure::reason = "ALLOCATION_FAILED";
    last_error.clear();
    return -1;
  } catch (const std::bad_alloc&) {
    ifed_failure::reason = "ALLOCATION_FAILED";
    last_error.clear();
    return -1;
  } catch (const std::exception& e) {
    const std::string stage(ifed_failure::stage);
    if (std::string(device_str) == "mps" && (stage == "TRAINING" || stage == "EVALUATION") && mps_double_error(e.what())) {
      ifed_failure::reason = "MPS_DTYPE_UNSUPPORTED";
      last_error.clear();
      return -1;
    }
    last_error = e.what();
    return -1;
  }
}

extern "C" int pytorch_train(
    const char* model_path, const char* config_path, const char* input_state_path,
    const char* dataset_dir, const char* output_state_path, const char* device,
    int progress, int allow_cpu_fallback) {
  const int result = train_once(model_path, config_path, input_state_path, dataset_dir,
                               output_state_path, device, progress, allow_cpu_fallback != 0);
  if (result != 0 && allow_cpu_fallback && std::string(device) == "mps" &&
      std::string(ifed_failure::reason) == "MPS_DTYPE_UNSUPPORTED") {
    if (progress) std::clog << "[ifed] MPS dtype is unsupported; restarting on CPU\n";
    return train_once(model_path, config_path, input_state_path, dataset_dir,
                      output_state_path, "cpu", progress, false);
  }
  return result;
}

extern "C" const char* get_last_training_warnings() {
  try {
    warnings_json = training_warnings.dump();
    return warnings_json.c_str();
  } catch (...) { return "[]"; }
}

extern "C" const char* get_last_training_error() {
  return last_error.empty() ? "Native execution failed." : last_error.c_str();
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

extern "C" const char* get_last_training_reason() { return ifed_failure::reason; }
extern "C" const char* get_last_training_stage() { return ifed_failure::stage; }
extern "C" void pytorch_set_stage_observer(void (*observer)(const char*, void*), void* context) {
  ifed_failure::observer = observer;
  ifed_failure::observer_context = context;
}

extern "C" const char* get_last_training_context() { return ifed_failure::context_json(); }
