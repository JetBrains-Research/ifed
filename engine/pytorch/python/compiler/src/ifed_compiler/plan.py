"""Plan loading, detection, validation, and config extraction."""

import enum
import glob
import importlib.util
import inspect
import os
import pathlib
import sys
import textwrap
from typing import get_type_hints

try:
  import tomllib
except ImportError:
  import tomli as tomllib

import libcst

import torch.nn as nn

from ifed_compiler.duck import (
  is_dataset_meta,
  is_eval_context,
  is_flow_collect,
  is_flow_train,
  validate_agent_state_class,
  validate_federate_config,
)


def _normalize_dist(name: str) -> str:
  return name.strip().lower().replace("-", "_")


def _member_src_dir(dep_dir: str) -> str:
  dep_pyproject = os.path.join(dep_dir, "pyproject.toml")
  if os.path.exists(dep_pyproject):
    with open(dep_pyproject, "rb") as f:
      dep_cfg = tomllib.load(f)
    where = dep_cfg.get("tool", {}).get("setuptools", {}).get("packages", {}).get("find", {}).get("where", [])
    if where:
      return os.path.join(dep_dir, where[0])
  return dep_dir


def _find_workspace_root(start_dir: str):
  d = os.path.realpath(start_dir)
  while True:
    pp = os.path.join(d, "pyproject.toml")
    if os.path.exists(pp):
      with open(pp, "rb") as f:
        cfg = tomllib.load(f)
      if cfg.get("tool", {}).get("uv", {}).get("workspace"):
        return d, cfg
    parent = os.path.dirname(d)
    if parent == d:
      return None, None
    d = parent


def _resolve_workspace_member(plan_dir: str, dep_name: str):
  root, cfg = _find_workspace_root(plan_dir)
  if root is None:
    return None
  members = cfg.get("tool", {}).get("uv", {}).get("workspace", {}).get("members", [])
  target = _normalize_dist(dep_name)
  member_dirs = []
  for m in members:
    if any(c in m for c in "*?["):
      member_dirs.extend(sorted(glob.glob(os.path.join(root, m))))
    else:
      member_dirs.append(os.path.join(root, m))
  for member_dir in member_dirs:
    member_pp = os.path.join(member_dir, "pyproject.toml")
    if not os.path.exists(member_pp):
      continue
    with open(member_pp, "rb") as f:
      mcfg = tomllib.load(f)
    mname = mcfg.get("project", {}).get("name", "")
    if mname and _normalize_dist(mname) == target:
      return _member_src_dir(os.path.realpath(member_dir))
  return None


def _find_local_packages(plan_dir: str) -> list[tuple[str, str]]:
  pyproject = os.path.join(plan_dir, "pyproject.toml")
  if not os.path.exists(pyproject):
    return []
  with open(pyproject, "rb") as f:
    cfg = tomllib.load(f)
  uv_sources = cfg.get("tool", {}).get("uv", {}).get("sources", {})
  result = []
  for name, spec in uv_sources.items():
    if not isinstance(spec, dict):
      continue
    if "path" in spec:
      result.append((name, _member_src_dir(os.path.realpath(os.path.join(plan_dir, spec["path"])))))
    elif spec.get("workspace") is True:
      src_dir = _resolve_workspace_member(plan_dir, name)
      if src_dir:
        result.append((name, src_dir))
  return result


def _load_plan(*sources: str):
  py_files: list[pathlib.Path] = []
  dirs: set[str] = set()
  for src in sources:
    src = os.path.realpath(src)
    if os.path.isfile(src):
      py_files.append(pathlib.Path(src))
      dirs.add(os.path.dirname(src))
    elif os.path.isdir(src):
      py_files.extend(sorted(pathlib.Path(src).glob("*.py")))
      dirs.add(src)
  plan_dir = dirs.pop() if len(dirs) == 1 else os.path.commonpath(list(dirs)) if dirs else os.getcwd()
  os.chdir(plan_dir)
  for d in dirs | {plan_dir}:
    if d not in sys.path:
      sys.path.insert(0, d)
  for _, src_dir in _find_local_packages(plan_dir):
    if src_dir not in sys.path:
      sys.path.insert(0, src_dir)
  loaded = []
  seen_paths: set[str] = set()
  for py_file in py_files:
    real = os.path.realpath(str(py_file))
    if real in seen_paths:
      continue
    seen_paths.add(real)
    mod_name = py_file.stem
    if mod_name.startswith("_"):
      continue
    if mod_name in sys.modules:
      existing = sys.modules[mod_name]
      existing_file = getattr(existing, "__file__", None)
      if existing_file and os.path.realpath(existing_file) == real:
        loaded.append(existing)
        continue
      del sys.modules[mod_name]
    spec = importlib.util.spec_from_file_location(mod_name, str(py_file))
    mod = importlib.util.module_from_spec(spec)
    sys.modules[mod_name] = mod
    spec.loader.exec_module(mod)
    loaded.append(mod)
  return loaded, plan_dir


def _is_federated_model(cls) -> bool:
  if not isinstance(cls, type) or not issubclass(cls, nn.Module) or cls is nn.Module:
    return False
  if any(b.__name__ == 'FederatedModel' for b in cls.__mro__[1:]):
    return True
  return hasattr(cls, 'federate') and callable(getattr(cls, 'federate'))


def detect(modules) -> type:
  if not isinstance(modules, list):
    modules = [modules]
  candidates = []
  seen = set()
  for module in modules:
    for name in dir(module):
      obj = getattr(module, name)
      if isinstance(obj, type) and id(obj) not in seen and _is_federated_model(obj):
        seen.add(id(obj))
        candidates.append(obj)
  if not candidates:
    raise ValueError("No FederatedModel subclass found")
  if len(candidates) > 1:
    names = [c.__name__ for c in candidates]
    raise ValueError(
      f"Multiple FederatedModel subclasses found: {names}. "
      f"Plan must contain exactly one."
    )
  return candidates[0]


def _validate_collect_flow(model_class):
  forbidden = ["forward", "loss", "evaluate"]
  for name in forbidden:
    if name in vars(model_class) and callable(getattr(model_class, name)):
      raise ValueError(
        f"Model '{model_class.__name__}' uses Flow.Collect but defines "
        f"'{name}()'. Collect flow runs source() and dump() only — "
        f"remove {name}()."
      )


def _prepare_loss_method(model_class):
  if not hasattr(model_class, 'loss') or not callable(getattr(model_class, 'loss')):
    raise ValueError(f"Model '{model_class.__name__}' must define a loss() method")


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


def _get_config(model_class):
  model_class()
  from ifed.config import _federated_configs
  config = _federated_configs.get(model_class)
  if config is None:
    raise ValueError(
      f"Model '{model_class.__name__}' has no registered FederateConfig. "
      f"Subclass ifed.FederatedModel and call super().__init__(flow=...) in __init__."
    )
  return config


def _validate_federate_config(model_class):
  config = _get_config(model_class)
  validate_federate_config(config)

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
      f"model to define `evaluate(self, output, data, ctx: EvalContext) -> None`."
    )

  if has_method:
    _validate_evaluate_signature(model_class)

  return has_method


def _validate_evaluate_signature(model_class) -> None:
  method = getattr(model_class, "evaluate")
  params = [name for name in inspect.signature(method).parameters if name != "self"]
  if len(params) != 3:
    raise ValueError(
      f"{model_class.__name__}.evaluate must take exactly "
      f"(self, output, data, ctx: EvalContext); got parameters {params}."
    )
  ctx_name = params[-1]
  try:
    hints = get_type_hints(method)
  except Exception as e:
    raise ValueError(
      f"Failed to resolve type hints for {model_class.__name__}.evaluate(): {e}"
    ) from e
  if not is_eval_context(hints.get(ctx_name)):
    raise ValueError(
      f"{model_class.__name__}.evaluate: parameter '{ctx_name}' must be "
      f"annotated as EvalContext; got {hints.get(ctx_name)!r}. "
      f"Signature: evaluate(self, output, data, ctx: EvalContext) -> None."
    )


def _inspect_source(model_class) -> list[tuple[str, str, type]]:
  if not hasattr(model_class, "source") or not callable(getattr(model_class, "source")):
    raise ValueError(
      f"Model class {model_class.__name__} must define a source() method "
      f"that takes Dataset parameters and returns Dict[str, Tensor]."
    )
  method = getattr(model_class, "source")
  try:
    hints = get_type_hints(method)
  except Exception as e:
    raise ValueError(
      f"Failed to resolve type hints for {model_class.__name__}.source(): {e}"
    ) from e
  sig = inspect.signature(method)
  result = []
  by_class: dict[str, str] = {}
  for name, param in sig.parameters.items():
    if name == "self":
      continue
    hint = hints.get(name)
    if hint is not None and is_dataset_meta(hint):
      # Datasets bind by class name, so one class cannot fill two parameters.
      if hint.__name__ in by_class:
        raise ValueError(
          f"{model_class.__name__}.source: parameters "
          f"'{by_class[hint.__name__]}' and '{name}' are both annotated "
          f"{hint.__name__}. Datasets are bound by class name, so declare "
          f"{hint.__name__} once."
        )
      by_class[hint.__name__] = name
      result.append((name, hint.__name__, hint))
  return result


def _is_local_path(path: str, plan_dir: str) -> bool:
  try:
    rp = os.path.realpath(path)
    if os.path.commonpath([plan_dir, rp]) != plan_dir:
      return False
  except ValueError:
    return False
  # A task's own virtualenv lives inside plan_dir; its installed packages
  # (site-packages) are dependencies, not plan source.
  parts = rp.split(os.sep)
  return "site-packages" not in parts and ".venv" not in parts


def _is_user_named_tuple(cls, plan_dir: str | None = None) -> bool:
  if not isinstance(cls, type):
    return False
  if cls is tuple:
    return False
  if not (issubclass(cls, tuple) and hasattr(cls, "_fields")):
    return False
  if plan_dir is None:
    return False
  try:
    source_file = inspect.getsourcefile(cls)
  except (OSError, TypeError):
    source_file = None
  if not source_file:
    return False
  try:
    is_plan_side = (
      os.path.commonpath([plan_dir, os.path.realpath(source_file)]) == plan_dir
    )
  except ValueError:
    is_plan_side = False
  if not is_plan_side:
    return False
  qualname = getattr(cls, "__qualname__", "") or ""
  if qualname.endswith(".Record"):
    return False
  return True


def _named_tuple_field_classes(cls, plan_dir: str | None = None) -> list:
  try:
    hints = get_type_hints(cls)
  except Exception:
    return []
  out = []
  for hint in hints.values():
    if isinstance(hint, type) and _is_user_named_tuple(hint, plan_dir):
      out.append(hint)
      continue
    args = getattr(hint, "__args__", None)
    if args:
      for arg in args:
        if isinstance(arg, type) and _is_user_named_tuple(arg, plan_dir):
          out.append(arg)
  return out


def _topo_sort(items: dict, get_deps) -> list:
  ordered = []
  visited: set = set()
  in_progress: set = set()

  def _visit(key):
    if key in visited:
      return
    if key in in_progress:
      return
    in_progress.add(key)
    for dep in get_deps(key):
      if dep in items:
        _visit(dep)
    in_progress.discard(key)
    visited.add(key)
    ordered.append(items[key])

  for key in items:
    _visit(key)
  return ordered


def _collect_user_named_tuples(model_class, plan_dir: str | None = None) -> list:
  if plan_dir is None:
    return []

  collected: list = []
  seen: set = set()
  for mod in sys.modules.values():
    src = getattr(mod, '__file__', None)
    if not src or not _is_local_path(src, plan_dir):
      continue
    for name in dir(mod):
      obj = getattr(mod, name, None)
      if not _is_user_named_tuple(obj, plan_dir):
        continue
      if obj is model_class:
        continue
      if id(obj) in seen:
        continue
      seen.add(id(obj))
      collected.append(obj)

  if not collected:
    return []

  by_id = {id(c): c for c in collected}

  def _deps(cid):
    return {id(d) for d in _named_tuple_field_classes(by_id[cid], plan_dir) if id(d) in by_id and id(d) != cid}

  return _topo_sort(by_id, _deps)


def _collect_user_named_tuple_sources(model_class, plan_dir: str | None = None) -> list[str]:
  ordered = _collect_user_named_tuples(model_class, plan_dir)
  sources: list[str] = []
  for cls in ordered:
    try:
      sources.append(textwrap.dedent(inspect.getsource(cls)))
    except (OSError, TypeError):
      continue
  return sources


def _is_field_bearing(hint) -> set[str] | None:
  if not isinstance(hint, type):
    return None
  if is_dataset_meta(hint):
    return None
  import dataclasses
  if dataclasses.is_dataclass(hint):
    return {f.name for f in dataclasses.fields(hint)}
  return None


def _is_foldable_enum(obj) -> dict[str, object] | None:
  import warnings
  with warnings.catch_warnings(record=False):
    warnings.simplefilter("ignore")
    if isinstance(obj, type) and (issubclass(obj, enum.IntEnum) or issubclass(obj, enum.IntFlag)):
      return {name: int(member.value) for name, member in obj.__members__.items()}
    return None


def _is_ifed_module(mod) -> bool:
  name = getattr(mod, '__name__', '')
  return name == 'ifed' or name.startswith('ifed.')


def _discover_enums(plan_dir: str | None = None) -> tuple[dict[str, dict[str, object]], dict[str, str]]:
  constants: dict[str, dict[str, object]] = {}
  const_types: dict[str, str] = {}
  if plan_dir is None:
    return constants, const_types
  for mod in set(sys.modules.values()):
    src = getattr(mod, '__file__', None)
    if not src:
      continue
    if not _is_local_path(src, plan_dir) and not _is_ifed_module(mod):
      continue
    for name in dir(mod):
      obj = getattr(mod, name, None)
      members = _is_foldable_enum(obj)
      if members:
        constants[name] = members
        const_types[name] = "int"
  return constants, const_types


def _dotted_name(node) -> str:
  if isinstance(node, libcst.Name):
    return node.value
  if isinstance(node, libcst.Attribute):
    return _dotted_name(node.value) + "." + node.attr.value
  return ""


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
    tree = libcst.parse_module(src)
  except (OSError, libcst.ParserSyntaxError):
    return ifed_aliases, bare_imported

  for stmt in tree.body:
    if not isinstance(stmt, libcst.SimpleStatementLine):
      continue
    for item in stmt.body:
      if isinstance(item, libcst.Import) and isinstance(item.names, (list, tuple)):
        for alias in item.names:
          if isinstance(alias.name, (libcst.Name, libcst.Attribute)):
            if _dotted_name(alias.name) == "ifed":
              if alias.asname is not None:
                name_node = alias.asname.name if isinstance(alias.asname, libcst.AsName) else alias.asname
                ifed_aliases.add(name_node.value if isinstance(name_node, libcst.Name) else _dotted_name(alias.name))
              else:
                ifed_aliases.add("ifed")
      elif isinstance(item, libcst.ImportFrom):
        mod = item.module
        if mod is not None and _dotted_name(mod) == "ifed" and not item.relative:
          if isinstance(item.names, (list, tuple)):
            for alias in item.names:
              aname = alias.name.value if isinstance(alias.name, libcst.Name) else ""
              if aname in ("load_params", "dump_params") and alias.asname is None:
                bare_imported.add(aname)

  return ifed_aliases, bare_imported


def _dataset_field_types(dataset_class) -> dict[str, str]:
  fields = getattr(dataset_class, 'schema', None)
  if not fields:
    return {}
  return {f.name: f.dtype for f in fields}


def _extract_dataset_schema(dataset_class) -> list[dict]:
  fields = getattr(dataset_class, 'schema', None)
  if not fields:
    return []
  result = []
  for f in fields:
    entry: dict = {"name": f.name, "type": f.dtype}
    if f.shape:
      entry["shape"] = list(f.shape)
    result.append(entry)
  return result


def _extract_config(config, source_datasets) -> dict:
  result = config._to_json()

  datasets: dict = {}
  # Sorted so the emitted order matches the std::map order the agent reads.
  for _, ds_class_name, ds_class in sorted(source_datasets, key=lambda d: d[1]):
    schema = _extract_dataset_schema(ds_class)
    datasets[ds_class_name] = {"fields": schema}
  result["datasets"] = datasets

  return result
