#include "dataset_class.h"
#include "dataset_validation.h"
#include <functional>
#include <iomanip>
#include <limits>
#include <type_traits>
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
    ifed_data::check_tensor(entry.value());
    ds->storage_->tensors[entry.key()] = entry.value().contiguous();
  }
  for (const auto& entry : strings) {
    ds->storage_->strings[entry.key()] = entry.value();
  }
  for (const auto& entry : null_masks) {
    ifed_data::check_tensor(entry.value());
    ds->storage_->null_masks[entry.key()] = entry.value().contiguous();
  }
  for (const auto& name : categorical_columns) {
    ds->storage_->categoricals.insert(name);
  }
  ds->validate();
  return ds;
}

void DatasetClass::validate() const {
  int64_t rows = -1;
  auto check_rows = [&](int64_t count) {
    if (rows < 0) rows = count;
    TORCH_CHECK(rows == count, "DATASET_ROW_COUNT_MISMATCH: Dataset columns have inconsistent row counts.");
  };
  for (const auto& [name, tensor] : storage_->tensors) {
    ifed_data::check_tensor(tensor);
    TORCH_CHECK(tensor.dim() >= 1 && tensor.is_contiguous(),
                "DATASET_TENSOR_INVALID: Dataset columns must be contiguous tensors with a row dimension.");
    const auto type = tensor.scalar_type();
    TORCH_CHECK(type == torch::kFloat16 || type == torch::kBFloat16 || type == torch::kFloat32 ||
                type == torch::kFloat64 || type == torch::kInt8 || type == torch::kInt16 ||
                type == torch::kInt32 || type == torch::kInt64 || type == torch::kUInt8 || type == torch::kBool,
                "DATASET_DTYPE_INVALID: Unsupported dataset column dtype.");
    TORCH_CHECK(storage_->strings.count(name) == 0,
                "DATASET_METADATA_INVALID: Column names must be unique across column types.");
    check_rows(tensor.size(0));
  }
  for (const auto& [name, column] : storage_->strings) {
    TORCH_CHECK(column, "DATASET_TENSOR_INVALID: String column is missing.");
    check_rows(column->len());
  }
  for (const auto& [name, mask] : storage_->null_masks) {
    TORCH_CHECK(storage_->tensors.count(name) || storage_->strings.count(name),
                "DATASET_METADATA_INVALID: Null mask has no corresponding column.");
    ifed_data::check_mask(mask, rows);
    TORCH_CHECK(mask.is_contiguous(), "DATASET_MASK_INVALID: Stored null masks must be contiguous.");
  }
  for (const auto& name : storage_->categoricals) {
    const auto it = storage_->tensors.find(name);
    TORCH_CHECK(it != storage_->tensors.end() && it->second.scalar_type() == torch::kInt64,
                "DATASET_METADATA_INVALID: Categorical metadata requires an int64 column.");
  }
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
  validate();
  ifed_data::check_mask(mask, len());
  mask = mask.contiguous();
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
  TORCH_CHECK(other, "DATASET_INVALID: Join requires two datasets.");
  validate();
  other->validate();
  TORCH_CHECK(how == "inner" || how == "left" || how == "right" || how == "outer",
              "DATASET_JOIN_MODE_INVALID: Unsupported join mode.");

  const bool left_tensor = storage_->tensors.count(left_on) > 0;
  const bool right_tensor = other->storage_->tensors.count(right_on) > 0;
  TORCH_CHECK((left_tensor || storage_->strings.count(left_on)) &&
              (right_tensor || other->storage_->strings.count(right_on)),
              "DATASET_JOIN_KEY_INVALID: Join key is missing.");
  TORCH_CHECK(left_tensor == right_tensor &&
              storage_->categoricals.count(left_on) == other->storage_->categoricals.count(right_on),
              "DATASET_JOIN_KEY_INVALID: Join keys must have matching column types.");
  if (left_tensor) {
    for (const auto& key : {storage_->tensors.at(left_on), other->storage_->tensors.at(right_on)}) {
      TORCH_CHECK(key.scalar_type() == torch::kInt64 && key.dim() == 1,
                  "DATASET_JOIN_KEY_INVALID: Integer join keys must be one-dimensional int64 tensors.");
    }
  }

  const bool coalesce_key = left_on == right_on;
  std::unordered_set<std::string> output_names;
  for (const auto& [name, _] : storage_->tensors) output_names.insert(name);
  for (const auto& [name, _] : storage_->strings) output_names.insert(name);
  std::unordered_map<std::string, std::string> right_names;
  auto add_right_name = [&](const std::string& name) {
    if (coalesce_key && name == right_on) return;
    auto output = (storage_->tensors.count(name) || storage_->strings.count(name)) ? name + "_right" : name;
    TORCH_CHECK(output_names.insert(output).second,
                "DATASET_JOIN_COLUMN_COLLISION: Join output column names conflict after suffixing.");
    right_names.emplace(name, std::move(output));
  };
  for (const auto& [name, _] : other->storage_->tensors) add_right_name(name);
  for (const auto& [name, _] : other->storage_->strings) add_right_name(name);

  const int64_t left_n = len();
  const int64_t right_n = other->len();
  TORCH_CHECK(left_n <= std::numeric_limits<int64_t>::max() - right_n,
              "DATASET_JOIN_SIZE_INVALID: Join output exceeds the supported row count.");
  auto null_data = [](const DatasetStorage& storage, const std::string& name) -> const uint8_t* {
    const auto it = storage.null_masks.find(name);
    return it == storage.null_masks.end() ? nullptr :
        reinterpret_cast<const uint8_t*>(it->second.data_ptr<bool>());
  };
  const auto* left_null = null_data(*storage_, left_on);
  const auto* right_null = null_data(*other->storage_, right_on);
  std::vector<int64_t> left_idx, right_idx;
  std::vector<bool> right_matched(right_n, false);

  auto match_rows = [&](auto left_key, auto right_key) {
    using Key = std::decay_t<decltype(right_key(int64_t{}))>;
    std::unordered_map<Key, int64_t> lookup;
    lookup.reserve(right_n);
    for (int64_t i = 0; i < right_n; ++i) {
      if (right_null && right_null[i]) continue;
      TORCH_CHECK(lookup.emplace(right_key(i), i).second,
                  "DATASET_JOIN_DUPLICATE_KEY: Non-null right join keys must be unique.");
    }
    for (int64_t i = 0; i < left_n; ++i) {
      const auto it = (left_null && left_null[i]) ? lookup.end() : lookup.find(left_key(i));
      if (it != lookup.end()) {
        left_idx.push_back(i);
        right_idx.push_back(it->second);
        right_matched[it->second] = true;
      } else if (how == "left" || how == "outer") {
        left_idx.push_back(i);
        right_idx.push_back(-1);
      }
    }
  };
  if (left_tensor) {
    const auto* left_keys = storage_->tensors.at(left_on).data_ptr<int64_t>();
    const auto* right_keys = other->storage_->tensors.at(right_on).data_ptr<int64_t>();
    match_rows([&](int64_t row) { return left_keys[row]; },
               [&](int64_t row) { return right_keys[row]; });
  } else {
    const auto& left_keys = storage_->strings.at(left_on);
    const auto& right_keys = other->storage_->strings.at(right_on);
    match_rows([&](int64_t row) { return left_keys->get(row); },
               [&](int64_t row) { return right_keys->get(row); });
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
  for (int64_t i = 0; i < result_n; ++i) {
    ifed_data::check_index(left_idx[i], left_n);
    ifed_data::check_index(right_idx[i], right_n);
    TORCH_CHECK(left_idx[i] >= 0 || right_idx[i] >= 0,
                "DATASET_INDEX_INVALID: Join row has no source.");
  }

  auto gather_tensor = [&](const torch::Tensor& src, const std::vector<int64_t>& idx) {
    auto shape = src.sizes().vec();
    shape[0] = result_n;
    auto out = torch::zeros(shape, src.options());
    for (int64_t i = 0; i < result_n; ++i) {
      ifed_data::check_index(idx[i], src.size(0));
      if (idx[i] >= 0) out[i].copy_(src[idx[i]]);
    }
    return out;
  };
  auto gather_null = [&](const DatasetStorage& storage, const std::string& name,
                         const std::vector<int64_t>& idx, bool merged_key) {
    const auto* mask = null_data(storage, name);
    auto out = torch::empty({result_n}, torch::kBool);
    auto* values = out.data_ptr<bool>();
    bool any = false;
    for (int64_t i = 0; i < result_n; ++i) {
      if (idx[i] >= 0) values[i] = mask && mask[idx[i]];
      else if (merged_key) values[i] = right_null && right_null[right_idx[i]];
      else values[i] = true;
      any = any || values[i];
    }
    return any ? out : torch::Tensor();
  };

  c10::Dict<std::string, torch::Tensor> new_tensors, new_null_masks;
  c10::Dict<std::string, c10::intrusive_ptr<StringColumn>> new_strings;
  c10::List<std::string> cat_list;
  auto add_columns = [&](const DatasetStorage& storage, const std::vector<int64_t>& idx, bool is_right) {
    auto output_name = [&](const std::string& name) { return is_right ? right_names.at(name) : name; };
    for (const auto& [name, tensor] : storage.tensors) {
      if (is_right && !right_names.count(name)) continue;
      auto out = gather_tensor(tensor, idx);
      if (!is_right && coalesce_key && name == left_on) {
        const auto* right_values = other->storage_->tensors.at(right_on).data_ptr<int64_t>();
        auto* values = out.data_ptr<int64_t>();
        for (int64_t i = 0; i < result_n; ++i) {
          if (left_idx[i] < 0) values[i] = right_values[right_idx[i]];
        }
      }
      new_tensors.insert(output_name(name), out);
    }
    for (const auto& [name, column] : storage.strings) {
      if (is_right && !right_names.count(name)) continue;
      auto out = !is_right && coalesce_key && name == left_on
          ? column->gather_with_fallback(idx, *other->storage_->strings.at(right_on), right_idx)
          : column->gather(idx);
      new_strings.insert(output_name(name), out);
    }
    auto add_null = [&](const std::string& name) {
      if (is_right && !right_names.count(name)) return;
      auto mask = gather_null(storage, name, idx, !is_right && coalesce_key && name == left_on);
      if (mask.defined()) new_null_masks.insert(output_name(name), mask);
    };
    for (const auto& [name, _] : storage.tensors) add_null(name);
    for (const auto& [name, _] : storage.strings) add_null(name);
    for (const auto& name : storage.categoricals) {
      if (!is_right || right_names.count(name)) cat_list.push_back(output_name(name));
    }
  };
  add_columns(*storage_, left_idx, false);
  add_columns(*other->storage_, right_idx, true);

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
  auto sc = stack_column(*storage_, names, len(), torch::kLong);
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
  const int64_t ncols = static_cast<int64_t>(storage_->tensors.size() + storage_->strings.size());
  if (n == 0 || ncols == 0) return "Empty Dataset";

  std::vector<std::string> col_names;
  for (const auto& [name, _] : storage_->tensors) col_names.push_back(name);
  for (const auto& [name, _] : storage_->strings) col_names.push_back(name);

  return format_table(col_names, n, ncols, [&](int64_t row, int64_t col) -> std::string {
    const auto& name = col_names[col];
    auto ti = storage_->tensors.find(name);
    if (ti != storage_->tensors.end()) return fmt_scalar(ti->second[row]);
    auto si = storage_->strings.find(name);
    if (si != storage_->strings.end()) return si->second->get(row);
    return "";
  });
}

void DatasetClass::show() const {
  std::cout << __str__() << std::endl;
}
