#include "typed_columns.h"
#include "string_column.h"
#include <iomanip>
#include <iostream>
#include <sstream>
#include <unordered_map>
#include <unordered_set>

std::string fmt_scalar(const torch::Tensor& s) {
  if (s.scalar_type() == torch::kBool) return s.item<bool>() ? "True" : "False";
  if (s.scalar_type() == torch::kInt64) return std::to_string(s.item<int64_t>());
  if (s.scalar_type() == torch::kInt32) return std::to_string(s.item<int32_t>());
  std::ostringstream v;
  v << std::fixed << std::setprecision(6) << s.item<double>();
  auto str = v.str();
  auto dot = str.find('.');
  if (dot != std::string::npos) {
    auto last = str.find_last_not_of('0');
    if (last != std::string::npos && last > dot) str.erase(last + 1);
    else if (last == dot) str.erase(dot + 2);
  }
  return str;
}

torch::Tensor col_value(const torch::Tensor& data) { return data; }

torch::Tensor col_is_null(const torch::Tensor& data, const torch::Tensor& null_mask) {
  if (!null_mask.defined()) {
    auto shape = data.dim() >= 2
      ? std::vector<int64_t>{data.size(0), data.size(1)}
      : std::vector<int64_t>{data.size(0)};
    return torch::zeros(shape, torch::kBool);
  }
  return null_mask;
}

std::string format_table(const std::vector<std::string>& col_names, int64_t n, int64_t ncols,
                         const std::function<std::string(int64_t, int64_t)>& cell) {
  constexpr int64_t HEAD = 5;
  constexpr int64_t TAIL = 5;
  const bool truncated = n > HEAD + TAIL;

  std::vector<int64_t> row_indices;
  if (truncated) {
    for (int64_t i = 0; i < HEAD; ++i) row_indices.push_back(i);
    row_indices.push_back(-1);
    for (int64_t i = n - TAIL; i < n; ++i) row_indices.push_back(i);
  } else {
    for (int64_t i = 0; i < n; ++i) row_indices.push_back(i);
  }

  std::vector<std::vector<std::string>> cells(ncols);
  std::vector<size_t> col_widths(ncols, 0);
  for (int64_t c = 0; c < ncols; ++c) {
    if (c < static_cast<int64_t>(col_names.size()))
      col_widths[c] = col_names[c].size();
    for (auto idx : row_indices) {
      auto s = (idx == -1) ? std::string("...") : cell(idx, c);
      col_widths[c] = std::max(col_widths[c], s.size());
      cells[c].push_back(s);
    }
  }

  size_t idx_width = std::to_string(n - 1).size();
  auto lpad = [](const std::string& s, size_t w) {
    return s.size() >= w ? s : std::string(w - s.size(), ' ') + s;
  };
  auto rpad = [](const std::string& s, size_t w) {
    return s.size() >= w ? s : s + std::string(w - s.size(), ' ');
  };

  std::ostringstream os;

  if (!col_names.empty()) {
    os << std::string(idx_width, ' ');
    for (int64_t c = 0; c < ncols; ++c) {
      auto name = c < static_cast<int64_t>(col_names.size()) ? col_names[c] : "";
      os << "  " << rpad(name, col_widths[c]);
    }
    os << "\n";
  }

  for (size_t r = 0; r < row_indices.size(); ++r) {
    auto idx_str = (row_indices[r] == -1) ? "..." : std::to_string(row_indices[r]);
    os << lpad(idx_str, idx_width);
    for (int64_t c = 0; c < ncols; ++c) {
      os << "  " << (c + 1 < ncols ? rpad(cells[c][r], col_widths[c]) : cells[c][r]);
    }
    os << "\n";
  }

  if (truncated)
    os << "\n[" << n << " rows x " << ncols << " columns]";

  return os.str();
}

std::string format_table(const std::vector<std::string>& col_names,
                         const torch::Tensor& data, int64_t n) {
  const int64_t ncols = data.dim() >= 2 ? data.size(1) : 1;
  const auto flat = data.dim() >= 2 ? data : data.unsqueeze(1);
  return format_table(col_names, n, ncols,
                      [&](int64_t row, int64_t col) { return fmt_scalar(flat[row][col]); });
}

// =====================================================================
// Type-specific column methods (common boilerplate lives in the CRTP
// bases SingularColumnBase / PluralColumnBase in typed_columns.h)
// =====================================================================

double FloatColumn::iqr() const {
  auto valid = ~(torch::isnan(data_) | torch::isinf(data_));
  if (null_mask_.defined()) valid = valid & ~null_mask_;
  auto col_valid = data_.index({valid});
  if (col_valid.numel() == 0) return 0.0;
  auto sorted_vals = std::get<0>(col_valid.sort());
  int64_t n = sorted_vals.size(0);
  double q25 = sorted_vals[static_cast<int64_t>(0.25 * (n - 1))].item<double>();
  double q75 = sorted_vals[static_cast<int64_t>(0.75 * (n - 1))].item<double>();
  return q75 - q25;
}

double FloatColumn::min() const {
  auto valid = ~(torch::isnan(data_) | torch::isinf(data_));
  if (null_mask_.defined()) valid = valid & ~null_mask_;
  auto col_valid = data_.index({valid});
  if (col_valid.numel() == 0) return 0.0;
  return col_valid.min().item<double>();
}

double FloatColumn::max() const {
  auto valid = ~(torch::isnan(data_) | torch::isinf(data_));
  if (null_mask_.defined()) valid = valid & ~null_mask_;
  auto col_valid = data_.index({valid});
  if (col_valid.numel() == 0) return 0.0;
  return col_valid.max().item<double>();
}

double FloatColumn::percentile(double q) const {
  TORCH_CHECK(q >= 0.0 && q <= 100.0, "percentile q must be in [0, 100], got ", q);
  auto valid = ~(torch::isnan(data_) | torch::isinf(data_));
  if (null_mask_.defined()) valid = valid & ~null_mask_;
  auto col_valid = data_.index({valid});
  if (col_valid.numel() == 0) return 0.0;
  auto sorted_vals = std::get<0>(col_valid.sort());
  int64_t idx = static_cast<int64_t>(q / 100.0 * (sorted_vals.size(0) - 1));
  if (idx < 0) idx = 0;
  if (idx >= sorted_vals.size(0)) idx = sorted_vals.size(0) - 1;
  return sorted_vals[idx].item<double>();
}

c10::intrusive_ptr<FloatColumn> FloatColumn::robust_scale(
    double median, double factor, double clip_radius) const {
  TORCH_CHECK(data_.scalar_type() == torch::kFloat32 || data_.scalar_type() == torch::kFloat64,
    "robust_scale() requires float32 or float64 data, got ", data_.dtype().name());
  TORCH_CHECK(clip_radius > 0, "clip_radius must be positive, got ", clip_radius);

  auto result = data_.clone();
  auto invalid = torch::isnan(data_) | torch::isinf(data_);
  if (null_mask_.defined()) {
    invalid = invalid | null_mask_;
  }
  auto scaled = factor * (result - median);
  auto clipped = scaled / torch::sqrt(1.0 + (scaled / clip_radius).square());
  result = torch::where(invalid, torch::zeros_like(clipped), clipped);
  return FloatColumn::create(name_, result, null_mask_);
}

c10::intrusive_ptr<FloatColumn> IntegerColumn::to_float() const {
  return FloatColumn::create(name_, data_.to(torch::kFloat), null_mask_);
}

c10::intrusive_ptr<IntegerColumn> BooleanColumn::to_signed() const {
  TORCH_CHECK(data_.scalar_type() == torch::kBool,
    "to_signed() requires a boolean column, got ", data_.dtype().name());
  auto result = data_.to(torch::kInt64) * 2 - 1;
  if (null_mask_.defined()) {
    result = torch::where(null_mask_, torch::zeros_like(result), result);
  }
  return IntegerColumn::create(name_, result, null_mask_);
}

c10::intrusive_ptr<FloatColumns> FloatColumns::concat(c10::intrusive_ptr<FloatColumns> other) const {
  TORCH_CHECK(data_.size(0) == other->value().size(0),
    "concat: row count mismatch (", data_.size(0), " vs ", other->value().size(0), ")");
  std::unordered_set<std::string> left_set(names_.begin(), names_.end());
  std::vector<std::string> new_names(names_);
  auto other_names = other->names();
  for (const auto& n : other_names) {
    std::string name = n;
    new_names.push_back(left_set.count(name) > 0 ? name + "_right" : name);
  }
  auto new_data = torch::cat({data_, other->value()}, 1);
  torch::Tensor new_mask;
  if (null_mask_.defined() && other->is_null().any().item<bool>()) {
    new_mask = torch::cat({null_mask_, other->is_null()}, 1);
  } else if (null_mask_.defined()) {
    auto zeros = torch::zeros({data_.size(0), other->value().size(1)}, torch::kBool);
    new_mask = torch::cat({null_mask_, zeros}, 1);
  } else if (other->is_null().any().item<bool>()) {
    auto zeros = torch::zeros({data_.size(0), data_.size(1)}, torch::kBool);
    new_mask = torch::cat({zeros, other->is_null()}, 1);
  }
  return FloatColumns::create(std::move(new_names), new_data, new_mask);
}

c10::intrusive_ptr<FloatColumns> IntegerColumns::to_floats() const {
  return FloatColumns::create(std::vector<std::string>(names_), data_.to(torch::kFloat), null_mask_);
}

c10::intrusive_ptr<IntegerColumns> BooleanColumns::to_signed() const {
  TORCH_CHECK(data_.scalar_type() == torch::kBool,
    "to_signed() requires a boolean column, got ", data_.dtype().name());
  auto result = data_.to(torch::kInt64) * 2 - 1;
  if (null_mask_.defined()) {
    result = torch::where(null_mask_, torch::zeros_like(result), result);
  }
  return IntegerColumns::create(names_, result, null_mask_);
}

// =====================================================================
// StringColumns (not tensor-backed; holds StringColumn pointers)
// =====================================================================

c10::intrusive_ptr<StringColumns> StringColumns::create(
    std::vector<std::string> names,
    std::vector<c10::intrusive_ptr<StringColumn>> columns) {
  auto sc = c10::make_intrusive<StringColumns>();
  sc->names_ = std::move(names);
  sc->columns_ = std::move(columns);
  return sc;
}

c10::List<std::string> StringColumns::names() const { return ifed_cols::to_list(names_); }
void StringColumns::show() const { std::cout << __str__() << std::endl; }

std::string StringColumns::__str__() const {
  if (names_.empty() || columns_.empty()) return "Empty StringColumns";
  const int64_t n = columns_[0]->len();
  return format_table(names_, n, static_cast<int64_t>(names_.size()),
                      [&](int64_t row, int64_t col) { return columns_[col]->get(row); });
}

c10::intrusive_ptr<StringColumn> StringColumns::get(const std::string& name) const {
  auto idx = ifed_cols::find_col_index(names_, name);
  return columns_[idx];
}

c10::intrusive_ptr<StringColumns> StringColumns::select(c10::List<std::string> columns) const {
  std::vector<std::string> out_names;
  std::vector<c10::intrusive_ptr<StringColumn>> out_cols;
  for (const auto& name : columns) {
    auto idx = ifed_cols::find_col_index(names_, name);
    out_names.push_back(name);
    out_cols.push_back(columns_[idx]);
  }
  return StringColumns::create(std::move(out_names), std::move(out_cols));
}

c10::intrusive_ptr<StringColumns> StringColumns::filter(torch::Tensor mask) const {
  mask = mask.contiguous().cpu();
  TORCH_CHECK(mask.dtype() == torch::kBool, "filter mask must be bool");
  std::vector<c10::intrusive_ptr<StringColumn>> out_cols;
  for (const auto& col : columns_) {
    out_cols.push_back(col->filter(mask));
  }
  return StringColumns::create(std::vector<std::string>(names_), std::move(out_cols));
}

c10::intrusive_ptr<CategoricalColumns> StringColumns::to_categorical(
    c10::Dict<std::string, c10::List<std::string>> vocabs) const {
  TORCH_CHECK(!names_.empty(), "StringColumns is empty");
  for (const auto& name : names_) {
    TORCH_CHECK(vocabs.contains(name), "Missing vocab for column '", name, "'");
  }
  for (const auto& entry : vocabs) {
    bool found = false;
    for (const auto& name : names_) {
      if (name == entry.key()) { found = true; break; }
    }
    TORCH_CHECK(found, "Extra vocab key '", entry.key(), "' not in column names");
  }

  const int64_t n = columns_[0]->len();
  const int64_t k = static_cast<int64_t>(names_.size());
  auto data = torch::empty({n, k}, torch::kInt64);
  auto null_mask = torch::empty({n, k}, torch::kBool);
  bool has_any_null = false;

  for (int64_t c = 0; c < k; ++c) {
    const auto& vocab_list = vocabs.at(names_[c]);
    std::unordered_map<std::string, int64_t> lookup;
    for (int64_t i = 0; i < static_cast<int64_t>(vocab_list.size()); ++i) {
      lookup.emplace(std::string(vocab_list.get(i)), i + 2);
    }

    auto* out = data.data_ptr<int64_t>() + c;
    auto* nm = null_mask.data_ptr<bool>() + c;
    for (int64_t i = 0; i < n; ++i) {
      const auto s = columns_[c]->get(i);
      if (s.empty()) {
        out[i * k] = 1;
        nm[i * k] = true;
        has_any_null = true;
      } else {
        const auto it = lookup.find(s);
        out[i * k] = (it != lookup.end()) ? it->second : 0;
        nm[i * k] = false;
      }
    }
  }

  return CategoricalColumns::create(
    std::vector<std::string>(names_),
    data,
    has_any_null ? null_mask : torch::Tensor());
}
