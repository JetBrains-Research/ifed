#include "string_column.h"
#include "typed_columns.h"
#include <cstring>
#include <regex>
#include <sstream>
#include <stdexcept>
#include <unordered_map>

c10::intrusive_ptr<StringColumn> StringColumn::from_raw(
    torch::Tensor offsets, torch::Tensor data) {
  TORCH_CHECK(offsets.dtype() == torch::kInt64,
              "StringColumn offsets must be int64");
  TORCH_CHECK(data.dtype() == torch::kUInt8,
              "StringColumn data must be uint8");
  TORCH_CHECK(offsets.dim() == 1 && offsets.size(0) >= 1,
              "StringColumn offsets must be 1-D with at least 1 element");
  TORCH_CHECK(data.dim() == 1,
              "StringColumn data must be 1-D");

  offsets = offsets.contiguous().cpu();
  data = data.contiguous().cpu();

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

  auto col = c10::make_intrusive<StringColumn>();
  col->offsets_ = std::move(offsets);
  col->data_ = std::move(data);
  return col;
}

int64_t StringColumn::len() const {
  return offsets_.size(0) - 1;
}

std::string StringColumn::get(int64_t index) const {
  const int64_t n = len();
  TORCH_CHECK(index >= 0 && index < n,
              "StringColumn index out of range");
  const auto* o = offsets_.data_ptr<int64_t>();
  const auto* d = data_.data_ptr<uint8_t>();
  const int64_t start = o[index];
  const int64_t end = o[index + 1];
  return std::string(reinterpret_cast<const char*>(d + start),
                     static_cast<size_t>(end - start));
}

torch::Tensor StringColumn::eq(const std::string& value) const {
  const int64_t n = len();
  auto result = torch::empty({n}, torch::kBool);
  auto* out = result.data_ptr<bool>();
  const auto* o = offsets_.data_ptr<int64_t>();
  const auto* d = data_.data_ptr<uint8_t>();
  const int64_t vlen = static_cast<int64_t>(value.size());
  for (int64_t i = 0; i < n; ++i) {
    const int64_t slen = o[i + 1] - o[i];
    out[i] = (slen == vlen) &&
             (slen == 0 || std::memcmp(d + o[i], value.data(), slen) == 0);
  }
  return result;
}

torch::Tensor StringColumn::contains(const std::string& substring) const {
  const int64_t n = len();
  auto result = torch::empty({n}, torch::kBool);
  auto* out = result.data_ptr<bool>();
  for (int64_t i = 0; i < n; ++i) {
    out[i] = get(i).find(substring) != std::string::npos;
  }
  return result;
}

torch::Tensor StringColumn::starts_with(const std::string& prefix) const {
  const int64_t n = len();
  auto result = torch::empty({n}, torch::kBool);
  auto* out = result.data_ptr<bool>();
  const auto* o = offsets_.data_ptr<int64_t>();
  const auto* d = data_.data_ptr<uint8_t>();
  const int64_t plen = static_cast<int64_t>(prefix.size());
  for (int64_t i = 0; i < n; ++i) {
    const int64_t slen = o[i + 1] - o[i];
    out[i] = (slen >= plen) &&
             (plen == 0 || std::memcmp(d + o[i], prefix.data(), plen) == 0);
  }
  return result;
}

c10::List<std::string> StringColumn::unique(int64_t min_count) const {
  const int64_t n = len();
  std::unordered_map<std::string, int64_t> counts;
  for (int64_t i = 0; i < n; ++i) {
    auto s = get(i);
    if (!s.empty()) counts[s]++;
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
    out[i] = std::regex_search(get(i), re);
  }
  return result;
}

c10::intrusive_ptr<IntegerColumn> StringColumn::hash() const {
  constexpr uint64_t FNV_OFFSET = 14695981039346656037ULL;
  constexpr uint64_t FNV_PRIME = 1099511628211ULL;
  const int64_t n = len();
  auto result = torch::empty({n}, torch::kInt64);
  auto* out = result.data_ptr<int64_t>();
  const auto* o = offsets_.data_ptr<int64_t>();
  const auto* d = data_.data_ptr<uint8_t>();
  for (int64_t i = 0; i < n; ++i) {
    uint64_t h = FNV_OFFSET;
    for (int64_t j = o[i]; j < o[i + 1]; ++j) {
      h ^= d[j];
      h *= FNV_PRIME;
    }
    out[i] = static_cast<int64_t>(h);
  }
  return IntegerColumn::create("hash", result);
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
    const auto s = get(i);
    if (s.empty()) {
      out[i] = 1;
      nm[i] = true;
      has_any_null = true;
    } else {
      const auto it = lookup.find(s);
      out[i] = (it != lookup.end()) ? it->second : 0;
      nm[i] = false;
    }
  }
  return CategoricalColumn::create("", data, has_any_null ? null_mask : torch::Tensor());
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
    auto val = (idx == -1) ? "..." : get(idx);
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
  const auto* o = offsets_.data_ptr<int64_t>();
  const auto* d = data_.data_ptr<uint8_t>();
  std::vector<int64_t> new_offsets;
  new_offsets.reserve(idx.size() + 1);
  new_offsets.push_back(0);
  std::vector<uint8_t> new_data;
  for (const int64_t row : idx) {
    if (row >= 0) {
      new_data.insert(new_data.end(), d + o[row], d + o[row + 1]);
    }
    new_offsets.push_back(static_cast<int64_t>(new_data.size()));
  }
  auto off_tensor = torch::tensor(new_offsets, torch::kInt64);
  auto dat_tensor = new_data.empty()
      ? torch::empty({0}, torch::kUInt8)
      : torch::from_blob(
            new_data.data(), {static_cast<int64_t>(new_data.size())},
            torch::kUInt8).clone();
  return StringColumn::from_raw(std::move(off_tensor), std::move(dat_tensor));
}

c10::intrusive_ptr<StringColumn> StringColumn::filter(torch::Tensor mask) const {
  mask = mask.contiguous().cpu();
  TORCH_CHECK(mask.dtype() == torch::kBool,
              "StringColumn filter mask must be bool");
  const int64_t n = len();
  TORCH_CHECK(mask.size(0) == n,
              "StringColumn filter mask length mismatch");
  const auto* m = mask.data_ptr<bool>();
  std::vector<int64_t> idx;
  for (int64_t i = 0; i < n; ++i) {
    if (m[i]) idx.push_back(i);
  }
  return gather(idx);
}
