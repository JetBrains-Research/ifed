#include "param_transfer.h"

#include <optional>
#include <stdexcept>
#include <string>
#include <unordered_set>
#include <unordered_map>

#include <torch/library.h>

namespace {

// thread_local like last_error in training_loop.cpp: several JVM threads call in.
thread_local torch::jit::Module* g_model = nullptr;
thread_local bool g_dump_grads = false;
thread_local std::unordered_map<std::string, at::ScalarType> g_parameter_types;

void collect_parameters(const torch::jit::Module& model, const std::string& prefix,
                        std::unordered_set<const c10::TensorImpl*>& seen,
                        std::vector<torch::jit::NameTensor>& parameters) {
  // Python named_parameters visits a module's own parameters before its children.
  for (const auto& p : model.named_parameters(false)) {
    if (p.value.requires_grad() && seen.insert(p.value.unsafeGetTensorImpl()).second) {
      parameters.push_back({prefix + p.name, p.value});
    }
  }
  for (const auto& child : model.named_children()) {
    collect_parameters(child.value, prefix + child.name + ".", seen, parameters);
  }
}

torch::jit::Module& current_model(const char* op) {
  if (g_model == nullptr) {
    throw std::runtime_error(
        std::string("ifed::") + op +
        " called outside a training run — no model is published for this thread");
  }
  return *g_model;
}

c10::Dict<std::string, torch::Tensor> dump_params() {
  c10::Dict<std::string, torch::Tensor> out;
  for (const auto& p : ifed::trainable_parameters(current_model("dump_params"))) {
    const torch::Tensor& source = g_dump_grads ? p.value.grad() : p.value;
    auto value = source.defined() ? source.detach().clone() : torch::zeros_like(p.value);
    const auto original = g_parameter_types.find(p.name);
    // Keep the wire schema stable when MPS computes at reduced precision.
    if (original != g_parameter_types.end() && value.scalar_type() != original->second) {
      value = value.cpu().to(original->second);
    }
    out.insert(p.name, value);
  }
  return out;
}

void load_params(const std::optional<c10::Dict<std::string, torch::Tensor>>& maybe) {
  if (!maybe.has_value()) return;  // absent params leave the local weights untouched
  const auto& params = *maybe;
  torch::NoGradGuard guard;
  for (const auto& p : ifed::trainable_parameters(current_model("load_params"))) {
    auto entry = params.find(p.name);
    if (entry == params.end()) {
      throw std::runtime_error("state carries no parameter '" + p.name + "'");
    }
    p.value.copy_(entry->value());
  }
}

}  // namespace

namespace ifed {

std::vector<torch::jit::NameTensor> trainable_parameters(const torch::jit::Module& model) {
  std::unordered_set<const c10::TensorImpl*> seen;
  std::vector<torch::jit::NameTensor> parameters;
  collect_parameters(model, "", seen, parameters);
  return parameters;
}

CurrentModel::CurrentModel(torch::jit::Module& model, bool dump_grads) {
  std::unordered_map<std::string, at::ScalarType> types;
  for (const auto& p : trainable_parameters(model)) types.emplace(p.name, p.value.scalar_type());
  g_parameter_types = std::move(types);
  g_model = &model;
  g_dump_grads = dump_grads;
}

CurrentModel::~CurrentModel() {
  g_model = nullptr;
  g_parameter_types.clear();
  g_dump_grads = false;
}

}  // namespace ifed

// CONSERVATIVE is load-bearing: with the default alias analysis TorchScript treats a
// void op as pure and deletes the call, so parameters would silently never load.
TORCH_LIBRARY_FRAGMENT(ifed, m) {
  m.def(
      torch::schema("ifed::dump_params() -> Dict(str, Tensor)",
                    c10::AliasAnalysisKind::CONSERVATIVE),
      dump_params);
  m.def(
      torch::schema("ifed::load_params(Dict(str, Tensor)? params) -> ()",
                    c10::AliasAnalysisKind::CONSERVATIVE),
      load_params);
}
