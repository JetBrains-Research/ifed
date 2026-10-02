#include "failure_detail.h"
#include "tokenizer.h"
#include "dataset_validation.h"
#include <stdexcept>

namespace {

void check_status(IfedTokenizerStatus status) {
  switch (status) {
    case IFED_TOKENIZER_OK: return;
    case IFED_TOKENIZER_INVALID_ARGUMENT:
      ifed_failure::fail("TOKENIZER_INPUT_INVALID", "TOKENIZER_INVALID_ARGUMENT: Invalid tokenizer call.");
    case IFED_TOKENIZER_INVALID_UTF8:
      throw std::runtime_error("TOKENIZER_INVALID_UTF8: Tokenizer input is not valid UTF-8.");
    case IFED_TOKENIZER_INVALID_CONFIG:
      ifed_failure::fail("TOKENIZER_CONFIG_INVALID", "TOKENIZER_CONFIG_INVALID: Tokenizer configuration is invalid.");
    case IFED_TOKENIZER_ENCODE_FAILED:
      ifed_failure::fail("TOKENIZER_ENCODING_FAILED", "TOKENIZER_ENCODE_FAILED: Tokenizer could not encode the input.");
    default:
      ifed_failure::fail("TOKENIZER_INTERNAL_ERROR", "TOKENIZER_INTERNAL_ERROR: Tokenizer encountered an internal error.");
  }
}

struct Encoding {
  IfedTokenizerEncoding value{};
  ~Encoding() { ifed_tokenizer_encoding_free(&value); }
  Encoding() = default;
  Encoding(const Encoding&) = delete;
  Encoding& operator=(const Encoding&) = delete;
};

}  // namespace

Tokenizer::Tokenizer(std::string blob, int64_t max_len)
    : blob_(std::move(blob)), max_len_(max_len) {
  IFED_CHECK(max_len_ > 0, "TOKENIZER_CONFIG_INVALID", "Tokenizer max_len must be positive");
  IFED_CHECK(max_len_ <= 65536, "TOKENIZER_CONFIG_INVALID", "Tokenizer max_len too large");
  IfedTokenizer* handle = nullptr;
  check_status(ifed_tokenizer_create(blob_.data(), blob_.size(), static_cast<size_t>(max_len_), &handle));
  h_.reset(handle);
}

int64_t Tokenizer::vocab_size() const {
  size_t s = 0;
  check_status(ifed_tokenizer_vocab_size(h_.get(), &s));
  return static_cast<int64_t>(s);
}

int64_t Tokenizer::token_to_id(std::string token) const {
  int64_t id = -1;
  check_status(ifed_tokenizer_token_to_id(h_.get(), token.data(), token.size(), &id));
  return id;
}

int64_t Tokenizer::pad_id() const {
  int64_t id = -1;
  check_status(ifed_tokenizer_pad_id(h_.get(), &id));
  return id;
}

std::tuple<torch::Tensor, torch::Tensor> Tokenizer::tokenize(
    std::vector<std::string> texts, bool add_special_tokens) const {
  return tokenize_with_nulls(std::move(texts), add_special_tokens, {});
}

std::tuple<torch::Tensor, torch::Tensor> Tokenizer::tokenize_with_nulls(
    std::vector<std::string> texts, bool add_special_tokens, const torch::Tensor& null_mask) const {
  const int64_t n = static_cast<int64_t>(texts.size());
  if (null_mask.defined()) ifed_data::check_mask(null_mask, n);
  const auto nulls = null_mask.defined() ? null_mask.contiguous() : torch::Tensor();
  const auto* missing = nulls.defined() ? nulls.data_ptr<bool>() : nullptr;
  const int64_t pad = pad_id();
  auto ids = torch::full({n, max_len_}, pad, torch::kLong);
  auto mask = torch::zeros({n, max_len_}, torch::kLong);
  auto ids_a = ids.accessor<int64_t, 2>();
  auto mask_a = mask.accessor<int64_t, 2>();
  for (int64_t i = 0; i < n; ++i) {
    if (missing && missing[i]) continue;
    Encoding encoded;
    check_status(ifed_tokenizer_encode(h_.get(), texts[i].data(), texts[i].size(),
                                      add_special_tokens, &encoded.value));
    const auto& r = encoded.value;
    IFED_CHECK(r.len == static_cast<size_t>(max_len_), "TOKENIZER_INTERNAL_ERROR", "Unexpected tokenizer output length");
    for (int64_t j = 0; j < max_len_; ++j) {
      ids_a[i][j] = r.ids[j];
      mask_a[i][j] = r.attention_mask[j];
    }
  }
  return std::make_tuple(ids, mask);
}
