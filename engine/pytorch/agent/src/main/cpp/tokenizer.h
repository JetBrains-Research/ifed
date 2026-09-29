#pragma once

#include <torch/torch.h>
#include <torch/custom_class.h>
#include "ifed_tokenizers.h"
#include <memory>
#include <string>
#include <tuple>
#include <vector>

// HF tokenizer.json bound to the Rust C FFI; blob baked into model.pt via def_pickle.
class Tokenizer : public torch::CustomClassHolder {
public:
  Tokenizer(std::string blob, int64_t max_len);

  int64_t vocab_size() const;
  int64_t token_to_id(std::string token) const;
  int64_t pad_id() const;

  // [N, max_len] int64 ids (pad-filled) + [N, max_len] int64 mask (1=real, 0=pad).
  std::tuple<torch::Tensor, torch::Tensor> tokenize(
      std::vector<std::string> texts, bool add_special_tokens) const;

  std::tuple<torch::Tensor, torch::Tensor> tokenize_with_nulls(
      std::vector<std::string> texts, bool add_special_tokens, const torch::Tensor& null_mask) const;

  const std::string& blob() const { return blob_; }
  int64_t max_len() const { return max_len_; }

private:
  std::string blob_;
  int64_t max_len_;
  std::unique_ptr<IfedTokenizer, decltype(&ifed_tokenizer_free)> h_{nullptr, ifed_tokenizer_free};
};
