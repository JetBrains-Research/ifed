#include "dataset_class.h"
#include <functional>
#include <iostream>
#include <stdexcept>

namespace {

void require(bool condition) {
  if (!condition) throw std::runtime_error("Dataset test assertion failed");
}

void rejects(const std::function<void()>& call, const std::string& reason) {
  try {
    call();
  } catch (const std::exception& error) {
    require(std::string(error.what()).find(reason) != std::string::npos);
    return;
  }
  throw std::runtime_error("Expected dataset validation failure");
}

c10::intrusive_ptr<StringColumn> strings() {
  return StringColumn::from_raw(torch::tensor({0, 1, 2}, torch::kLong),
                                torch::tensor({97, 98}, torch::kUInt8));
}

c10::intrusive_ptr<DatasetClass> dataset(torch::Tensor key, torch::Tensor mask = {}) {
  c10::Dict<std::string, torch::Tensor> tensors, masks;
  tensors.insert("key", key);
  if (mask.defined()) masks.insert("key", mask);
  c10::Dict<std::string, c10::intrusive_ptr<StringColumn>> text;
  return DatasetClass::create(tensors, text, masks);
}

void test_column_fields() {
  auto data = torch::tensor({1.f, 2.f, 3.f, 4.f}).reshape({2, 2});
  auto mask = torch::tensor({false, true});
  auto columns = FloatColumns::create({{"a", data, mask},
                                       {"b", torch::tensor({10.f, 20.f}), {}}}, 2, torch::kFloat);
  require(torch::equal(columns->get("a")->value(), data));
  require(torch::equal(columns->get("b")->value(), torch::tensor({10.f, 20.f})));
  require(torch::equal(columns->is_null(), torch::tensor({false, false, false, true, true, false}).reshape({2, 3})));
  require(columns->get("a")->max() == 2.);
  auto empty = columns->select(c10::List<std::string>())->filter(torch::tensor({true, false}));
  require(empty->len() == 1 && empty->value().size(1) == 0);
  rejects([&] { columns->select({"a", "a"}); }, "DATASET_COLUMN_DUPLICATE");
  auto zero_rows = FloatColumns::create({{"a", torch::empty({0, 2, 3}), {}}}, 0, torch::kFloat);
  require(zero_rows->value().size(1) == 6);
  mask.resize_({1});
  rejects([&] { columns->is_null(); }, "DATASET_MASK_INVALID");
  mask.resize_({2});
  mask.zero_();
  data.storage().set_nbytes(0);
  rejects([&] { columns->value(); }, "DATASET_STORAGE_INVALID");
  rejects([&] { columns->get("a"); }, "DATASET_STORAGE_INVALID");
}

void test_string_nulls() {
  auto raw = StringColumn::from_raw(torch::tensor({0, 0, 0, 1}, torch::kLong),
                                    torch::tensor({97}, torch::kUInt8));
  auto mask = torch::tensor({true, false, false});
  auto col = raw->with_null_mask(mask);
  require(raw->get(0) == "" && !col->get(0).has_value() && col->get(1) == "");
  require(torch::equal(col->eq(""), torch::tensor({false, true, false})));
  require(torch::equal(col->hash()->is_null(), mask));
  require(torch::equal(col->to_categorical({"", "a"})->value(), torch::tensor({1, 2, 3}, torch::kLong)));
  auto selected = col->gather({1, -1, 0, 2});
  require(torch::equal(selected->is_null(), torch::tensor({false, true, true, false})));
  mask.resize_({1});
  rejects([&] { col->get(0); }, "DATASET_MASK_INVALID");
  rejects([&] { col->hash(); }, "DATASET_MASK_INVALID");
  rejects([&] { col->gather({0}); }, "DATASET_MASK_INVALID");
}

void test_joins() {
  auto left = dataset(torch::tensor({0, 0, 2}, torch::kLong), torch::tensor({true, false, false}));
  auto right = dataset(torch::tensor({0, 3, 0}, torch::kLong), torch::tensor({false, false, true}));
  auto joined = left->join(right, "key", "outer");
  require(torch::equal(joined->values().at("key"), torch::tensor({0, 0, 2, 3, 0}, torch::kLong)));
  require(torch::equal(joined->storage()->null_masks.at("key"), torch::tensor({true, false, false, false, true})));
  auto duplicate = dataset(torch::tensor({3, 3}, torch::kLong));
  rejects([&] { left->join(duplicate, "key", "inner"); }, "DATASET_JOIN_DUPLICATE_KEY");

  c10::Dict<std::string, torch::Tensor> tensors, masks;
  c10::Dict<std::string, c10::intrusive_ptr<StringColumn>> text;
  text.insert("key", strings());
  text.insert("text", strings());
  masks.insert("key", torch::tensor({false, true}));
  masks.insert("text", torch::tensor({true, false}));
  auto text_left = DatasetClass::create(tensors, text, masks);
  auto text_right = DatasetClass::create(tensors, text);
  auto result = text_left->join(text_right, "key", "outer");
  require(result->len() == 3);
  require(result->string_col("key")->get(0) == "a");
  require(!result->string_col("key")->get(1).has_value());
  require(result->string_col("key")->get(2) == "b");
  require(torch::equal(result->storage()->null_masks.at("key"), torch::tensor({false, true, false})));
  require(torch::equal(result->storage()->null_masks.at("text"), torch::tensor({true, false, true})));
  require(torch::equal(result->storage()->null_masks.at("text_right"), torch::tensor({false, true, false})));

  auto col = strings();
  auto merged = col->gather_with_fallback({1, -1, -1}, *col, {0, 0, -1});
  require(merged->get(0) == "b" && merged->get(1) == "a" && !merged->get(2).has_value());
  require(col->gather_with_fallback({-1}, *col, {1})->get(0) == "b");
  require(col->gather_with_fallback({0}, *col, {-1})->get(0) == "a");
  rejects([&] { col->gather_with_fallback({0}, *col, {}); }, "DATASET_INDEX_INVALID");
  rejects([&] { col->gather_with_fallback({-1}, *col, {2}); }, "DATASET_INDEX_INVALID");
}

}  // namespace

int main() {
  try {
    test_joins();
    test_string_nulls();
    test_column_fields();
    auto col = strings();
    for (const int64_t index : {-2, 2, 1000000}) {
      rejects([&] { col->gather({index}); }, "DATASET_INDEX_INVALID");
    }
    auto gathered = col->gather({1, -1, 0});
    require(gathered->get(0) == "b" && !gathered->get(1).has_value() && gathered->get(2) == "a");
    require(col->gather({})->len() == 0);
    rejects([&] { col->filter(torch::empty({2, 0}, torch::kBool)); }, "DATASET_MASK_INVALID");
    rejects([&] { col->filter(torch::zeros({2, 2}, torch::kBool)); }, "DATASET_MASK_INVALID");

    auto bytes = torch::tensor({97, 98}, torch::kUInt8);
    auto aliased = StringColumn::from_raw(torch::tensor({0, 1, 2}, torch::kLong), bytes);
    bytes.resize_({0});
    rejects([&] { aliased->get(0); }, "DATASET_STRING_STORAGE_INVALID");
    rejects([&] { aliased->hash(); }, "DATASET_STRING_STORAGE_INVALID");

    auto key = torch::arange(2, torch::kLong);
    auto mask = torch::zeros({2}, torch::kBool);
    auto left = dataset(key, mask);
    auto right = dataset(torch::arange(2, torch::kLong));
    mask.resize_({1});
    rejects([&] { left->join(right, "key", "inner"); }, "DATASET_MASK_INVALID");
    mask.resize_({2});
    mask.zero_();
    require(left->join(right, "key", "inner")->len() == 2);
    key.resize_({2, 1});
    rejects([&] { left->join(right, "key", "inner"); }, "DATASET_JOIN_KEY_INVALID");

    c10::Dict<std::string, torch::Tensor> tensors;
    c10::Dict<std::string, c10::intrusive_ptr<StringColumn>> text;
    tensors.insert("key", torch::arange(3, torch::kLong));
    text.insert("text", strings());
    rejects([&] { DatasetClass::create(tensors, text); }, "DATASET_ROW_COUNT_MISMATCH");
    auto empty = StringColumn::from_raw(torch::tensor({0, 0}, torch::kLong), torch::empty({0}, torch::kUInt8));
    require(empty->get(0) == "");
    require(empty->hash()->len() == 1);
    require(strings()->filter(torch::tensor({true, false}, torch::kBool))->get(0) == "a");
    std::cout << "Dataset boundary checks passed\n";
    return 0;
  } catch (const std::exception& error) {
    std::cerr << error.what() << '\n';
    return 1;
  }
}
