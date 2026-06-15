#pragma once

#include <torch/torch.h>
#include <torch/custom_class.h>
#include <string>
#include <vector>

class StringColumn : public torch::CustomClassHolder {
public:
  static c10::intrusive_ptr<StringColumn> from_raw(torch::Tensor offsets, torch::Tensor data);
  int64_t len() const;
  std::string get(int64_t index) const;
  torch::Tensor eq(const std::string& value) const;
  torch::Tensor contains(const std::string& substring) const;
  torch::Tensor starts_with(const std::string& prefix) const;
  torch::Tensor match(const std::string& pattern) const;
  c10::List<std::string> unique(int64_t min_count = 1) const;
  c10::intrusive_ptr<class IntegerColumn> hash() const;
  c10::intrusive_ptr<class CategoricalColumn> to_categorical(const std::vector<std::string>& vocab) const;
  c10::intrusive_ptr<StringColumn> filter(torch::Tensor mask) const;
  // Row gather; idx < 0 yields an empty string (used for unmatched join rows).
  c10::intrusive_ptr<StringColumn> gather(const std::vector<int64_t>& idx) const;
  std::string __str__() const;
  void show() const;

  const torch::Tensor& offsets() const { return offsets_; }
  const torch::Tensor& data() const { return data_; }

private:
  torch::Tensor offsets_;
  torch::Tensor data_;
};
