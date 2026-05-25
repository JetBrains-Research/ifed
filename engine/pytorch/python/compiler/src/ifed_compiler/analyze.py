"""Phase 2: Analyze the plan and build a SymbolTable + AnalysisResult."""

import inspect
import sys
from typing import get_type_hints

from ifed_compiler.duck import is_dataset_meta, is_flow_collect, is_flow_train
from ifed_compiler.frozen import _detect_frozen_param_prefixes, _is_frozen
from ifed_compiler.plan import (
  _load_plan,
  detect,
  _validate_federate_config,
  _validate_collect_flow,
  _validate_evaluate_method,
  _inspect_source,
  _extract_config,
  _reject_reserved_method_names,
  _prepare_loss_method,
  _prepare_load_dump_methods,
  _validate_state_serialization,
  _detect_ifed_import_context,
  _discover_enums,
  _is_field_bearing,
  _dataset_field_types,
)
from ifed_compiler.rewriter import _discover_free_functions
from ifed_compiler.symbols import (
  AnalysisResult,
  DataclassSymbol,
  DatasetSymbol,
  EnumSymbol,
  FreeFunctionSymbols,
  MacroInfo,
  MethodSymbols,
  SymbolTable,
)


def _build_method_symbols(model_class) -> dict[str, MethodSymbols]:
  methods: dict[str, MethodSymbols] = {}
  for attr_name in vars(model_class):
    method = getattr(model_class, attr_name, None)
    if not callable(method) or attr_name.startswith("_"):
      continue
    try:
      hints = get_type_hints(method)
    except Exception as e:
      raise ValueError(
        f"Failed to resolve type hints for {model_class.__name__}.{attr_name}(): {e}"
      ) from e

    sig = inspect.signature(method)
    datasets: dict[str, DatasetSymbol] = {}
    dataclasses: dict[str, DataclassSymbol] = {}
    for pname in sig.parameters:
      if pname == "self":
        continue
      hint = hints.get(pname)
      if hint is None:
        continue
      if is_dataset_meta(hint):
        ft = _dataset_field_types(hint)
        datasets[pname] = DatasetSymbol(field_types=ft)
      else:
        fields = _is_field_bearing(hint)
        if fields is not None:
          dataclasses[pname] = DataclassSymbol(field_names=fields)

    return_dataclass: str | None = None
    ret = hints.get("return")
    if ret is not None:
      fields = _is_field_bearing(ret)
      if fields is not None:
        return_dataclass = ret.__name__

    methods[attr_name] = MethodSymbols(
      datasets=datasets,
      dataclasses=dataclasses,
      return_dataclass=return_dataclass,
    )
  return methods


def _build_free_function_symbols(free_functions: list[tuple[str, object]]) -> dict[str, FreeFunctionSymbols]:
  result: dict[str, FreeFunctionSymbols] = {}
  for fn_name, fn_obj in free_functions:
    try:
      hints = get_type_hints(fn_obj)
    except Exception:
      hints = {}
    sig = inspect.signature(fn_obj)
    datasets: dict[str, DatasetSymbol] = {}
    for pname in sig.parameters:
      hint = hints.get(pname)
      if hint is not None and is_dataset_meta(hint):
        ft = _dataset_field_types(hint)
        datasets[pname] = DatasetSymbol(field_types=ft)
    result[fn_name] = FreeFunctionSymbols(datasets=datasets)
  return result


def _validate_server_state(loaded):
  for mod in loaded:
    finalize_fn = getattr(mod, "finalize", None)
    if finalize_fn and callable(finalize_fn):
      hints = get_type_hints(finalize_fn)
      ret = hints.get("return")
      if ret is not None:
        _validate_state_serialization(ret)
      break


def analyze(*sources: str) -> AnalysisResult:
  loaded, plan_dir = _load_plan(*sources)
  model_class = detect(loaded)

  _reject_reserved_method_names(model_class)
  _prepare_load_dump_methods(model_class)
  config = _validate_federate_config(model_class)
  _validate_server_state(loaded)
  collect = is_flow_collect(config.flow)
  if collect:
    _validate_collect_flow(model_class)
    evaluate_present = False
  else:
    _prepare_loss_method(model_class)
    evaluate_present = _validate_evaluate_method(model_class, config)

  source_datasets = _inspect_source(model_class)

  method_symbols = _build_method_symbols(model_class)

  constants, const_types = _discover_enums(plan_dir)

  ifed_aliases, bare_imported = _detect_ifed_import_context(model_class)

  helper_model = model_class()
  prefixes, exacts = _detect_frozen_param_prefixes(helper_model)
  param_paths = [
    name for name, _ in helper_model.named_parameters()
    if not _is_frozen(name, prefixes, exacts)
  ]
  use_grads = is_flow_train(config.flow) and config.flow.optimizer is None

  model_module = sys.modules.get(model_class.__module__)
  free_functions = _discover_free_functions(model_class, model_module, plan_dir)
  free_function_syms = _build_free_function_symbols(free_functions)

  config_json = _extract_config(config, source_datasets)
  config_json["model_class"] = model_class.__name__

  dataset_schemas: dict[str, dict] = {}
  for _, ds_class_name, ds_class in source_datasets:
    from ifed_compiler.plan import _extract_dataset_schema
    schema = _extract_dataset_schema(ds_class)
    dataset_schemas[ds_class_name] = {"fields": schema}

  enums = {name: EnumSymbol(members=members) for name, members in constants.items()}
  enum_types = const_types

  symbol_table = SymbolTable(
    methods=method_symbols,
    enums=enums,
    enum_types=enum_types,
    qualifiers=ifed_aliases | {"ifed"},
    macro_info=MacroInfo(param_paths=param_paths, use_grads=use_grads),
    macro_bare=bare_imported,
  )

  return AnalysisResult(
    symbol_table=symbol_table,
    free_functions=free_function_syms,
    dataset_schemas=dataset_schemas,
    config_json=config_json,
    evaluate_present=evaluate_present,
    model_class_name=model_class.__name__,
  )
