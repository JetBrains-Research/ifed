#pragma once

#include <torch/torch.h>
#include <torch/custom_class.h>
#include "dataset_validation.h"
#include <functional>
#include <iostream>
#include <string>
#include <vector>
#include <unordered_set>

class FloatColumn;
class FloatColumns;
class IntegerColumn;
class IntegerColumns;
class CategoricalColumn;
class CategoricalColumns;

// Single number formatter (bool/int verbatim, float trimmed to 6 sig decimals).
std::string fmt_scalar(const torch::Tensor& s);
std::string fmt_field(const torch::Tensor& field);

// Pandas-style table renderer. The cell callback supplies each rendered value;
// the renderer owns head/tail truncation, column widths, padding, and footer.
std::string format_table(const std::vector<std::string>& col_names, int64_t n,
                         int64_t ncols,
                         const std::function<std::string(int64_t row, int64_t col)>& cell);
torch::Tensor col_is_null(const torch::Tensor& data, const torch::Tensor& null_mask);
torch::Tensor broadcast_null_mask(const torch::Tensor& data, const torch::Tensor& null_mask);

namespace ifed_cols {

inline c10::List<std::string> to_list(const std::vector<std::string>& names) {
  c10::List<std::string> result;
  for (const auto& n : names) result.push_back(n);
  return result;
}

inline int64_t find_col_index(const std::vector<std::string>& names, const std::string& name) {
  for (int64_t i = 0; i < static_cast<int64_t>(names.size()); ++i) {
    if (names[i] == name) return i;
  }
  TORCH_CHECK(false, "Column not found: ", name);
}

struct ColumnField {
  std::string name;
  torch::Tensor data;
  torch::Tensor null_mask;
};

inline void check_field(const torch::Tensor& data, const torch::Tensor& null_mask) {
  ifed_data::check_tensor(data);
  TORCH_CHECK(data.dim() >= 1, "DATASET_TENSOR_INVALID: Column has no row dimension.");
  if (null_mask.defined()) ifed_data::check_mask(null_mask, data.size(0));
}

inline torch::Tensor flatten_field(const torch::Tensor& data) {
  return data.dim() == 1 ? data.unsqueeze(1) : data.flatten(1);
}

}  // namespace ifed_cols

// --- CRTP base: single named field ---

template <class Derived>
class SingularColumnBase : public torch::CustomClassHolder {
public:
  static c10::intrusive_ptr<Derived> create(
      std::string name, torch::Tensor data, torch::Tensor null_mask = {}) {
    ifed_cols::check_field(data, null_mask);
    auto col = c10::make_intrusive<Derived>();
    col->name_ = std::move(name);
    col->data_ = std::move(data);
    col->null_mask_ = std::move(null_mask);
    return col;
  }
  torch::Tensor value() const { validate(); return data_; }
  int64_t len() const { validate(); return data_.size(0); }
  torch::Tensor is_null() const { validate(); return col_is_null(data_, null_mask_); }
  std::string name() const { return name_; }
  void show() const { std::cout << __str__() << std::endl; }
  std::string __str__() const {
    validate();
    return format_table({name_}, data_.size(0), 1,
                        [&](int64_t row, int64_t) { return fmt_field(data_[row]); });
  }

protected:
  void validate() const { ifed_cols::check_field(data_, null_mask_); }
  std::string name_;
  torch::Tensor data_;
  torch::Tensor null_mask_;
};

// --- CRTP base: ordered named fields ---

template <class Derived, class SingularT>
class PluralColumnBase : public torch::CustomClassHolder {
public:
  static c10::intrusive_ptr<Derived> create(
      std::vector<ifed_cols::ColumnField> fields, int64_t rows, torch::ScalarType dtype) {
    std::unordered_set<std::string> names;
    for (const auto& field : fields) {
      TORCH_CHECK(names.insert(field.name).second,
                  "DATASET_COLUMN_DUPLICATE: Column names must be unique.");
    }
    auto col = c10::make_intrusive<Derived>();
    col->fields_ = std::move(fields);
    col->rows_ = rows;
    col->dtype_ = dtype;
    col->validate();
    return col;
  }
  torch::Tensor value() const {
    validate();
    if (fields_.empty()) return torch::empty({rows_, 0}, dtype_);
    std::vector<torch::Tensor> parts;
    for (const auto& field : fields_) parts.push_back(ifed_cols::flatten_field(field.data));
    return torch::cat(parts, 1);
  }
  int64_t len() const { validate(); return rows_; }
  torch::Tensor is_null() const {
    validate();
    if (fields_.empty()) return torch::empty({rows_, 0}, torch::kBool);
    std::vector<torch::Tensor> parts;
    for (const auto& field : fields_) {
      auto mask = broadcast_null_mask(field.data, col_is_null(field.data, field.null_mask));
      parts.push_back(ifed_cols::flatten_field(mask));
    }
    return torch::cat(parts, 1);
  }
  c10::List<std::string> names() const {
    c10::List<std::string> result;
    for (const auto& field : fields_) result.push_back(field.name);
    return result;
  }
  c10::intrusive_ptr<SingularT> get(const std::string& name) const {
    validate();
    const auto& field = find_field(name);
    return SingularT::create(field.name, field.data, field.null_mask);
  }
  c10::intrusive_ptr<Derived> select(c10::List<std::string> columns) const {
    validate();
    std::vector<ifed_cols::ColumnField> fields;
    for (const auto& name : columns) fields.push_back(find_field(name));
    return Derived::create(std::move(fields), rows_, dtype_);
  }
  c10::intrusive_ptr<Derived> filter(torch::Tensor mask) const {
    validate();
    ifed_data::check_mask(mask, rows_);
    auto indices = torch::nonzero(mask).squeeze(1);
    std::vector<ifed_cols::ColumnField> fields;
    for (const auto& field : fields_) {
      fields.push_back({field.name, field.data.index_select(0, indices),
                       field.null_mask.defined() ? field.null_mask.index_select(0, indices) : torch::Tensor()});
    }
    return Derived::create(std::move(fields), indices.size(0), dtype_);
  }
  void show() const { std::cout << __str__() << std::endl; }
  std::string __str__() const {
    validate();
    std::vector<std::string> names;
    for (const auto& field : fields_) names.push_back(field.name);
    return format_table(names, rows_, fields_.size(),
                        [&](int64_t row, int64_t col) { return fmt_field(fields_[col].data[row]); });
  }

protected:
  void validate() const {
    TORCH_CHECK(rows_ >= 0, "DATASET_ROW_COUNT_MISMATCH: Negative row count.");
    for (const auto& field : fields_) {
      ifed_cols::check_field(field.data, field.null_mask);
      TORCH_CHECK(field.data.size(0) == rows_, "DATASET_ROW_COUNT_MISMATCH: Column row count changed.");
      TORCH_CHECK(field.data.scalar_type() == dtype_, "DATASET_TENSOR_INVALID: Column type mismatch.");
    }
  }
  const ifed_cols::ColumnField& find_field(const std::string& name) const {
    for (const auto& field : fields_) if (field.name == name) return field;
    TORCH_CHECK(false, "Column not found: ", name);
  }
  std::vector<ifed_cols::ColumnField> fields_;
  int64_t rows_ = 0;
  torch::ScalarType dtype_ = torch::kFloat;
};

// --- Singular columns ---

class FloatColumn : public SingularColumnBase<FloatColumn> {
public:
  double percentile(double q) const;
  double iqr() const;
  double min() const;
  double max() const;
  c10::intrusive_ptr<FloatColumn> robust_scale(
    double median, double factor, double clip_radius) const;
};

class IntegerColumn : public SingularColumnBase<IntegerColumn> {
public:
  c10::intrusive_ptr<FloatColumn> to_float() const;
};

class BooleanColumn : public SingularColumnBase<BooleanColumn> {
public:
  c10::intrusive_ptr<IntegerColumn> to_signed() const;
};

class CategoricalColumn : public SingularColumnBase<CategoricalColumn> {};

// --- Plural columns ---

class FloatColumns : public PluralColumnBase<FloatColumns, FloatColumn> {
public:
  c10::intrusive_ptr<FloatColumns> concat(c10::intrusive_ptr<FloatColumns> other) const;
};

class IntegerColumns : public PluralColumnBase<IntegerColumns, IntegerColumn> {
public:
  c10::intrusive_ptr<FloatColumns> to_floats() const;
};

class BooleanColumns : public PluralColumnBase<BooleanColumns, BooleanColumn> {
public:
  c10::intrusive_ptr<IntegerColumns> to_signed() const;
};

class CategoricalColumns : public PluralColumnBase<CategoricalColumns, CategoricalColumn> {};

class StringColumns : public torch::CustomClassHolder {
public:
  static c10::intrusive_ptr<StringColumns> create(
    std::vector<std::string> names,
    std::vector<c10::intrusive_ptr<class StringColumn>> columns);
  c10::List<std::string> names() const;
  c10::intrusive_ptr<class StringColumn> get(const std::string& name) const;
  c10::intrusive_ptr<StringColumns> select(c10::List<std::string> columns) const;
  c10::intrusive_ptr<StringColumns> filter(torch::Tensor mask) const;
  void show() const;
  std::string __str__() const;
private:
  std::vector<std::string> names_;
  std::vector<c10::intrusive_ptr<class StringColumn>> columns_;
};
