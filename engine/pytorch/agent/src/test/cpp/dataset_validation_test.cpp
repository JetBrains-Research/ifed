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
  } catch (const c10::Error& error) {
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

}  // namespace

int main() {
  try {
    auto col = strings();
    for (const int64_t index : {-2, 2, 1000000}) {
      rejects([&] { col->gather({index}); }, "DATASET_INDEX_INVALID");
    }
    auto gathered = col->gather({1, -1, 0});
    require(gathered->get(0) == "b" && gathered->get(1).empty() && gathered->get(2) == "a");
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
    require(empty->get(0).empty());
    require(empty->hash()->len() == 1);
    require(strings()->filter(torch::tensor({true, false}, torch::kBool))->get(0) == "a");
    std::cout << "Dataset boundary checks passed\n";
    return 0;
  } catch (const std::exception& error) {
    std::cerr << error.what() << '\n';
    return 1;
  }
}
