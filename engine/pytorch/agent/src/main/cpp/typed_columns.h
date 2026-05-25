#pragma once

#include <torch/torch.h>
#include <torch/custom_class.h>
#include <string>
#include <vector>

class IntegerColumn;
class IntegerColumns;
class CategoricalColumn;
class CategoricalColumns;

std::string format_table(const std::vector<std::string>& col_names,
                         const torch::Tensor& data, int64_t n);

torch::Tensor col_value(const torch::Tensor& data);
torch::Tensor col_is_null(const torch::Tensor& data, const torch::Tensor& null_mask);

// --- Singular classes (single column, 1D data) ---

class FloatColumn : public torch::CustomClassHolder {
public:
  static c10::intrusive_ptr<FloatColumn> create(
    std::string name, torch::Tensor data, torch::Tensor null_mask = {});
  torch::Tensor value() const;
  int64_t len() const;
  torch::Tensor is_null() const;
  std::string name() const;
  double percentile(double q) const;
  double iqr() const;
  double min() const;
  double max() const;
  c10::intrusive_ptr<FloatColumn> robust_scale(
    double median, double factor, double clip_radius) const;
  void show() const;
  std::string __str__() const;
private:
  std::string name_;
  torch::Tensor data_;
  torch::Tensor null_mask_;
};

class IntegerColumn : public torch::CustomClassHolder {
public:
  static c10::intrusive_ptr<IntegerColumn> create(
    std::string name, torch::Tensor data, torch::Tensor null_mask = {});
  torch::Tensor value() const;
  int64_t len() const;
  torch::Tensor is_null() const;
  std::string name() const;
  c10::intrusive_ptr<FloatColumn> to_float() const;
  void show() const;
  std::string __str__() const;
private:
  std::string name_;
  torch::Tensor data_;
  torch::Tensor null_mask_;
};

class BooleanColumn : public torch::CustomClassHolder {
public:
  static c10::intrusive_ptr<BooleanColumn> create(
    std::string name, torch::Tensor data, torch::Tensor null_mask = {});
  torch::Tensor value() const;
  int64_t len() const;
  torch::Tensor is_null() const;
  std::string name() const;
  c10::intrusive_ptr<IntegerColumn> to_signed() const;
  void show() const;
  std::string __str__() const;
private:
  std::string name_;
  torch::Tensor data_;
  torch::Tensor null_mask_;
};

class CategoricalColumn : public torch::CustomClassHolder {
public:
  static c10::intrusive_ptr<CategoricalColumn> create(
    std::string name, torch::Tensor data, torch::Tensor null_mask = {});
  torch::Tensor value() const;
  int64_t len() const;
  torch::Tensor is_null() const;
  std::string name() const;
  void show() const;
  std::string __str__() const;
private:
  std::string name_;
  torch::Tensor data_;
  torch::Tensor null_mask_;
};

// --- Plural classes (multiple columns, 2D data) ---

class FloatColumns : public torch::CustomClassHolder {
public:
  static c10::intrusive_ptr<FloatColumns> create(
    std::vector<std::string> names, torch::Tensor data, torch::Tensor null_mask = {});
  torch::Tensor value() const;
  int64_t len() const;
  torch::Tensor is_null() const;
  c10::List<std::string> names() const;
  c10::intrusive_ptr<FloatColumn> get(const std::string& name) const;
  c10::intrusive_ptr<FloatColumns> select(c10::List<std::string> columns) const;
  c10::intrusive_ptr<FloatColumns> filter(torch::Tensor mask) const;
  c10::intrusive_ptr<FloatColumns> concat(c10::intrusive_ptr<FloatColumns> other) const;
  void show() const;
  std::string __str__() const;
private:
  std::vector<std::string> names_;
  torch::Tensor data_;
  torch::Tensor null_mask_;
};

class IntegerColumns : public torch::CustomClassHolder {
public:
  static c10::intrusive_ptr<IntegerColumns> create(
    std::vector<std::string> names, torch::Tensor data, torch::Tensor null_mask = {});
  torch::Tensor value() const;
  int64_t len() const;
  torch::Tensor is_null() const;
  c10::List<std::string> names() const;
  c10::intrusive_ptr<IntegerColumn> get(const std::string& name) const;
  c10::intrusive_ptr<IntegerColumns> select(c10::List<std::string> columns) const;
  c10::intrusive_ptr<IntegerColumns> filter(torch::Tensor mask) const;
  c10::intrusive_ptr<FloatColumns> to_floats() const;
  void show() const;
  std::string __str__() const;
private:
  std::vector<std::string> names_;
  torch::Tensor data_;
  torch::Tensor null_mask_;
};

class BooleanColumns : public torch::CustomClassHolder {
public:
  static c10::intrusive_ptr<BooleanColumns> create(
    std::vector<std::string> names, torch::Tensor data, torch::Tensor null_mask = {});
  torch::Tensor value() const;
  int64_t len() const;
  torch::Tensor is_null() const;
  c10::List<std::string> names() const;
  c10::intrusive_ptr<BooleanColumn> get(const std::string& name) const;
  c10::intrusive_ptr<BooleanColumns> select(c10::List<std::string> columns) const;
  c10::intrusive_ptr<BooleanColumns> filter(torch::Tensor mask) const;
  c10::intrusive_ptr<IntegerColumns> to_signed() const;  void show() const;
  std::string __str__() const;
private:
  std::vector<std::string> names_;
  torch::Tensor data_;
  torch::Tensor null_mask_;
};

class CategoricalColumns : public torch::CustomClassHolder {
public:
  static c10::intrusive_ptr<CategoricalColumns> create(
    std::vector<std::string> names, torch::Tensor data, torch::Tensor null_mask = {});
  torch::Tensor value() const;
  int64_t len() const;
  torch::Tensor is_null() const;
  c10::List<std::string> names() const;
  c10::intrusive_ptr<CategoricalColumn> get(const std::string& name) const;
  c10::intrusive_ptr<CategoricalColumns> select(c10::List<std::string> columns) const;
  c10::intrusive_ptr<CategoricalColumns> filter(torch::Tensor mask) const;
  void show() const;  std::string __str__() const;
private:
  std::vector<std::string> names_;
  torch::Tensor data_;
  torch::Tensor null_mask_;
};

class StringColumns : public torch::CustomClassHolder {
public:
  static c10::intrusive_ptr<StringColumns> create(
    std::vector<std::string> names,
    std::vector<c10::intrusive_ptr<class StringColumn>> columns);
  c10::List<std::string> names() const;
  c10::intrusive_ptr<class StringColumn> get(const std::string& name) const;
  c10::intrusive_ptr<StringColumns> select(c10::List<std::string> columns) const;
  c10::intrusive_ptr<StringColumns> filter(torch::Tensor mask) const;
  c10::intrusive_ptr<CategoricalColumns> to_categorical(
    c10::Dict<std::string, c10::List<std::string>> vocabs) const;
  void show() const;
  std::string __str__() const;
private:
  std::vector<std::string> names_;
  std::vector<c10::intrusive_ptr<class StringColumn>> columns_;
};
