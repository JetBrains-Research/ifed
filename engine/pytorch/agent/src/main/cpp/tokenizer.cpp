#include "tokenizer.h"
#include <algorithm>
#include <nlohmann/json.hpp>

Tokenizer::Tokenizer(std::string blob, int64_t max_len)
    : blob_(std::move(blob)), max_len_(max_len), h_(nullptr) {
  TORCH_CHECK(max_len_ > 0, "Tokenizer max_len must be positive");
  TORCH_CHECK(max_len_ <= 65536, "Tokenizer max_len too large");
  // Validate JSON up front — the Rust FFI aborts (non-unwinding panic) on malformed input.
  TORCH_CHECK(nlohmann::json::accept(blob_), "invalid tokenizer.json (not valid JSON)");
  h_ = tokenizers_new_from_str(blob_.data(), blob_.size());
  TORCH_CHECK(h_ != nullptr, "failed to parse tokenizer.json");
}

Tokenizer::~Tokenizer() {
  if (h_) tokenizers_free(h_);
}

int64_t Tokenizer::vocab_size() const {
  size_t s = 0;
  tokenizers_get_vocab_size(h_, &s);
  return static_cast<int64_t>(s);
}

int64_t Tokenizer::token_to_id(std::string token) const {
  int32_t id = -1;
  tokenizers_token_to_id(h_, token.data(), token.size(), &id);
  return id;
}

int64_t Tokenizer::pad_id() const { return token_to_id("[PAD]"); }

std::tuple<torch::Tensor, torch::Tensor> Tokenizer::tokenize(
    std::vector<std::string> texts, bool add_special_tokens) const {
  const int64_t n = static_cast<int64_t>(texts.size());
  const int64_t pad = pad_id();
  TORCH_CHECK(pad >= 0, "tokenizer.json has no [PAD] token");
  auto ids = torch::full({n, max_len_}, pad, torch::kLong);
  auto mask = torch::zeros({n, max_len_}, torch::kLong);
  auto ids_a = ids.accessor<int64_t, 2>();
  auto mask_a = mask.accessor<int64_t, 2>();
  for (int64_t i = 0; i < n; ++i) {
    TokenizerEncodeResult r;
    tokenizers_encode(h_, texts[i].data(), texts[i].size(),
                      add_special_tokens ? 1 : 0, &r);
    const int64_t len = std::min<int64_t>(static_cast<int64_t>(r.len), max_len_);
    for (int64_t j = 0; j < len; ++j) {
      TORCH_CHECK(r.token_ids[j] >= 0, "token id out of range");
      ids_a[i][j] = r.token_ids[j];
      mask_a[i][j] = 1;
    }
    tokenizers_free_encode_results(&r, 1);
  }
  return std::make_tuple(ids, mask);
}
