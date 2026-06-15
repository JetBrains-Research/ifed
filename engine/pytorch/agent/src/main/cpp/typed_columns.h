#pragma once

#include <torch/torch.h>
#include <torch/custom_class.h>
#include <functional>
#include <iostream>
#include <string>
#include <vector>

class FloatColumn;
class FloatColumns;
class IntegerColumn;
class IntegerColumns;
class CategoricalColumn;
class CategoricalColumns;

// Single number formatter (bool/int verbatim, float trimmed to 6 sig decimals).
std::string fmt_scalar(const torch::Tensor& s);

// Pandas-style table renderer. The cell callback supplies each rendered value;
// the renderer owns head/tail truncation, column widths, padding, and footer.
std::string format_table(const std::vector<std::string>& col_names, int64_t n,
                         int64_t ncols,
                         const std::function<std::string(int64_t row, int64_t col)>& cell);
// Convenience for tensor-backed columns: renders each cell via fmt_scalar.
std::string format_table(const std::vector<std::string>& col_names,
                         const torch::Tensor& data, int64_t n);

torch::Tensor col_value(const torch::Tensor& data);
torch::Tensor col_is_null(const torch::Tensor& data, const torch::Tensor& null_mask);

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

struct ExtractedColumn { torch::Tensor data; torch::Tensor null_mask; };

inline ExtractedColumn extract_column(
    const torch::Tensor& data, const torch::Tensor& null_mask, int64_t col_idx) {
  auto col_data = data.select(1, col_idx).contiguous();
  torch::Tensor col_mask;
  if (null_mask.defined()) {
    col_mask = null_mask.select(1, col_idx).contiguous();
    if (!col_mask.any().item<bool>()) col_mask = torch::Tensor();
  }
  return {col_data, col_mask};
}

struct SelectedColumns { std::vector<std::string> names; torch::Tensor data; torch::Tensor null_mask; };

inline SelectedColumns select_from_stacked(
    const std::vector<std::string>& all_names,
    const torch::Tensor& data, const torch::Tensor& null_mask,
    const c10::List<std::string>& columns) {
  std::vector<int64_t> indices;
  std::vector<std::string> out_names;
  for (const auto& name : columns) {
    indices.push_back(find_col_index(all_names, name));
    out_names.push_back(name);
  }
  auto idx_tensor = torch::tensor(indices, torch::kLong);
  auto new_data = data.index_select(1, idx_tensor);
  torch::Tensor new_mask;
  if (null_mask.defined()) new_mask = null_mask.index_select(1, idx_tensor);
  return {std::move(out_names), new_data, new_mask};
}

struct FilteredColumn { torch::Tensor data; torch::Tensor null_mask; };

inline FilteredColumn filter_stacked(
    const torch::Tensor& data, const torch::Tensor& null_mask, torch::Tensor mask) {
  mask = mask.contiguous().cpu();
  TORCH_CHECK(mask.dtype() == torch::kBool, "filter mask must be bool");
  auto new_data = data.index({mask});
  torch::Tensor new_mask;
  if (null_mask.defined()) new_mask = null_mask.index({mask});
  return {new_data, new_mask};
}

}  // namespace ifed_cols

// --- CRTP base: single column (1D data) ---

template <class Derived>
class SingularColumnBase : public torch::CustomClassHolder {
public:
  static c10::intrusive_ptr<Derived> create(
      std::string name, torch::Tensor data, torch::Tensor null_mask = {}) {
    auto col = c10::make_intrusive<Derived>();
    col->name_ = std::move(name);
    col->data_ = std::move(data);
    col->null_mask_ = std::move(null_mask);
    return col;
  }
  torch::Tensor value() const { return col_value(data_); }
  int64_t len() const { return data_.size(0); }
  torch::Tensor is_null() const { return col_is_null(data_, null_mask_); }
  std::string name() const { return name_; }
  void show() const { std::cout << __str__() << std::endl; }
  std::string __str__() const { return format_table({name_}, data_, data_.size(0)); }

protected:
  std::string name_;
  torch::Tensor data_;
  torch::Tensor null_mask_;
};

// --- CRTP base: multiple columns (2D data) ---

template <class Derived, class SingularT>
class PluralColumnBase : public torch::CustomClassHolder {
public:
  static c10::intrusive_ptr<Derived> create(
      std::vector<std::string> names, torch::Tensor data, torch::Tensor null_mask = {}) {
    auto col = c10::make_intrusive<Derived>();
    col->names_ = std::move(names);
    col->data_ = std::move(data);
    col->null_mask_ = std::move(null_mask);
    return col;
  }
  torch::Tensor value() const { return col_value(data_); }
  int64_t len() const { return data_.size(0); }
  torch::Tensor is_null() const { return col_is_null(data_, null_mask_); }
  c10::List<std::string> names() const { return ifed_cols::to_list(names_); }
  c10::intrusive_ptr<SingularT> get(const std::string& name) const {
    auto idx = ifed_cols::find_col_index(names_, name);
    auto ec = ifed_cols::extract_column(data_, null_mask_, idx);
    return SingularT::create(name, ec.data, ec.null_mask);
  }
  c10::intrusive_ptr<Derived> select(c10::List<std::string> columns) const {
    auto sc = ifed_cols::select_from_stacked(names_, data_, null_mask_, columns);
    return Derived::create(std::move(sc.names), std::move(sc.data), std::move(sc.null_mask));
  }
  c10::intrusive_ptr<Derived> filter(torch::Tensor mask) const {
    auto fc = ifed_cols::filter_stacked(data_, null_mask_, mask);
    return Derived::create(std::vector<std::string>(names_), fc.data, fc.null_mask);
  }
  void show() const { std::cout << __str__() << std::endl; }
  std::string __str__() const { return format_table(names_, data_, data_.size(0)); }

protected:
  std::vector<std::string> names_;
  torch::Tensor data_;
  torch::Tensor null_mask_;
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
  c10::intrusive_ptr<CategoricalColumns> to_categorical(
    c10::Dict<std::string, c10::List<std::string>> vocabs) const;
  void show() const;
  std::string __str__() const;
private:
  std::vector<std::string> names_;
  std::vector<c10::intrusive_ptr<class StringColumn>> columns_;
};
