#include "string_column.h"
#include "dataset_validation.h"
#include "typed_columns.h"
#include "tokenizer.h"
#include <cstring>
#include <limits>
#include <regex>
#include <sstream>
#include <stdexcept>
#include <unordered_map>

c10::intrusive_ptr<StringColumn> StringColumn::from_raw(
    torch::Tensor offsets, torch::Tensor data) {
  ifed_data::check_tensor(offsets);
  ifed_data::check_tensor(data);
  TORCH_CHECK(offsets.dtype() == torch::kInt64,
              "StringColumn offsets must be int64");
  TORCH_CHECK(data.dtype() == torch::kUInt8,
              "StringColumn data must be uint8");
  TORCH_CHECK(offsets.dim() == 1 && offsets.size(0) >= 1,
              "StringColumn offsets must be 1-D with at least 1 element");
  TORCH_CHECK(data.dim() == 1,
              "StringColumn data must be 1-D");

  offsets = offsets.contiguous();
  data = data.contiguous();

  const auto* o = offsets.data_ptr<int64_t>();
  const int64_t n = offsets.size(0) - 1;
  const int64_t data_len = data.size(0);
  TORCH_CHECK(o[0] >= 0, "StringColumn offsets[0] must be non-negative");
  for (int64_t i = 0; i < n; ++i) {
    TORCH_CHECK(o[i + 1] >= o[i],
                "StringColumn offsets must be monotonically non-decreasing");
  }
  TORCH_CHECK(o[n] <= data_len,
              "StringColumn offsets exceed data length");

  auto starts = torch::empty({n}, torch::kInt64);
  auto lengths = torch::empty({n}, torch::kInt64);
  auto* st = starts.data_ptr<int64_t>();
  auto* ln = lengths.data_ptr<int64_t>();
  for (int64_t i = 0; i < n; ++i) {
    st[i] = o[i];
    ln[i] = o[i + 1] - o[i];
  }
  return make_view(std::move(starts), std::move(lengths), std::move(data));
}

c10::intrusive_ptr<StringColumn> StringColumn::make_view(
    torch::Tensor starts, torch::Tensor lengths, torch::Tensor data, torch::Tensor null_mask) {
  auto col = c10::make_intrusive<StringColumn>();
  col->starts_ = std::move(starts);
  col->lengths_ = std::move(lengths);
  col->data_ = std::move(data);
  col->data_extent_ = col->data_.size(0);
  col->null_mask_ = std::move(null_mask);
  return col;
}

int64_t StringColumn::len() const {
  ifed_data::check_tensor(data_);
  TORCH_CHECK(data_.scalar_type() == torch::kUInt8 && data_.dim() == 1 &&
              data_.is_contiguous() && data_.size(0) >= data_extent_,
              "DATASET_STRING_STORAGE_INVALID: String byte buffer no longer matches its offsets.");
  if (null_mask_.defined()) {
    ifed_data::check_mask(null_mask_, starts_.size(0));
    TORCH_CHECK(null_mask_.is_contiguous(), "DATASET_MASK_INVALID: Stored null masks must be contiguous.");
  }
  return starts_.size(0);
}

std::optional<std::string> StringColumn::get(int64_t index) const {
  const int64_t n = len();
  TORCH_CHECK(index >= 0 && index < n,
              "StringColumn index out of range");
  if (null_at(index)) return std::nullopt;
  return value_at(index);
}

bool StringColumn::null_at(int64_t index) const {
  return null_mask_.defined() && null_mask_.data_ptr<bool>()[index];
}

std::string StringColumn::value_at(int64_t index) const {
  const auto* st = starts_.data_ptr<int64_t>();
  const auto* ln = lengths_.data_ptr<int64_t>();
  if (ln[index] == 0) return {};
  const auto* d = data_.data_ptr<uint8_t>();
  return std::string(reinterpret_cast<const char*>(d + st[index]),
                     static_cast<size_t>(ln[index]));
}

torch::Tensor StringColumn::is_null() const {
  const auto n = len();
  return null_mask_.defined() ? null_mask_.clone() : torch::zeros({n}, torch::kBool);
}

torch::Tensor StringColumn::null_mask() const {
  len();
  return null_mask_;
}

c10::intrusive_ptr<StringColumn> StringColumn::with_null_mask(torch::Tensor mask) const {
  ifed_data::check_mask(mask, len());
  return make_view(starts_, lengths_, data_, mask.contiguous());
}

torch::Tensor StringColumn::eq(const std::string& value) const {
  const int64_t n = len();
  auto result = torch::empty({n}, torch::kBool);
  auto* out = result.data_ptr<bool>();
  const auto* st = starts_.data_ptr<int64_t>();
  const auto* ln = lengths_.data_ptr<int64_t>();
  const auto* d = data_.data_ptr<uint8_t>();
  const int64_t vlen = static_cast<int64_t>(value.size());
  for (int64_t i = 0; i < n; ++i) {
    const int64_t slen = ln[i];
    out[i] = !null_at(i) && (slen == vlen) &&
             (slen == 0 || std::memcmp(d + st[i], value.data(), slen) == 0);
  }
  return result;
}

torch::Tensor StringColumn::contains(const std::string& substring) const {
  const int64_t n = len();
  auto result = torch::empty({n}, torch::kBool);
  auto* out = result.data_ptr<bool>();
  for (int64_t i = 0; i < n; ++i) {
    out[i] = !null_at(i) && value_at(i).find(substring) != std::string::npos;
  }
  return result;
}

torch::Tensor StringColumn::starts_with(const std::string& prefix) const {
  const int64_t n = len();
  auto result = torch::empty({n}, torch::kBool);
  auto* out = result.data_ptr<bool>();
  const auto* st = starts_.data_ptr<int64_t>();
  const auto* ln = lengths_.data_ptr<int64_t>();
  const auto* d = data_.data_ptr<uint8_t>();
  const int64_t plen = static_cast<int64_t>(prefix.size());
  for (int64_t i = 0; i < n; ++i) {
    const int64_t slen = ln[i];
    out[i] = !null_at(i) && (slen >= plen) &&
             (plen == 0 || std::memcmp(d + st[i], prefix.data(), plen) == 0);
  }
  return result;
}

c10::List<std::string> StringColumn::unique(int64_t min_count) const {
  const int64_t n = len();
  std::unordered_map<std::string, int64_t> counts;
  for (int64_t i = 0; i < n; ++i) {
    if (!null_at(i)) counts[value_at(i)]++;
  }
  std::vector<std::string> result;
  for (const auto& [val, cnt] : counts) {
    if (cnt >= min_count) result.push_back(val);
  }
  std::sort(result.begin(), result.end());
  c10::List<std::string> out;
  for (const auto& s : result) out.push_back(s);
  return out;
}

torch::Tensor StringColumn::match(const std::string& pattern) const {
  const std::regex re(pattern);
  const int64_t n = len();
  auto result = torch::empty({n}, torch::kBool);
  auto* out = result.data_ptr<bool>();
  for (int64_t i = 0; i < n; ++i) {
    out[i] = !null_at(i) && std::regex_search(value_at(i), re);
  }
  return result;
}

c10::intrusive_ptr<IntegerColumn> StringColumn::hash() const {
  constexpr uint64_t FNV_OFFSET = 14695981039346656037ULL;
  constexpr uint64_t FNV_PRIME = 1099511628211ULL;
  const int64_t n = len();
  auto result = torch::empty({n}, torch::kInt64);
  auto* out = result.data_ptr<int64_t>();
  const auto* st = starts_.data_ptr<int64_t>();
  const auto* ln = lengths_.data_ptr<int64_t>();
  const auto* d = data_.data_ptr<uint8_t>();
  for (int64_t i = 0; i < n; ++i) {
    if (null_at(i)) { out[i] = 0; continue; }
    uint64_t h = FNV_OFFSET;
    const int64_t end = st[i] + ln[i];
    for (int64_t j = st[i]; j < end; ++j) {
      h ^= d[j];
      h *= FNV_PRIME;
    }
    out[i] = static_cast<int64_t>(h);
  }
  return IntegerColumn::create("hash", result, null_mask_);
}

c10::intrusive_ptr<CategoricalColumn> StringColumn::to_categorical(
    const std::vector<std::string>& vocab) const {
  // 0 = UNK, 1 = NULL, 2+ = known categories
  std::unordered_map<std::string, int64_t> lookup;
  for (int64_t i = 0; i < static_cast<int64_t>(vocab.size()); ++i) {
    lookup.emplace(vocab[i], i + 2);
  }
  const int64_t n = len();
  auto data = torch::empty({n}, torch::kInt64);
  auto null_mask = torch::empty({n}, torch::kBool);
  auto* out = data.data_ptr<int64_t>();
  auto* nm = null_mask.data_ptr<bool>();
  bool has_any_null = false;
  for (int64_t i = 0; i < n; ++i) {
    if (null_at(i)) {
      out[i] = 1;
      nm[i] = true;
      has_any_null = true;
    } else {
      const auto it = lookup.find(value_at(i));
      out[i] = (it != lookup.end()) ? it->second : 0;
      nm[i] = false;
    }
  }
  return CategoricalColumn::create("", data, has_any_null ? null_mask : torch::Tensor());
}

std::tuple<torch::Tensor, torch::Tensor> StringColumn::tokenize(
    const c10::intrusive_ptr<Tokenizer>& tok, bool add_special_tokens) const {
  TORCH_CHECK(tok, "StringColumn::tokenize requires a Tokenizer");
  const int64_t n = len();
  std::vector<std::string> rows;
  rows.reserve(n);
  for (int64_t i = 0; i < n; ++i) rows.push_back(null_at(i) ? "" : value_at(i));
  return tok->tokenize_with_nulls(std::move(rows), add_special_tokens, null_mask_);
}

std::string StringColumn::__str__() const {
  const int64_t n = len();
  constexpr int64_t HEAD = 5;
  constexpr int64_t TAIL = 5;
  const bool truncated = n > HEAD + TAIL;

  const size_t idx_width = std::to_string(n - 1).size();

  std::vector<int64_t> row_indices;
  if (truncated) {
    for (int64_t i = 0; i < HEAD; ++i) row_indices.push_back(i);
    row_indices.push_back(-1);
    for (int64_t i = n - TAIL; i < n; ++i) row_indices.push_back(i);
  } else {
    for (int64_t i = 0; i < n; ++i) row_indices.push_back(i);
  }

  auto lpad = [](const std::string& s, size_t w) {
    return s.size() >= w ? s : std::string(w - s.size(), ' ') + s;
  };

  std::ostringstream os;
  for (auto idx : row_indices) {
    auto idx_str = (idx == -1) ? "" : std::to_string(idx);
    auto val = (idx == -1) ? "..." : get(idx).value_or("<null>");
    os << lpad(idx_str, idx_width) << "    " << val << "\n";
  }
  if (truncated)
    os << "Length: " << n << ", dtype: string";
  else
    os << "dtype: string";
  return os.str();
}

void StringColumn::show() const {
  std::cout << __str__() << std::endl;
}

c10::intrusive_ptr<StringColumn> StringColumn::gather(const std::vector<int64_t>& idx) const {
  const int64_t n = len();
  for (const auto row : idx) ifed_data::check_index(row, n);
  const int64_t m = static_cast<int64_t>(idx.size());
  auto starts = torch::empty({m}, torch::kInt64);
  auto lengths = torch::empty({m}, torch::kInt64);
  auto nulls = torch::empty({m}, torch::kBool);
  auto* nm = nulls.data_ptr<bool>();
  auto* st = starts.data_ptr<int64_t>();
  auto* ln = lengths.data_ptr<int64_t>();
  const auto* ps = starts_.data_ptr<int64_t>();
  const auto* pl = lengths_.data_ptr<int64_t>();
  for (int64_t i = 0; i < m; ++i) {
    const int64_t row = idx[i];
    nm[i] = row < 0 || null_at(row);
    if (row >= 0) {
      st[i] = ps[row];
      ln[i] = pl[row];
    } else {
      st[i] = 0;
      ln[i] = 0;
    }
  }
  return make_view(std::move(starts), std::move(lengths), data_, std::move(nulls));
}

c10::intrusive_ptr<StringColumn> StringColumn::gather_with_fallback(
    const std::vector<int64_t>& idx, const StringColumn& fallback,
    const std::vector<int64_t>& fallback_idx) const {
  TORCH_CHECK(idx.size() == fallback_idx.size(),
              "DATASET_INDEX_INVALID: Gather index lengths must match.");
  const auto n = len();
  const auto fallback_n = fallback.len();
  bool has_left = false, has_right = false;
  for (size_t i = 0; i < idx.size(); ++i) {
    ifed_data::check_index(idx[i], n);
    ifed_data::check_index(fallback_idx[i], fallback_n);
    has_left = has_left || idx[i] >= 0;
    has_right = has_right || (idx[i] < 0 && fallback_idx[i] >= 0);
  }
  if (!has_right) return gather(idx);
  if (!has_left) return fallback.gather(fallback_idx);

  const int64_t count = static_cast<int64_t>(idx.size());
  auto starts = torch::empty({count}, torch::kInt64);
  auto lengths = torch::empty({count}, torch::kInt64);
  auto nulls = torch::empty({count}, torch::kBool);
  auto* nm = nulls.data_ptr<bool>();
  auto* st = starts.data_ptr<int64_t>();
  auto* ln = lengths.data_ptr<int64_t>();
  int64_t bytes = 0;
  for (int64_t i = 0; i < count; ++i) {
    const auto& source = idx[i] >= 0 ? *this : fallback;
    const auto row = idx[i] >= 0 ? idx[i] : fallback_idx[i];
    nm[i] = row < 0 || source.null_at(row);
    st[i] = bytes;
    ln[i] = row < 0 ? 0 : source.lengths_.data_ptr<int64_t>()[row];
    TORCH_CHECK(ln[i] <= std::numeric_limits<int64_t>::max() - bytes,
                "DATASET_JOIN_SIZE_INVALID: Joined string data exceeds the supported size.");
    bytes += ln[i];
  }
  auto data = torch::empty({bytes}, torch::kUInt8);
  auto* out = data.data_ptr<uint8_t>();
  for (int64_t i = 0; i < count; ++i) {
    if (ln[i] == 0) continue;
    const auto& source = idx[i] >= 0 ? *this : fallback;
    const auto row = idx[i] >= 0 ? idx[i] : fallback_idx[i];
    const auto offset = source.starts_.data_ptr<int64_t>()[row];
    std::memcpy(out + st[i], source.data_.data_ptr<uint8_t>() + offset, ln[i]);
  }
  return make_view(std::move(starts), std::move(lengths), std::move(data), std::move(nulls));
}

c10::intrusive_ptr<StringColumn> StringColumn::filter(torch::Tensor mask) const {
  const int64_t n = len();
  ifed_data::check_mask(mask, n);
  mask = mask.contiguous();
  const auto* m = mask.data_ptr<bool>();
  std::vector<int64_t> idx;
  for (int64_t i = 0; i < n; ++i) {
    if (m[i]) idx.push_back(i);
  }
  return gather(idx);
}
