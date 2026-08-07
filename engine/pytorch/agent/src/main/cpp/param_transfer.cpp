#include "param_transfer.h"

#include <optional>
#include <stdexcept>
#include <string>

#include <torch/library.h>

namespace {

// thread_local like last_error in training_loop.cpp: several JVM threads call in.
thread_local torch::jit::Module* g_model = nullptr;
thread_local bool g_dump_grads = false;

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
  for (const auto& p : current_model("dump_params").named_parameters()) {
    if (!p.value.requires_grad()) continue;  // frozen params stay local
    const torch::Tensor& source = g_dump_grads ? p.value.grad() : p.value;
    if (!source.defined()) {
      throw std::runtime_error("no gradient for parameter '" + p.name + "'");
    }
    out.insert(p.name, source.detach().clone());
  }
  return out;
}

void load_params(const std::optional<c10::Dict<std::string, torch::Tensor>>& maybe) {
  if (!maybe.has_value()) return;  // absent params leave the local weights untouched
  const auto& params = *maybe;
  torch::NoGradGuard guard;
  for (const auto& p : current_model("load_params").named_parameters()) {
    if (!p.value.requires_grad()) continue;
    auto entry = params.find(p.name);
    if (entry == params.end()) {
      throw std::runtime_error("state carries no parameter '" + p.name + "'");
    }
    p.value.copy_(entry->value());
  }
}

}  // namespace

namespace ifed {

CurrentModel::CurrentModel(torch::jit::Module& model, bool dump_grads) {
  g_model = &model;
  g_dump_grads = dump_grads;
}

CurrentModel::~CurrentModel() {
  g_model = nullptr;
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
