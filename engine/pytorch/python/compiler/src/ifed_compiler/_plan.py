"""Plan loading, detection, validation, and config extraction."""

import ast
import dataclasses
import enum
import importlib.util
import inspect
import os
import sys
import textwrap
from typing import get_type_hints

import torch
import torch.nn as nn

from ifed_compiler._duck import (
  is_dataset_class,
  is_dataset_meta,
  is_flow_train,
  is_state_descriptor,
  validate_agent_state_class,
  validate_federate_config,
  validate_flow,
)


_plan_dir: str | None = None


def _load_plan(plan_path: str):
  global _plan_dir
  plan_dir = os.path.dirname(os.path.realpath(plan_path))
  _plan_dir = plan_dir
  os.chdir(plan_dir)
  if plan_dir not in sys.path:
    sys.path.insert(0, plan_dir)
  spec = importlib.util.spec_from_file_location("plan", plan_path)
  plan = importlib.util.module_from_spec(spec)
  sys.modules["plan"] = plan
  spec.loader.exec_module(plan)
  return plan


def detect(module) -> type:
  candidates = []
  for name in dir(module):
    obj = getattr(module, name)
    if (isinstance(obj, type) and issubclass(obj, nn.Module) and obj is not nn.Module
        and hasattr(obj, "federate") and callable(getattr(obj, "federate"))):
      candidates.append(obj)
  if not candidates:
    raise ValueError("No nn.Module subclass with a federate() method found in plan.py")
  if len(candidates) > 1:
    names = [c.__name__ for c in candidates]
    raise ValueError(
      f"Multiple nn.Module subclasses with federate() found: {names}. "
      f"Plan must contain exactly one."
    )
  return candidates[0]


def find_model_class(module):
  return detect(module)


def _prepare_loss_method(model_class):
  if not hasattr(model_class, 'loss') or not callable(getattr(model_class, 'loss')):
    raise ValueError(f"Model '{model_class.__name__}' must define a loss() method")
  method = getattr(model_class, 'loss')
  if not getattr(method, '_torchscript_modifier', None):
    setattr(model_class, 'loss', torch.jit.export(method))


def _reject_reserved_method_names(model_class):
  if "save" in vars(model_class):
    raise ValueError(
      f"Model '{model_class.__name__}' defines a method named 'save' which is "
      f"reserved by the TorchScript module serializer (torch::jit::Module.save). "
      f"Use 'dump' instead — it is the Python idiom paired with 'load' "
      f"(mirror pickle.dump / json.dump)."
    )


def _prepare_load_dump_methods(model_class):
  if not hasattr(model_class, 'load') or not callable(getattr(model_class, 'load')):
    raise ValueError(
      f"Model '{model_class.__name__}' must define a load(self, state) method. "
      f"Typical body looks like `load_params(self, state.params)` plus any custom "
      f"buffer resets — but field names on the state class are user-chosen."
    )
  if not hasattr(model_class, 'dump') or not callable(getattr(model_class, 'dump')):
    raise ValueError(
      f"Model '{model_class.__name__}' must define a dump(self) -> AgentState method. "
      f"Typical body looks like `return AgentState(params=dump_params(self), metrics=...)` "
      f"— but field names on the state class are user-chosen."
    )
  load_method = getattr(model_class, 'load')
  if not getattr(load_method, '_torchscript_modifier', None):
    setattr(model_class, 'load', torch.jit.export(load_method))
  dump_method = getattr(model_class, 'dump')
  if not getattr(dump_method, '_torchscript_modifier', None):
    setattr(model_class, 'dump', torch.jit.export(dump_method))


def _validate_federate_config(model_class):
  config = model_class.federate()
  validate_federate_config(config)
  validate_flow(config.flow)

  dump_method = getattr(model_class, 'dump')
  try:
    hints = get_type_hints(dump_method)
  except Exception as e:
    raise ValueError(
      f"Could not resolve type hints for {model_class.__name__}.dump: {e}"
    ) from e
  agent_state_cls = hints.get("return")
  if agent_state_cls is None:
    raise ValueError(
      f"{model_class.__name__}.dump must declare a return type annotation "
      f"(the user-defined AgentState NamedTuple class)."
    )
  validate_agent_state_class(agent_state_cls)
  return config


def _validate_evaluate_method(model_class, config) -> bool:
  has_method = (
    hasattr(model_class, "evaluate")
    and callable(getattr(model_class, "evaluate"))
  )

  needs_evaluate = False
  flow = config.flow
  if is_flow_train(flow) and getattr(flow, "evaluate", None) is not None:
    needs_evaluate = True

  if needs_evaluate and not has_method:
    raise ValueError(
      f"{model_class.__name__}: Flow.Train(evaluate=...) requires the "
      f"model to define `evaluate(self, output, data, stage: int) -> None`."
    )

  return has_method


def _inspect_dataset_params(method) -> list[tuple[str, type]]:
  try:
    hints = get_type_hints(method)
  except Exception as e:
    print(f"Warning: could not resolve type hints for {method.__name__}: {e}", file=sys.stderr)
    hints = {}
  sig = inspect.signature(method)
  result = []
  for name, param in sig.parameters.items():
    if name == "self":
      continue
    hint = hints.get(name)
    if hint is not None and is_dataset_meta(hint) and is_dataset_class(hint):
      result.append((name, hint))
  return result


def _validate_preprocess_return_class(cls) -> None:
  if not isinstance(cls, type):
    raise ValueError(
      f"preprocess() return annotation '{cls!r}' is not a class."
    )
  if not dataclasses.is_dataclass(cls):
    raise ValueError(
      f"preprocess() return class '{cls.__name__}' must be a @dataclass "
      f"with all fields typed torch.Tensor."
    )
  try:
    hints = get_type_hints(cls)
  except Exception as e:
    raise ValueError(
      f"Could not resolve type hints for preprocess() return class "
      f"'{cls.__name__}': {e}"
    ) from e
  for f in dataclasses.fields(cls):
    hint = hints.get(f.name)
    if hint is not torch.Tensor:
      raise ValueError(
        f"preprocess() return class '{cls.__name__}' field '{f.name}' has "
        f"type {getattr(hint, '__name__', hint)}; all fields must be typed "
        f"torch.Tensor."
      )


def _inspect_preprocess(model_class):
  if not hasattr(model_class, "preprocess"):
    return None
  method = getattr(model_class, "preprocess")
  if not callable(method):
    return None

  try:
    hints = get_type_hints(method)
  except Exception as e:
    raise ValueError(
      f"Could not resolve type hints for {model_class.__name__}.preprocess: {e}"
    ) from e

  dataset_params: list[tuple[str, type]] = []
  sig = inspect.signature(method)
  for name, _ in sig.parameters.items():
    if name == "self":
      continue
    hint = hints.get(name)
    if hint is None:
      raise ValueError(
        f"{model_class.__name__}.preprocess parameter '{name}' is missing a "
        f"type annotation. Dataset-typed annotations are required."
      )
    if is_dataset_meta(hint) and is_dataset_class(hint):
      dataset_params.append((name, hint))
    else:
      raise ValueError(
        f"{model_class.__name__}.preprocess parameter '{name}' has type "
        f"{getattr(hint, '__name__', hint)}, but only Dataset subclasses "
        f"are supported as preprocess parameters."
      )

  if not dataset_params:
    raise ValueError(
      f"{model_class.__name__}.preprocess must declare at least one "
      f"Dataset-typed parameter."
    )

  return_hint = hints.get("return")
  if return_hint is None:
    raise ValueError(
      f"{model_class.__name__}.preprocess must declare a return type "
      f"annotation (the returned class is the context type)."
    )
  _validate_preprocess_return_class(return_hint)

  return {
    "method": method,
    "dataset_params": dataset_params,
    "context_class": return_hint,
    "context_fields": [f.name for f in dataclasses.fields(return_hint)],
  }


def _detect_loss_context_param(model_class, preprocess_return_cls):
  method = getattr(model_class, "loss", None)
  if method is None:
    return None, None
  try:
    hints = get_type_hints(method)
  except Exception:
    return None, None
  sig = inspect.signature(method)

  params = [
    (name, hints.get(name))
    for name in sig.parameters
    if name != "self"
  ]

  if len(params) < 2:
    return None, None

  rest = params[1:]

  def _is_dataset(hint):
    return is_dataset_meta(hint) and is_dataset_class(hint)

  if preprocess_return_cls is None:
    for name, hint in rest:
      if not _is_dataset(hint):
        raise ValueError(
          f"{model_class.__name__}.loss parameter '{name}' is annotated "
          f"with {getattr(hint, '__name__', hint)!r} which is not a Dataset "
          f"subclass, but the model has no preprocess() method. Either "
          f"remove '{name}' (supervised plans only take output + Dataset "
          f"parameters) or define preprocess(self, ...) -> "
          f"{getattr(hint, '__name__', 'Ctx')} so '{name}' has a producer."
        )
    return None, None

  ctx_name, ctx_hint = rest[0]

  if ctx_hint is preprocess_return_cls:
    for idx, (name, hint) in enumerate(rest[1:], start=1):
      if hint is preprocess_return_cls:
        raise ValueError(
          f"{model_class.__name__}.loss context parameter '{name}' must "
          f"appear at position 2, immediately after 'output' (got it at "
          f"position {idx + 2}, after dataset parameters)."
        )
    return ctx_name, ctx_hint

  if _is_dataset(ctx_hint):
    for idx, (name, hint) in enumerate(rest[1:], start=1):
      if hint is preprocess_return_cls:
        raise ValueError(
          f"{model_class.__name__}.loss context parameter '{name}' must "
          f"appear at position 2, immediately after 'output' (got it at "
          f"position {idx + 2}, after dataset parameters)."
        )
    raise ValueError(
      f"{model_class.__name__} defines preprocess() returning "
      f"'{preprocess_return_cls.__name__}', but loss() has no parameter "
      f"annotated with that class; add a parameter "
      f"`<ctx>: {preprocess_return_cls.__name__}` immediately after 'output'."
    )

  raise ValueError(
    f"Context type mismatch: {model_class.__name__}.loss parameter "
    f"'{ctx_name}' is annotated with "
    f"'{getattr(ctx_hint, '__name__', ctx_hint)}' but preprocess() returns "
    f"'{preprocess_return_cls.__name__}' — these must match (the loss "
    f"context parameter and the preprocess return class are the same type)."
  )


def _validate_context_and_loss(model_class, preprocess_info) -> None:
  ctx_cls = preprocess_info["context_class"] if preprocess_info else None
  ctx_name, _ = _detect_loss_context_param(model_class, ctx_cls)
  if preprocess_info is not None:
    preprocess_info["loss_ctx_param"] = ctx_name


def _is_user_named_tuple(cls) -> bool:
  if not isinstance(cls, type):
    return False
  if cls is tuple:
    return False
  if not (issubclass(cls, tuple) and hasattr(cls, "_fields")):
    return False
  module = getattr(cls, "__module__", None)
  is_plan_side = module == "plan"
  if not is_plan_side and _plan_dir is not None:
    try:
      source_file = inspect.getsourcefile(cls)
    except (OSError, TypeError):
      source_file = None
    if source_file:
      try:
        is_plan_side = (
          os.path.commonpath([_plan_dir, os.path.realpath(source_file)]) == _plan_dir
        )
      except ValueError:
        is_plan_side = False
  if not is_plan_side:
    return False
  qualname = getattr(cls, "__qualname__", "") or ""
  if qualname.endswith(".Record"):
    return False
  return True


def _named_tuple_field_classes(cls) -> list:
  try:
    hints = get_type_hints(cls)
  except Exception:
    return []
  out = []
  for hint in hints.values():
    if isinstance(hint, type) and _is_user_named_tuple(hint):
      out.append(hint)
      continue
    args = getattr(hint, "__args__", None)
    if args:
      for arg in args:
        if isinstance(arg, type) and _is_user_named_tuple(arg):
          out.append(arg)
  return out


def _collect_user_named_tuples(model_class) -> list:
  plan_module = sys.modules.get("plan")
  if plan_module is None:
    return []

  collected: list = []
  seen: set = set()
  for name in dir(plan_module):
    obj = getattr(plan_module, name, None)
    if not _is_user_named_tuple(obj):
      continue
    if obj is model_class:
      continue
    if id(obj) in seen:
      continue
    seen.add(id(obj))
    collected.append(obj)

  if not collected:
    return []

  collected_ids = {id(c) for c in collected}
  deps: dict = {id(c): [] for c in collected}
  for c in collected:
    for d in _named_tuple_field_classes(c):
      if id(d) in collected_ids and id(d) != id(c):
        deps[id(c)].append(id(d))

  ordered: list = []
  visited: set = set()
  in_progress: set = set()

  def _visit(cls):
    cid = id(cls)
    if cid in visited:
      return
    if cid in in_progress:
      return
    in_progress.add(cid)
    for did in deps.get(cid, []):
      for d in collected:
        if id(d) == did:
          _visit(d)
          break
    in_progress.discard(cid)
    visited.add(cid)
    ordered.append(cls)

  for c in collected:
    _visit(c)

  return ordered


def _collect_user_named_tuple_sources(model_class) -> list[str]:
  ordered = _collect_user_named_tuples(model_class)
  sources: list[str] = []
  for cls in ordered:
    try:
      sources.append(textwrap.dedent(inspect.getsource(cls)))
    except (OSError, TypeError):
      continue
  return sources


def _get_class_source(cls):
  return inspect.getsource(cls)


def _is_field_bearing(hint) -> set[str] | None:
  if not isinstance(hint, type):
    return None
  if hasattr(hint, '_get_fields') and callable(hint._get_fields):
    try:
      return {f.name for f in hint._get_fields()}
    except Exception:
      return None
  if dataclasses.is_dataclass(hint):
    return {f.name for f in dataclasses.fields(hint)}
  return None


def _is_foldable_enum(obj) -> dict[str, object] | None:
  if isinstance(obj, type) and (issubclass(obj, enum.IntEnum) or issubclass(obj, enum.IntFlag)):
    return {m.name: int(m.value) for m in obj}
  return None


def _discover_enums(plan_module) -> tuple[dict[str, dict[str, object]], dict[str, str]]:
  constants: dict[str, dict[str, object]] = {}
  const_types: dict[str, str] = {}
  if plan_module is None:
    return constants, const_types
  for name in dir(plan_module):
    obj = getattr(plan_module, name, None)
    members = _is_foldable_enum(obj)
    if members:
      constants[name] = members
      const_types[name] = "int"
  return constants, const_types


def _detect_ifed_import_context(model_class) -> tuple[set[str], set[str]]:
  ifed_aliases: set[str] = set()
  bare_imported: set[str] = set()

  src_file = None
  try:
    src_file = inspect.getsourcefile(model_class)
  except TypeError:
    src_file = None
  if not src_file or not os.path.exists(src_file):
    return ifed_aliases, bare_imported

  try:
    with open(src_file, "r", encoding="utf-8") as f:
      src = f.read()
    tree = ast.parse(src)
  except (OSError, SyntaxError):
    return ifed_aliases, bare_imported

  for node in tree.body:
    if isinstance(node, ast.Import):
      for alias in node.names:
        if alias.name == "ifed":
          ifed_aliases.add(alias.asname or alias.name)
    elif isinstance(node, ast.ImportFrom):
      if node.module == "ifed" and node.level == 0:
        for alias in node.names:
          if alias.name in ("load_params", "dump_params") and alias.asname is None:
            bare_imported.add(alias.name)

  return ifed_aliases, bare_imported


_PYTHON_TYPE_TO_DTYPE = {float: "float32", int: "int64"}
_TORCH_DTYPE_MAP = {}
try:
  import torch
  _TORCH_DTYPE_MAP = {
    torch.float32: "float32", torch.float64: "float64",
    torch.int32: "int32", torch.int64: "int64",
  }
except ImportError:
  pass


def _field_to_json(f) -> dict:
  ft = getattr(f, "field_type", None)
  if ft is not None and hasattr(ft, '__name__') and ft.__name__ == 'Tensor':
    dtype = "float32"
  elif ft in _PYTHON_TYPE_TO_DTYPE:
    dtype = _PYTHON_TYPE_TO_DTYPE[ft]
  elif hasattr(ft, 'dtype'):
    dtype = _TORCH_DTYPE_MAP.get(ft.dtype, "float32")
  else:
    dtype = "float32"
  result = {"name": getattr(f, "name", ""), "dtype": dtype}
  size = getattr(f, "size", None)
  if size:
    result["dims"] = [size]
  return result


def _extract_config(
  plan, model_class, forward_bindings, loss_bindings, preprocess_info=None,
) -> tuple[dict, dict[str, type], dict]:
  if not hasattr(model_class, 'federate') or not callable(getattr(model_class, 'federate')):
    raise ValueError("Model class must define a federate() staticmethod returning FederateConfig")
  config = model_class.federate()

  validate_federate_config(config)

  forward_params = [ds_cls.__name__ for _, ds_cls in forward_bindings]
  loss_params = [ds_cls.__name__ for _, ds_cls in loss_bindings]

  record_classes: dict[str, type] = {}
  for _, ds_cls in forward_bindings + loss_bindings:
    record_classes[ds_cls.__name__] = ds_cls

  if preprocess_info is not None:
    for _, ds_cls in preprocess_info["dataset_params"]:
      record_classes.setdefault(ds_cls.__name__, ds_cls)

  datasets_json = {}
  for ds_name, ds_cls in record_classes.items():
    fields_list = [_field_to_json(f) for f in ds_cls._get_fields()]
    datasets_json[ds_name] = {"fields": fields_list}

  result = config._to_json(
    datasets=datasets_json,
    forward_params=forward_params,
    loss_params=loss_params,
  )

  if preprocess_info is not None:
    result["has_context"] = True
    result["preprocess_params"] = [
      ds_cls.__name__ for _, ds_cls in preprocess_info["dataset_params"]
    ]
  else:
    result["has_context"] = False
    result["preprocess_params"] = []
  result["preprocess_cache"] = bool(getattr(config, "preprocess_cache", False))

  default_limit = getattr(config, "DEFAULT_PREPROCESS_CONTEXT_SIZE_LIMIT_BYTES", 50 * 1024 * 1024)
  result["preprocess_context_size_limit_bytes"] = int(
    getattr(
      config,
      "preprocess_context_size_limit_bytes",
      default_limit,
    )
  )

  builders = _detect_builders(plan, record_classes)
  if builders:
    result["builders"] = builders
    for ds_name, builder_info in builders.items():
      if builder_info.get("kind") == "transformer":
        base_ds = builder_info.get("base_dataset")
        if base_ds:
          cls = record_classes.get(ds_name)
          if cls:
            make_fn = _resolve_make(cls)
            if make_fn:
              base_cls = _resolve_base_class(make_fn)
              if base_cls is not None:
                base_fields = [_field_to_json(f) for f in base_cls._get_fields()]
                builder_info["base_schema"] = base_fields
                record_classes[base_ds] = base_cls

  for ds_name, cls in record_classes.items():
    builder_info = builders.get(ds_name)
    if builder_info:
      kind = "transformer" if builder_info.get("base_dataset") else "generator"
      base = builder_info.get("base_dataset", "")
      detail = f" of \"{base}\"" if base else ""
      print(f"  {cls.__name__:30s} -> virtual ({kind}{detail})", file=sys.stderr)
    else:
      print(f"  {cls.__name__:30s} -> dataset \"{ds_name}\"", file=sys.stderr)

  return result, record_classes, builders


def _resolve_make(cls):
  make = getattr(cls, "make", None)
  if make is None:
    return None
  static_attr = inspect.getattr_static(cls, "make")
  if isinstance(static_attr, classmethod):
    return make
  if callable(static_attr):
    return make
  return None


def _resolve_base_class(make_fn):
  try:
    hints = get_type_hints(make_fn)
  except Exception as e:
    print(f"Warning: could not resolve type hints for {make_fn.__name__}: {e}", file=sys.stderr)
    hints = {}
  sig = inspect.signature(make_fn)
  all_params = [p for name, p in sig.parameters.items() if name not in ("self", "cls")]
  if not all_params:
    return None
  param = all_params[0]
  param_type = hints.get(param.name, param.annotation)
  if param_type is inspect.Parameter.empty:
    return None
  if hasattr(param_type, '_fields'):
    qualname = getattr(param_type, '__qualname__', '')
    if '.Record' in qualname:
      parent_name = qualname.rsplit('.Record', 1)[0]
      plan_module = sys.modules.get('plan')
      if plan_module:
        parent_cls = getattr(plan_module, parent_name, None)
        if parent_cls is not None and is_dataset_meta(parent_cls) and is_dataset_class(parent_cls):
          return parent_cls
    return None
  if is_dataset_meta(param_type) and is_dataset_class(param_type):
    return param_type
  return None


def _detect_builders(plan, record_classes: dict[str, type]) -> dict:
  builders = {}
  for ds_name, cls in record_classes.items():
    make_fn = _resolve_make(cls)
    if make_fn is None:
      continue

    base_cls = _resolve_base_class(make_fn)
    if base_cls is not None and base_cls is not cls:
      if is_dataset_meta(base_cls) and is_dataset_class(base_cls):
        base_name = base_cls.__name__
      else:
        base_name = base_cls.__name__.removesuffix("Record")
      builders[ds_name] = {
        "kind": "transformer",
        "base_dataset": base_name,
      }
    else:
      builders[ds_name] = {"kind": "generator"}

  return builders
