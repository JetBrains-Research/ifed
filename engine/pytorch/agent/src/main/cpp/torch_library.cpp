#include "failure_detail.h"
#include "string_column.h"
#include "typed_columns.h"
#include "dataset_class.h"
#include "tokenizer.h"
#include <torch/library.h>

namespace {

// The common column methods live on the CRTP bases (SingularColumnBase /
// PluralColumnBase). torch infers a method's self type from the pointer's
// declaring class, so a base method pointer would register against the
// (unregistered) base — register via lambdas typed on the derived class instead.
template <class T>
void def_singular_common(torch::class_<T>& c) {
  c.def("tensor", [](const c10::intrusive_ptr<T>& s) { return s->value(); });
  c.def("len", [](const c10::intrusive_ptr<T>& s) { return s->len(); });
  c.def("is_null", [](const c10::intrusive_ptr<T>& s) { return s->is_null(); });
  c.def("name", [](const c10::intrusive_ptr<T>& s) { return s->name(); });
  c.def("show", [](const c10::intrusive_ptr<T>& s) { s->show(); });
  c.def("__str__", [](const c10::intrusive_ptr<T>& s) { return s->__str__(); });
}

template <class T>
void def_plural_common(torch::class_<T>& c) {
  c.def("tensors", [](const c10::intrusive_ptr<T>& s) { return s->value(); });
  c.def("len", [](const c10::intrusive_ptr<T>& s) { return s->len(); });
  c.def("is_null", [](const c10::intrusive_ptr<T>& s) { return s->is_null(); });
  c.def("names", [](const c10::intrusive_ptr<T>& s) { return s->names(); });
  c.def("get", [](const c10::intrusive_ptr<T>& s, const std::string& n) { return s->get(n); });
  c.def("select", [](const c10::intrusive_ptr<T>& s, c10::List<std::string> cols) { return s->select(cols); });
  c.def("filter", [](const c10::intrusive_ptr<T>& s, torch::Tensor m) { return s->filter(m); });
  c.def("show", [](const c10::intrusive_ptr<T>& s) { s->show(); });
  c.def("__str__", [](const c10::intrusive_ptr<T>& s) { return s->__str__(); });
}

}  // namespace

TORCH_LIBRARY(ifed, m) {
  m.def(torch::schema("failure_location(str token) -> ()", c10::AliasAnalysisKind::CONSERVATIVE), &ifed_failure::record_location);
  // Singular column types
  auto float_col = m.class_<FloatColumn>("FloatColumn");
  def_singular_common(float_col);
  float_col
    .def("percentile", &FloatColumn::percentile)
    .def("iqr", &FloatColumn::iqr)
    .def("min", &FloatColumn::min)
    .def("max", &FloatColumn::max)
    .def("robust_scale", &FloatColumn::robust_scale);

  auto int_col = m.class_<IntegerColumn>("IntegerColumn");
  def_singular_common(int_col);
  int_col.def("to_float", &IntegerColumn::to_float);

  auto bool_col = m.class_<BooleanColumn>("BooleanColumn");
  def_singular_common(bool_col);
  bool_col.def("to_signed", &BooleanColumn::to_signed);

  auto cat_col = m.class_<CategoricalColumn>("CategoricalColumn");
  def_singular_common(cat_col);

  // Plural column types
  auto float_cols = m.class_<FloatColumns>("FloatColumns");
  def_plural_common(float_cols);
  float_cols.def("concat", &FloatColumns::concat);

  auto int_cols = m.class_<IntegerColumns>("IntegerColumns");
  def_plural_common(int_cols);
  int_cols.def("to_floats", &IntegerColumns::to_floats);

  auto bool_cols = m.class_<BooleanColumns>("BooleanColumns");
  def_plural_common(bool_cols);
  bool_cols.def("to_signed", &BooleanColumns::to_signed);

  auto cat_cols = m.class_<CategoricalColumns>("CategoricalColumns");
  def_plural_common(cat_cols);

  // Registered before StringColumn — StringColumn::tokenize takes intrusive_ptr<Tokenizer>, which must be a known type at method-definition time.
  m.class_<Tokenizer>("Tokenizer")
    .def(torch::init<std::string, int64_t>())
    .def("vocab_size", &Tokenizer::vocab_size)
    .def("pad_id", &Tokenizer::pad_id)
    .def("token_to_id", &Tokenizer::token_to_id)
    .def_pickle(
      [](const c10::intrusive_ptr<Tokenizer>& self) -> std::tuple<std::string, int64_t> {
        return std::make_tuple(self->blob(), self->max_len());
      },
      [](std::tuple<std::string, int64_t> st) -> c10::intrusive_ptr<Tokenizer> {
        return c10::make_intrusive<Tokenizer>(std::get<0>(st), std::get<1>(st));
      });

  // String types
  m.class_<StringColumn>("StringColumn")
    .def_static("from_raw", &StringColumn::from_raw)
    .def("len", &StringColumn::len)
    .def("get", &StringColumn::get)
    .def("is_null", &StringColumn::is_null)
    .def("eq", &StringColumn::eq)
    .def("contains", &StringColumn::contains)
    .def("starts_with", &StringColumn::starts_with)
    .def("match", &StringColumn::match)
    .def("unique", &StringColumn::unique)
    .def("hash", &StringColumn::hash)
    .def("to_categorical", &StringColumn::to_categorical)
    .def("tokenize", &StringColumn::tokenize, "",
         {torch::arg("tok"), torch::arg("add_special_tokens") = true})
    .def("filter", &StringColumn::filter)
    .def("show", &StringColumn::show)
    .def("__str__", &StringColumn::__str__);

  m.class_<StringColumns>("StringColumns")
    .def("names", &StringColumns::names)
    .def("get", &StringColumns::get)
    .def("select", &StringColumns::select)
    .def("filter", &StringColumns::filter)
    .def("show", &StringColumns::show)
    .def("__str__", &StringColumns::__str__);

  m.class_<DatasetClass>("Dataset")
    .def_static("create", &DatasetClass::create)
    .def("get_float", &DatasetClass::float_col_fn)
    .def("get_integer", &DatasetClass::int_col_fn)
    .def("get_boolean", &DatasetClass::bool_col_fn)
    .def("get_categorical", &DatasetClass::cat_col_fn)
    .def("get_string", &DatasetClass::string_col)
    .def("strings", &DatasetClass::strings_fn)
    .def("tensors", &DatasetClass::values)
    .def("filter", &DatasetClass::filter)
    .def("select", &DatasetClass::select)
    .def("join", &DatasetClass::join)
    .def("join_on", &DatasetClass::join_on)
    .def("len", &DatasetClass::len)
    .def("floats", &DatasetClass::floats_fn)
    .def("integers", &DatasetClass::integers_fn)
    .def("categoricals", &DatasetClass::categoricals_fn)
    .def("booleans", &DatasetClass::booleans_fn)
    .def("show", &DatasetClass::show)
    .def("__str__", &DatasetClass::__str__);
}
