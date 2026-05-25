#include "string_column.h"
#include "typed_columns.h"
#include "dataset_class.h"
#include <torch/library.h>

TORCH_LIBRARY(ifed, m) {
  // Singular column types
  m.class_<FloatColumn>("FloatColumn")
    .def("value", &FloatColumn::value)
    .def("len", &FloatColumn::len)
    .def("is_null", &FloatColumn::is_null)
    .def("name", &FloatColumn::name)
    .def("percentile", &FloatColumn::percentile)
    .def("iqr", &FloatColumn::iqr)
    .def("min", &FloatColumn::min)
    .def("max", &FloatColumn::max)
    .def("robust_scale", &FloatColumn::robust_scale)
    .def("show", &FloatColumn::show)
    .def("__str__", &FloatColumn::__str__);

  m.class_<IntegerColumn>("IntegerColumn")
    .def("value", &IntegerColumn::value)
    .def("len", &IntegerColumn::len)
    .def("is_null", &IntegerColumn::is_null)
    .def("name", &IntegerColumn::name)
    .def("to_float", &IntegerColumn::to_float)
    .def("show", &IntegerColumn::show)
    .def("__str__", &IntegerColumn::__str__);

  m.class_<BooleanColumn>("BooleanColumn")
    .def("value", &BooleanColumn::value)
    .def("len", &BooleanColumn::len)
    .def("is_null", &BooleanColumn::is_null)
    .def("name", &BooleanColumn::name)
    .def("to_signed", &BooleanColumn::to_signed)
    .def("show", &BooleanColumn::show)
    .def("__str__", &BooleanColumn::__str__);

  m.class_<CategoricalColumn>("CategoricalColumn")
    .def("value", &CategoricalColumn::value)
    .def("len", &CategoricalColumn::len)
    .def("is_null", &CategoricalColumn::is_null)
    .def("name", &CategoricalColumn::name)
    .def("show", &CategoricalColumn::show)
    .def("__str__", &CategoricalColumn::__str__);

  // Plural column types
  m.class_<FloatColumns>("FloatColumns")
    .def("values", &FloatColumns::value)
    .def("len", &FloatColumns::len)
    .def("is_null", &FloatColumns::is_null)
    .def("names", &FloatColumns::names)
    .def("get", &FloatColumns::get)
    .def("select", &FloatColumns::select)
    .def("filter", &FloatColumns::filter)
    .def("concat", &FloatColumns::concat)
    .def("show", &FloatColumns::show)
    .def("__str__", &FloatColumns::__str__);

  m.class_<IntegerColumns>("IntegerColumns")
    .def("values", &IntegerColumns::value)
    .def("len", &IntegerColumns::len)
    .def("is_null", &IntegerColumns::is_null)
    .def("names", &IntegerColumns::names)
    .def("get", &IntegerColumns::get)
    .def("select", &IntegerColumns::select)
    .def("filter", &IntegerColumns::filter)
    .def("to_floats", &IntegerColumns::to_floats)
    .def("show", &IntegerColumns::show)
    .def("__str__", &IntegerColumns::__str__);

  m.class_<BooleanColumns>("BooleanColumns")
    .def("values", &BooleanColumns::value)
    .def("len", &BooleanColumns::len)
    .def("is_null", &BooleanColumns::is_null)
    .def("names", &BooleanColumns::names)
    .def("get", &BooleanColumns::get)
    .def("select", &BooleanColumns::select)
    .def("filter", &BooleanColumns::filter)
    .def("to_signed", &BooleanColumns::to_signed)
    .def("show", &BooleanColumns::show)
    .def("__str__", &BooleanColumns::__str__);

  m.class_<CategoricalColumns>("CategoricalColumns")
    .def("values", &CategoricalColumns::value)
    .def("len", &CategoricalColumns::len)
    .def("is_null", &CategoricalColumns::is_null)
    .def("names", &CategoricalColumns::names)
    .def("get", &CategoricalColumns::get)
    .def("select", &CategoricalColumns::select)
    .def("filter", &CategoricalColumns::filter)
    .def("show", &CategoricalColumns::show)
    .def("__str__", &CategoricalColumns::__str__);

  // String types
  m.class_<StringColumn>("StringColumn")
    .def_static("from_raw", &StringColumn::from_raw)
    .def("len", &StringColumn::len)
    .def("get", &StringColumn::get)
    .def("eq", &StringColumn::eq)
    .def("contains", &StringColumn::contains)
    .def("starts_with", &StringColumn::starts_with)
    .def("match", &StringColumn::match)
    .def("unique", &StringColumn::unique)
    .def("hash", &StringColumn::hash)
    .def("to_categorical", &StringColumn::to_categorical)
    .def("filter", &StringColumn::filter)
    .def("show", &StringColumn::show)
    .def("__str__", &StringColumn::__str__);

  m.class_<StringColumns>("StringColumns")
    .def("names", &StringColumns::names)
    .def("get", &StringColumns::get)
    .def("select", &StringColumns::select)
    .def("filter", &StringColumns::filter)
    .def("to_categorical", &StringColumns::to_categorical)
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
    .def("values", &DatasetClass::values)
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
