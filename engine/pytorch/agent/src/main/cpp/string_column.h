#pragma once

#include <torch/torch.h>
#include <torch/custom_class.h>
#include <optional>
#include <string>
#include <tuple>
#include <vector>

class Tokenizer;

class StringColumn : public torch::CustomClassHolder {
public:
  static c10::intrusive_ptr<StringColumn> from_raw(torch::Tensor offsets, torch::Tensor data);
  int64_t len() const;
  std::optional<std::string> get(int64_t index) const;
  torch::Tensor is_null() const;
  torch::Tensor null_mask() const;
  c10::intrusive_ptr<StringColumn> with_null_mask(torch::Tensor mask) const;
  torch::Tensor eq(const std::string& value) const;
  torch::Tensor contains(const std::string& substring) const;
  torch::Tensor starts_with(const std::string& prefix) const;
  torch::Tensor match(const std::string& pattern) const;
  c10::List<std::string> unique(int64_t min_count = 1) const;
  c10::intrusive_ptr<class IntegerColumn> hash() const;
  c10::intrusive_ptr<class CategoricalColumn> to_categorical(const std::vector<std::string>& vocab) const;
  std::tuple<torch::Tensor, torch::Tensor> tokenize(
      const c10::intrusive_ptr<Tokenizer>& tok, bool add_special_tokens) const;
  c10::intrusive_ptr<StringColumn> filter(torch::Tensor mask) const;
  // Row gather shares the byte buffer; only -1 denotes an unmatched join row.
  c10::intrusive_ptr<StringColumn> gather(const std::vector<int64_t>& idx) const;
  c10::intrusive_ptr<StringColumn> gather_with_fallback(
      const std::vector<int64_t>& idx, const StringColumn& fallback,
      const std::vector<int64_t>& fallback_idx) const;
  std::string __str__() const;
  void show() const;

private:
  // View layout: row i is data_[starts_[i] : starts_[i] + lengths_[i]].
  static c10::intrusive_ptr<StringColumn> make_view(
      torch::Tensor starts, torch::Tensor lengths, torch::Tensor data, torch::Tensor null_mask = {});
  bool null_at(int64_t index) const;
  std::string value_at(int64_t index) const;

  torch::Tensor starts_;   // int64 [n]
  torch::Tensor lengths_;  // int64 [n]
  torch::Tensor data_;     // uint8, shared across views
  torch::Tensor null_mask_;  // bool [n], undefined for non-nullable columns
  int64_t data_extent_ = 0;
};
