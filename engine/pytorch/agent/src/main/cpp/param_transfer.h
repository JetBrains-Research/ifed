#pragma once

#include <torch/script.h>
#include <vector>

namespace ifed {

std::vector<torch::jit::NameTensor> trainable_parameters(const torch::jit::Module& model);

// The ifed::load_params / ifed::dump_params ops take no module argument — TorchScript
// has no module type for a function parameter — so the caller publishes it here first.
class CurrentModel {
 public:
  CurrentModel(torch::jit::Module& model, bool dump_grads);
  ~CurrentModel();

  CurrentModel(const CurrentModel&) = delete;
  CurrentModel& operator=(const CurrentModel&) = delete;
};

}  // namespace ifed
