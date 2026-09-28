#include "failure_detail.h"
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
  thread_local std::string gpu_device_cache;
  thread_local std::string gpu_device_name_cache;

  const bool _stdout_unitbuf_init = []{
    std::cout.setf(std::ios::unitbuf);
    return true;
  }();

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

    for (int64_t batch_start = start; batch_start < end; batch_start += batch_size) {
      const int64_t batch_end = std::min(batch_start + batch_size, end);
      const auto indices = torch::arange(batch_start, batch_end, torch::kLong);
      auto batch = build_batch_dict(source_output, indices, dev);
      const auto output = model.forward({batch}).toTensor();
      (void)model.get_method("evaluate")({output, batch, ctx});
    }
  }

  void run_train(
      torch::jit::Module& model,
      const DictTensor& source_output,
      int64_t num_records,
      const FederateConfig& config,
      std::vector<torch::Tensor>& params,
      torch::optim::Optimizer* optimizer,
      bool evaluate_present,
      torch::Device dev
  ) {
    int64_t train_records = num_records;
    int64_t test_start = num_records;
    const bool has_eval = config.evaluate_stage > 0 && evaluate_present;
    if (has_eval && config.dataset_frac > 0.0) {
      train_records = std::max(int64_t(1),
          static_cast<int64_t>(num_records * (1.0 - config.dataset_frac)));
      test_start = train_records;
    }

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

      // stdout progress (forwarded by the agent log pipeline) so a stalled epoch is diagnosable
      const auto epoch_start = std::chrono::steady_clock::now();
      auto last_heartbeat = epoch_start;
      int64_t batches = 0;

      ifed_failure::report_stage("TRAINING");
      for (int64_t batch_start = 0; batch_start < train_records;
           batch_start += config.batch_size) {
        const int64_t batch_end = std::min(
            batch_start + static_cast<int64_t>(config.batch_size), train_records);
        torch::Tensor indices;
        if (config.shuffle) {
          indices = perm.slice(0, batch_start, batch_end);
        } else {
          indices = torch::arange(batch_start, batch_end, torch::kLong);
        }

        if (optimizer) {
          optimizer->zero_grad();
        }

        auto batch = build_batch_dict(source_output, indices, dev);
        const auto output = model.forward({batch}).toTensor();

        const auto loss = model.get_method("loss")({output, batch}).toTensor();
        loss.backward();

        if (optimizer) {
          optimizer->step();
        }

        batches++;
        const auto now = std::chrono::steady_clock::now();
        if (std::chrono::duration_cast<std::chrono::seconds>(now - last_heartbeat).count() >= 10) {
          last_heartbeat = now;
          std::cout << "[ifed] train epoch " << epoch << "/" << config.local_epochs
                    << " batch " << batch_start << "/" << train_records << std::endl;
        }
      }

      const auto epoch_ms = std::chrono::duration_cast<std::chrono::milliseconds>(
          std::chrono::steady_clock::now() - epoch_start).count();
      std::cout << "[ifed] train epoch " << epoch << "/" << config.local_epochs
                << " done: " << batches << " batches, " << train_records
                << " records, " << epoch_ms << " ms" << std::endl;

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

  void validate_source_row_counts(const DictTensor& source_output) {
    const int64_t num_records = source_output.begin()->value().size(0);
    bool consistent = true;
    for (const auto& entry : source_output) {
      if (entry.value().size(0) != num_records) { consistent = false; break; }
    }
    if (consistent) return;
    std::vector<std::string> names;
    for (const auto& entry : source_output) names.push_back(entry.key());
    std::sort(names.begin(), names.end());
    for (const auto& name : names) ifed_failure::source_tensor(name, source_output.at(name));
    ifed_failure::fail("SOURCE_ROW_COUNT_MISMATCH", "Source outputs have inconsistent row counts.");
  }

  void validate_model_methods(const torch::jit::Module& model) {
    if (!model.find_method("forward").has_value()) {
      ifed_failure::fail("MODEL_CONTRACT_INVALID", "Model must define forward() and loss() methods.");
    }
    if (!model.find_method("loss").has_value()) {
      ifed_failure::fail("MODEL_CONTRACT_INVALID", "Model must define forward() and loss() methods.");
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
  last_error.clear();
  ifed_failure::reason = "UNKNOWN";
  ifed_failure::report_stage("MODEL_LOADING");
  try {
    ifed_failure::reset_context(config_path);
    // Flush subnormal floats to zero: once weights drift into the subnormal range, CPU FP math
    // runs ~10-100x slower, which can push a single iteration's training past the worker deadline.
    // (No-op on non-x86; returns false there.)
    at::globalContext().setFlushDenormal(true);
    const torch::Device dev(device_str);
    auto model = torch::jit::load(model_path);
    model.to(dev);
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
    // source() returns tensors only; free the (possibly large) string buffers
    // before the training loop, which never touches strings.
    for (auto& entry : datasets) entry.second.clear_strings();

    if (config.flow_kind != FlowKind::COLLECT) {
      if (source_output.size() == 0) {
        throw std::runtime_error("source() returned an empty Dict[str, Tensor]");
      }
      validate_source_row_counts(source_output);
      validate_model_methods(model);
      const bool evaluate_present = model.find_method("evaluate").has_value();

      std::vector<torch::Tensor> params;
      for (const auto& p : model.parameters()) {
        if (p.requires_grad()) params.push_back(p);
      }

      std::unique_ptr<torch::optim::Optimizer> optimizer;
      if (config.flow_kind == FlowKind::TRAIN && config.optimizer_present) {
        optimizer = create_optimizer(config.optimizer, params);
      }

      const int64_t num_records = source_output.begin()->value().size(0);
      if (config.batch_size <= 0) config.batch_size = num_records;

      switch (config.flow_kind) {
        case FlowKind::EVALUATE: {
          if (!evaluate_present) {
            throw std::runtime_error(
                "Flow.Evaluate requires the model to define an evaluate() method");
          }
          ifed_failure::report_stage("EVALUATION");
          eval_pass(model, source_output,
                    0, num_records, config.batch_size, dev,
                    EVAL_STAGE_NO_STAGE);
          break;
        }
        case FlowKind::TRAIN: {
          ifed_failure::report_stage("TRAINING");
          run_train(model, source_output, num_records, config,
                    params, optimizer.get(), evaluate_present, dev);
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
    last_error = e.what();
    return -1;
  }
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
