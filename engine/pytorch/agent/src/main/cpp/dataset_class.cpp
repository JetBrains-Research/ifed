#include "dataset_class.h"
#include <functional>
#include <iomanip>
#include <sstream>
#include <stdexcept>

// --- DatasetClass ---

c10::intrusive_ptr<DatasetClass> DatasetClass::create(
    c10::Dict<std::string, torch::Tensor> tensors,
    c10::Dict<std::string, c10::intrusive_ptr<StringColumn>> strings,
    c10::Dict<std::string, torch::Tensor> null_masks,
    c10::List<std::string> categorical_columns) {
  auto ds = c10::make_intrusive<DatasetClass>();
  ds->storage_ = std::make_shared<DatasetStorage>();
  for (const auto& entry : tensors) {
    ds->storage_->tensors[entry.key()] = entry.value();
  }
  for (const auto& entry : strings) {
    ds->storage_->strings[entry.key()] = entry.value();
  }
  for (const auto& entry : null_masks) {
    ds->storage_->null_masks[entry.key()] = entry.value();
  }
  for (const auto& name : categorical_columns) {
    ds->storage_->categoricals.insert(name);
  }
  return ds;
}

c10::intrusive_ptr<FloatColumn> DatasetClass::float_col_fn(const std::string& key) const {
  const auto it = storage_->tensors.find(key);
  TORCH_CHECK(it != storage_->tensors.end(), "Float field not found: ", key);
  auto null_it = storage_->null_masks.find(key);
  torch::Tensor null_mask = (null_it != storage_->null_masks.end()) ? null_it->second : torch::Tensor();
  return FloatColumn::create(key, it->second, null_mask);
}

c10::intrusive_ptr<IntegerColumn> DatasetClass::int_col_fn(const std::string& key) const {
  const auto it = storage_->tensors.find(key);
  TORCH_CHECK(it != storage_->tensors.end(), "Integer field not found: ", key);
  auto null_it = storage_->null_masks.find(key);
  torch::Tensor null_mask = (null_it != storage_->null_masks.end()) ? null_it->second : torch::Tensor();
  return IntegerColumn::create(key, it->second, null_mask);
}

c10::intrusive_ptr<BooleanColumn> DatasetClass::bool_col_fn(const std::string& key) const {
  const auto it = storage_->tensors.find(key);
  TORCH_CHECK(it != storage_->tensors.end(), "Boolean field not found: ", key);
  auto null_it = storage_->null_masks.find(key);
  torch::Tensor null_mask = (null_it != storage_->null_masks.end()) ? null_it->second : torch::Tensor();
  return BooleanColumn::create(key, it->second, null_mask);
}

c10::intrusive_ptr<CategoricalColumn> DatasetClass::cat_col_fn(const std::string& key) const {
  const auto it = storage_->tensors.find(key);
  TORCH_CHECK(it != storage_->tensors.end(), "Categorical field not found: ", key);
  auto null_it = storage_->null_masks.find(key);
  torch::Tensor null_mask = (null_it != storage_->null_masks.end()) ? null_it->second : torch::Tensor();
  return CategoricalColumn::create(key, it->second, null_mask);
}

c10::intrusive_ptr<StringColumn> DatasetClass::string_col(const std::string& key) const {
  const auto it = storage_->strings.find(key);
  TORCH_CHECK(it != storage_->strings.end(),
              "String field not found: ", key);
  return it->second;
}

DictTensor DatasetClass::values() const {
  DictTensor dict;
  for (const auto& [name, tensor] : storage_->tensors) {
    dict.insert(name, tensor);
  }
  return dict;
}

c10::intrusive_ptr<DatasetClass> DatasetClass::filter(
    torch::Tensor mask) const {
  mask = mask.contiguous().cpu();
  TORCH_CHECK(mask.dtype() == torch::kBool, "filter mask must be bool");
  c10::Dict<std::string, torch::Tensor> new_tensors;
  for (const auto& [name, tensor] : storage_->tensors) {
    new_tensors.insert(name, tensor.index({mask}));
  }
  c10::Dict<std::string, c10::intrusive_ptr<StringColumn>> new_strings;
  for (const auto& [name, col] : storage_->strings) {
    new_strings.insert(name, col->filter(mask));
  }
  c10::Dict<std::string, torch::Tensor> new_null_masks;
  for (const auto& [name, nm] : storage_->null_masks) {
    new_null_masks.insert(name, nm.index({mask}));
  }
  c10::List<std::string> cat_list;
  for (const auto& name : storage_->categoricals) {
    cat_list.push_back(name);
  }
  return DatasetClass::create(std::move(new_tensors), std::move(new_strings),
                              std::move(new_null_masks), std::move(cat_list));
}

c10::intrusive_ptr<StringColumns> DatasetClass::strings_fn() const {
  std::vector<std::string> name_vec;
  std::vector<c10::intrusive_ptr<StringColumn>> cols;
  for (const auto& [name, col] : storage_->strings) {
    name_vec.push_back(name);
    cols.push_back(col);
  }
  std::sort(name_vec.begin(), name_vec.end());
  std::vector<c10::intrusive_ptr<StringColumn>> sorted_cols;
  for (const auto& name : name_vec) {
    sorted_cols.push_back(storage_->strings.at(name));
  }
  return StringColumns::create(std::move(name_vec), std::move(sorted_cols));
}

namespace {

torch::Tensor hash_string_column(const c10::intrusive_ptr<StringColumn>& col) {
  constexpr uint64_t FNV_OFFSET = 14695981039346656037ULL;
  constexpr uint64_t FNV_PRIME = 1099511628211ULL;
  const int64_t n = col->len();
  auto result = torch::empty({n}, torch::kInt64);
  auto* out = result.data_ptr<int64_t>();
  const auto* o = col->offsets().data_ptr<int64_t>();
  const auto* d = col->data().data_ptr<uint8_t>();
  for (int64_t i = 0; i < n; ++i) {
    uint64_t h = FNV_OFFSET;
    for (int64_t j = o[i]; j < o[i + 1]; ++j) {
      h ^= d[j];
      h *= FNV_PRIME;
    }
    out[i] = static_cast<int64_t>(h);
  }
  return result;
}

c10::intrusive_ptr<StringColumn> index_select_string(
    const c10::intrusive_ptr<StringColumn>& col,
    const torch::Tensor& indices) {
  const int64_t n = indices.size(0);
  const auto* idx = indices.data_ptr<int64_t>();
  std::vector<int64_t> new_offsets;
  new_offsets.push_back(0);
  std::vector<uint8_t> new_data;
  const auto* o = col->offsets().data_ptr<int64_t>();
  const auto* d = col->data().data_ptr<uint8_t>();
  for (int64_t i = 0; i < n; ++i) {
    int64_t row = idx[i];
    int64_t start = o[row];
    int64_t end = o[row + 1];
    new_data.insert(new_data.end(), d + start, d + end);
    new_offsets.push_back(static_cast<int64_t>(new_data.size()));
  }
  auto off_t = torch::from_blob(
      new_offsets.data(), {static_cast<int64_t>(new_offsets.size())},
      torch::kInt64).clone();
  auto dat_t = new_data.empty()
      ? torch::empty({0}, torch::kUInt8)
      : torch::from_blob(
            new_data.data(), {static_cast<int64_t>(new_data.size())},
            torch::kUInt8).clone();
  return StringColumn::from_raw(std::move(off_t), std::move(dat_t));
}

}  // namespace

c10::intrusive_ptr<DatasetClass> DatasetClass::join(
    c10::intrusive_ptr<DatasetClass> other,
    const std::string& on,
    const std::string& how) const {
  return join_on(std::move(other), on, on, how);
}

c10::intrusive_ptr<DatasetClass> DatasetClass::join_on(
    c10::intrusive_ptr<DatasetClass> other,
    const std::string& left_on,
    const std::string& right_on,
    const std::string& how) const {
  TORCH_CHECK(how == "inner" || how == "left" || how == "right" || how == "outer",
              "join 'how' must be inner, left, right, or outer; got '", how, "'");

  bool left_tensor = storage_->tensors.count(left_on) > 0;
  bool left_string = storage_->strings.count(left_on) > 0;
  bool right_tensor = other->storage_->tensors.count(right_on) > 0;
  bool right_string = other->storage_->strings.count(right_on) > 0;
  TORCH_CHECK(left_tensor || left_string,
              "Join key '", left_on, "' not found in left dataset");
  TORCH_CHECK(right_tensor || right_string,
              "Join key '", right_on, "' not found in right dataset");

  torch::Tensor left_keys, right_keys;
  if (left_tensor) {
    left_keys = storage_->tensors.at(left_on).contiguous();
    TORCH_CHECK(left_keys.dtype() == torch::kInt64,
                "Join key '", left_on, "' must be int64 in left dataset");
  } else {
    left_keys = hash_string_column(storage_->strings.at(left_on));
  }
  if (right_tensor) {
    right_keys = other->storage_->tensors.at(right_on).contiguous();
    TORCH_CHECK(right_keys.dtype() == torch::kInt64,
                "Join key '", right_on, "' must be int64 in right dataset");
  } else {
    right_keys = hash_string_column(other->storage_->strings.at(right_on));
  }

  const int64_t left_n = left_keys.size(0);
  const int64_t right_n = right_keys.size(0);
  const auto* lk = left_keys.data_ptr<int64_t>();
  const auto* rk = right_keys.data_ptr<int64_t>();

  std::unordered_map<int64_t, int64_t> right_map;
  right_map.reserve(right_n);
  for (int64_t i = 0; i < right_n; ++i) {
    right_map[rk[i]] = i;
  }

  // -1 = unmatched (fill with zeros/nulls)
  std::vector<int64_t> left_idx, right_idx;
  std::vector<bool> left_matched(left_n, false);
  std::vector<bool> right_matched(right_n, false);

  for (int64_t i = 0; i < left_n; ++i) {
    auto it = right_map.find(lk[i]);
    if (it != right_map.end()) {
      left_idx.push_back(i);
      right_idx.push_back(it->second);
      left_matched[i] = true;
      right_matched[it->second] = true;
    } else if (how == "left" || how == "outer") {
      left_idx.push_back(i);
      right_idx.push_back(-1);
    }
  }
  if (how == "right" || how == "outer") {
    for (int64_t i = 0; i < right_n; ++i) {
      if (!right_matched[i]) {
        left_idx.push_back(-1);
        right_idx.push_back(i);
      }
    }
  }

  const int64_t result_n = static_cast<int64_t>(left_idx.size());

  auto right_col_name = [&](const std::string& name) -> std::string {
    if (name == right_on) return "";
    if (storage_->tensors.count(name) > 0 || storage_->strings.count(name) > 0) {
      return name + "_right";
    }
    return name;
  };

  auto gather_tensor = [&](const torch::Tensor& src, const std::vector<int64_t>& idx) {
    auto out = torch::zeros({result_n, src.dim() > 1 ? src.size(1) : 1}, src.options());
    if (src.dim() == 1) out = out.squeeze(1);
    for (int64_t i = 0; i < result_n; ++i) {
      if (idx[i] >= 0) out[i] = src[idx[i]];
    }
    return out;
  };

  auto gather_null = [&](const std::string& col_name,
                         const std::unordered_map<std::string, torch::Tensor>& masks,
                         const std::vector<int64_t>& idx) {
    auto it = masks.find(col_name);
    auto out = torch::zeros({result_n}, torch::kBool);
    auto* o = out.data_ptr<bool>();
    if (it != masks.end()) {
      const auto* src = it->second.data_ptr<bool>();
      for (int64_t i = 0; i < result_n; ++i) {
        o[i] = (idx[i] < 0) ? true : src[idx[i]];
      }
    } else {
      for (int64_t i = 0; i < result_n; ++i) {
        o[i] = (idx[i] < 0);
      }
    }
    bool any = false;
    for (int64_t i = 0; i < result_n; ++i) { if (o[i]) { any = true; break; } }
    return any ? out : torch::Tensor();
  };

  auto gather_string = [&](const c10::intrusive_ptr<StringColumn>& col,
                           const std::vector<int64_t>& idx) {
    std::vector<int64_t> safe_idx;
    safe_idx.reserve(idx.size());
    std::vector<int64_t> new_offsets;
    new_offsets.push_back(0);
    std::vector<uint8_t> new_data;
    const auto* o = col->offsets().data_ptr<int64_t>();
    const auto* d = col->data().data_ptr<uint8_t>();
    for (int64_t i = 0; i < result_n; ++i) {
      if (idx[i] >= 0) {
        int64_t start = o[idx[i]];
        int64_t end = o[idx[i] + 1];
        new_data.insert(new_data.end(), d + start, d + end);
      }
      new_offsets.push_back(static_cast<int64_t>(new_data.size()));
    }
    auto off_t = torch::tensor(new_offsets, torch::kInt64);
    auto dat_t = new_data.empty()
        ? torch::empty({0}, torch::kUInt8)
        : torch::from_blob(new_data.data(), {static_cast<int64_t>(new_data.size())}, torch::kUInt8).clone();
    return StringColumn::from_raw(std::move(off_t), std::move(dat_t));
  };

  c10::Dict<std::string, torch::Tensor> new_tensors;
  c10::Dict<std::string, torch::Tensor> new_null_masks;

  for (const auto& [name, tensor] : storage_->tensors) {
    new_tensors.insert(name, gather_tensor(tensor, left_idx));
    auto nm = gather_null(name, storage_->null_masks, left_idx);
    if (nm.defined()) new_null_masks.insert(name, nm);
  }
  for (const auto& [name, tensor] : other->storage_->tensors) {
    auto out_name = right_col_name(name);
    if (out_name.empty()) continue;
    new_tensors.insert(out_name, gather_tensor(tensor, right_idx));
    auto nm = gather_null(name, other->storage_->null_masks, right_idx);
    if (nm.defined()) new_null_masks.insert(out_name, nm);
  }

  c10::Dict<std::string, c10::intrusive_ptr<StringColumn>> new_strings;
  for (const auto& [name, col] : storage_->strings) {
    new_strings.insert(name, gather_string(col, left_idx));
    auto nm = gather_null(name, storage_->null_masks, left_idx);
    if (nm.defined()) new_null_masks.insert(name, nm);
  }
  for (const auto& [name, col] : other->storage_->strings) {
    auto out_name = right_col_name(name);
    if (out_name.empty()) continue;
    new_strings.insert(out_name, gather_string(col, right_idx));
    auto nm = gather_null(name, other->storage_->null_masks, right_idx);
    if (nm.defined()) new_null_masks.insert(out_name, nm);
  }

  c10::List<std::string> cat_list;
  for (const auto& name : storage_->categoricals) cat_list.push_back(name);
  for (const auto& name : other->storage_->categoricals) {
    auto out_name = right_col_name(name);
    if (out_name.empty()) continue;
    cat_list.push_back(out_name);
  }

  return DatasetClass::create(std::move(new_tensors), std::move(new_strings),
                              std::move(new_null_masks), std::move(cat_list));
}

c10::intrusive_ptr<DatasetClass> DatasetClass::select(c10::List<std::string> columns) const {
  std::unordered_set<std::string> keep(columns.begin(), columns.end());
  c10::Dict<std::string, torch::Tensor> new_tensors;
  for (const auto& [name, tensor] : storage_->tensors) {
    if (keep.count(name)) new_tensors.insert(name, tensor);
  }
  c10::Dict<std::string, c10::intrusive_ptr<StringColumn>> new_strings;
  for (const auto& [name, col] : storage_->strings) {
    if (keep.count(name)) new_strings.insert(name, col);
  }
  c10::Dict<std::string, torch::Tensor> new_null_masks;
  for (const auto& [name, nm] : storage_->null_masks) {
    if (keep.count(name)) new_null_masks.insert(name, nm);
  }
  c10::List<std::string> cat_list;
  for (const auto& name : storage_->categoricals) {
    if (keep.count(name)) cat_list.push_back(name);
  }
  return DatasetClass::create(std::move(new_tensors), std::move(new_strings),
                              std::move(new_null_masks), std::move(cat_list));
}

int64_t DatasetClass::len() const {
  if (!storage_->tensors.empty()) {
    return storage_->tensors.begin()->second.size(0);
  }
  if (!storage_->strings.empty()) {
    return storage_->strings.begin()->second->len();
  }
  return 0;
}

namespace {

struct StackedColumn {
  std::vector<std::string> names;
  torch::Tensor data;
  torch::Tensor null_mask;
};

std::vector<std::string> select_columns(
    const DatasetStorage& storage,
    std::function<bool(const std::string&, const torch::Tensor&)> predicate) {
  std::vector<std::string> names;
  for (const auto& [name, tensor] : storage.tensors) {
    if (predicate(name, tensor)) names.push_back(name);
  }
  std::sort(names.begin(), names.end());
  return names;
}

StackedColumn stack_column(
    const DatasetStorage& storage,
    const std::vector<std::string>& names, int64_t n,
    torch::ScalarType target_dtype) {
  if (names.empty()) {
    return {names, torch::empty({n, 0}, target_dtype), {}};
  }
  std::vector<torch::Tensor> data_cols, mask_cols;
  data_cols.reserve(names.size());
  bool has_any_null = false;
  for (const auto& name : names) {
    data_cols.push_back(storage.tensors.at(name).to(target_dtype).reshape({n, -1}));
    auto it = storage.null_masks.find(name);
    if (it != storage.null_masks.end()) {
      mask_cols.push_back(it->second.reshape({n, -1}).expand_as(data_cols.back()));
      has_any_null = true;
    } else {
      mask_cols.push_back(torch::zeros_like(data_cols.back(), torch::kBool));
    }
  }
  auto data = torch::cat(data_cols, 1);
  torch::Tensor null_mask;
  if (has_any_null) null_mask = torch::cat(mask_cols, 1);
  return {names, data, null_mask};
}

}  // namespace

c10::intrusive_ptr<FloatColumns> DatasetClass::floats_fn() const {
  auto names = select_columns(*storage_, [](const std::string&, const torch::Tensor& t) {
    auto st = t.scalar_type();
    return st == torch::kFloat32 || st == torch::kFloat64;
  });
  auto sc = stack_column(*storage_, names, len(), torch::kFloat);
  return FloatColumns::create(std::move(sc.names), std::move(sc.data), std::move(sc.null_mask));
}

c10::intrusive_ptr<IntegerColumns> DatasetClass::integers_fn() const {
  auto names = select_columns(*storage_, [this](const std::string& name, const torch::Tensor& t) {
    auto st = t.scalar_type();
    return (st == torch::kInt64 || st == torch::kInt32)
        && storage_->categoricals.find(name) == storage_->categoricals.end();
  });
  auto sc = stack_column(*storage_, names, len(), torch::kFloat);
  return IntegerColumns::create(std::move(sc.names), std::move(sc.data), std::move(sc.null_mask));
}

c10::intrusive_ptr<CategoricalColumns> DatasetClass::categoricals_fn() const {
  auto names = select_columns(*storage_, [this](const std::string& name, const torch::Tensor&) {
    return storage_->categoricals.find(name) != storage_->categoricals.end();
  });
  auto sc = stack_column(*storage_, names, len(), torch::kLong);
  return CategoricalColumns::create(std::move(sc.names), std::move(sc.data), std::move(sc.null_mask));
}

c10::intrusive_ptr<BooleanColumns> DatasetClass::booleans_fn() const {
  auto names = select_columns(*storage_, [](const std::string&, const torch::Tensor& t) {
    return t.scalar_type() == torch::kBool;
  });
  auto sc = stack_column(*storage_, names, len(), torch::kBool);
  return BooleanColumns::create(std::move(sc.names), std::move(sc.data), std::move(sc.null_mask));
}

std::string DatasetClass::__str__() const {
  const int64_t n = len();
  const auto ncols = storage_->tensors.size() + storage_->strings.size();
  if (n == 0 || ncols == 0) return "Empty Dataset";

  constexpr int64_t HEAD = 5;
  constexpr int64_t TAIL = 5;
  const bool truncated = n > HEAD + TAIL;

  std::vector<std::string> col_names;
  for (const auto& [name, _] : storage_->tensors) col_names.push_back(name);
  for (const auto& [name, _] : storage_->strings) col_names.push_back(name);

  auto row_indices = [&]() {
    std::vector<int64_t> idx;
    if (truncated) {
      for (int64_t i = 0; i < HEAD; ++i) idx.push_back(i);
      idx.push_back(-1);
      for (int64_t i = n - TAIL; i < n; ++i) idx.push_back(i);
    } else {
      for (int64_t i = 0; i < n; ++i) idx.push_back(i);
    }
    return idx;
  }();

  auto fmt_cell = [&](const std::string& col, int64_t row) -> std::string {
    auto ti = storage_->tensors.find(col);
    if (ti != storage_->tensors.end()) {
      const auto& t = ti->second;
      if (t.scalar_type() == torch::kBool) return t[row].item<bool>() ? "True" : "False";
      if (t.scalar_type() == torch::kInt64) return std::to_string(t[row].item<int64_t>());
      if (t.scalar_type() == torch::kInt32) return std::to_string(t[row].item<int32_t>());
      std::ostringstream v;
      v << std::fixed << std::setprecision(6) << t[row].item<double>();
      auto s = v.str();
      auto dot = s.find('.');
      if (dot != std::string::npos) {
        auto last = s.find_last_not_of('0');
        if (last != std::string::npos && last > dot) s.erase(last + 1);
        else if (last == dot) s.erase(dot + 2);
      }
      return s;
    }
    auto si = storage_->strings.find(col);
    if (si != storage_->strings.end()) return si->second->get(row);
    return "";
  };

  std::vector<std::vector<std::string>> cells(col_names.size());
  for (size_t c = 0; c < col_names.size(); ++c) {
    for (auto idx : row_indices) {
      if (idx == -1) cells[c].push_back("...");
      else cells[c].push_back(fmt_cell(col_names[c], idx));
    }
  }

  std::string idx_label;
  size_t idx_width = 0;
  for (auto idx : row_indices) {
    auto s = (idx == -1) ? "..." : std::to_string(idx);
    idx_width = std::max(idx_width, s.size());
  }

  std::vector<size_t> col_widths(col_names.size());
  for (size_t c = 0; c < col_names.size(); ++c) {
    col_widths[c] = col_names[c].size();
    for (const auto& cell : cells[c])
      col_widths[c] = std::max(col_widths[c], cell.size());
  }

  auto rpad = [](const std::string& s, size_t w) {
    return s.size() >= w ? s : s + std::string(w - s.size(), ' ');
  };
  auto lpad = [](const std::string& s, size_t w) {
    return s.size() >= w ? s : std::string(w - s.size(), ' ') + s;
  };

  std::ostringstream os;

  os << std::string(idx_width, ' ');
  for (size_t c = 0; c < col_names.size(); ++c)
    os << "  " << rpad(col_names[c], col_widths[c]);
  os << "\n";

  for (size_t r = 0; r < row_indices.size(); ++r) {
    auto idx_str = (row_indices[r] == -1) ? "..." : std::to_string(row_indices[r]);
    os << lpad(idx_str, idx_width);
    for (size_t c = 0; c < col_names.size(); ++c)
      os << "  " << rpad(cells[c][r], col_widths[c]);
    os << "\n";
  }

  if (truncated)
    os << "\n[" << n << " rows x " << ncols << " columns]";

  return os.str();
}

void DatasetClass::show() const {
  std::cout << __str__() << std::endl;
}
