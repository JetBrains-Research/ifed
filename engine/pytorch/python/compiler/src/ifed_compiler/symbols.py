"""Data structures for the interface between compiler phases."""

from dataclasses import dataclass


@dataclass
class DatasetSymbol:
  field_types: dict[str, str]


@dataclass
class DataclassSymbol:
  field_names: set[str]


@dataclass
class EnumSymbol:
  members: dict[str, object]


@dataclass
class MacroInfo:
  param_paths: list[str]
  use_grads: bool


@dataclass
class MethodSymbols:
  datasets: dict[str, DatasetSymbol]
  dataclasses: dict[str, DataclassSymbol]
  return_dataclass: str | None


@dataclass
class SymbolTable:
  methods: dict[str, MethodSymbols]
  enums: dict[str, EnumSymbol]
  enum_types: dict[str, str]
  qualifiers: set[str]
  macro_info: MacroInfo | None
  macro_bare: set[str]


@dataclass
class FreeFunctionSymbols:
  datasets: dict[str, DatasetSymbol]


@dataclass
class AnalysisResult:
  symbol_table: SymbolTable
  free_functions: dict[str, FreeFunctionSymbols]
  dataset_schemas: dict[str, dict]
  config_json: dict
  evaluate_present: bool
  model_class_name: str
