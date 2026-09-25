#pragma once

#include "string_column.h"
#include "typed_columns.h"
#include <torch/torch.h>
#include <torch/custom_class.h>
#include <memory>
#include <string>
#include <unordered_map>
#include <unordered_set>

using DictTensor = c10::Dict<std::string, torch::Tensor>;

struct DatasetStorage {
  std::unordered_map<std::string, torch::Tensor> tensors;
  std::unordered_map<std::string, c10::intrusive_ptr<StringColumn>> strings;
  std::unordered_map<std::string, torch::Tensor> null_masks;
  std::unordered_set<std::string> categoricals;
};

class DatasetClass : public torch::CustomClassHolder {
public:
  static c10::intrusive_ptr<DatasetClass> create(
      c10::Dict<std::string, torch::Tensor> tensors,
      c10::Dict<std::string, c10::intrusive_ptr<StringColumn>> strings,
      c10::Dict<std::string, torch::Tensor> null_masks = c10::Dict<std::string, torch::Tensor>(),
      c10::List<std::string> categorical_columns = c10::List<std::string>());

  c10::intrusive_ptr<FloatColumn> float_col_fn(const std::string& key) const;
  c10::intrusive_ptr<IntegerColumn> int_col_fn(const std::string& key) const;
  c10::intrusive_ptr<BooleanColumn> bool_col_fn(const std::string& key) const;
  c10::intrusive_ptr<CategoricalColumn> cat_col_fn(const std::string& key) const;
  c10::intrusive_ptr<StringColumn> string_col(const std::string& key) const;
  c10::intrusive_ptr<StringColumns> strings_fn() const;
  DictTensor values() const;
  c10::intrusive_ptr<DatasetClass> filter(torch::Tensor mask) const;
  c10::intrusive_ptr<DatasetClass> select(c10::List<std::string> columns) const;
  c10::intrusive_ptr<DatasetClass> join(
      c10::intrusive_ptr<DatasetClass> other,
      const std::string& on,
      const std::string& how) const;
  c10::intrusive_ptr<DatasetClass> join_on(
      c10::intrusive_ptr<DatasetClass> other,
      const std::string& left_on,
      const std::string& right_on,
      const std::string& how) const;
  int64_t len() const;

  c10::intrusive_ptr<FloatColumns> floats_fn() const;
  c10::intrusive_ptr<IntegerColumns> integers_fn() const;
  c10::intrusive_ptr<CategoricalColumns> categoricals_fn() const;
  c10::intrusive_ptr<BooleanColumns> booleans_fn() const;

  std::string __str__() const;
  void show() const;

  const std::shared_ptr<DatasetStorage>& storage() const { return storage_; }

private:
  void validate() const;
  std::shared_ptr<DatasetStorage> storage_;
};
