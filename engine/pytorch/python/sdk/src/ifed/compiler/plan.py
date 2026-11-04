"""Plan loading, detection, validation, and config extraction."""

import ast
import contextlib
import glob
import hashlib
import importlib.util
import inspect
import os
import pathlib
import re
import sys
import textwrap
from types import ModuleType
from typing import get_type_hints

import torch.nn as nn

from ifed.compiler.duck import (
  is_dataset_meta,
  is_eval_context,
  is_flow_evaluate,
  is_flow_train,
  validate_agent_state_class,
  validate_federate_config,
)


def _normalize_dist(name: str) -> str:
  return name.strip().lower().replace("-", "_")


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
  unique: list[pathlib.Path] = []
  seen_paths: set[str] = set()
  for py_file in py_files:
    real = os.path.realpath(str(py_file))
    if real in seen_paths or py_file.stem.startswith("_"):
      continue
    seen_paths.add(real)
    unique.append(py_file)

  by_stem = {f.stem: f for f in unique}
  cycles: list[list] = []
  ordered = _topo_sort(
    by_stem, lambda stem: _sibling_imports(by_stem[stem], by_stem.keys()), cycles=cycles,
  )

  modules: dict[str, object] = {}
  with _importable(plan_dir, dirs, [f.stem for f in ordered]):
    for py_file in ordered:
      try:
        modules[py_file.stem] = _import_plan_module(py_file)
      except (ImportError, AttributeError) as e:
        if isinstance(e, ModuleNotFoundError):
          raise
        target = (e.name if isinstance(e, ImportError)
                  else e.obj.__name__ if isinstance(e.obj, ModuleType) else None)
        name_to_stem = {name: stem for stem, path in by_stem.items()
                        for name in (stem, _module_name(path))}
        target_stem = name_to_stem.get(target)
        if target_stem is None or not any(target_stem in cycle for cycle in cycles):
          raise
        # A cycle is relevant only when the error refers to a module whose body
        # was still executing. A missing name on an already loaded sibling is
        # an ordinary import/attribute error, even if the sibling is in a cycle.
        executing = []
        traceback = e.__traceback__
        while traceback is not None:
          if traceback.tb_frame.f_code.co_name == "<module>":
            executing.append(traceback.tb_frame.f_globals.get("__name__"))
          traceback = traceback.tb_next
        if target in executing:
          # Overlapping static cycles need not follow the import path that failed.
          path = [name_to_stem[name] for name in executing if name in name_to_stem]
          cycle = path[path.index(target_stem):] + [target_stem]
          raise ValueError(f"Circular dependency detected: {' -> '.join(cycle)}") from e
        raise
  return [modules[f.stem] for f in unique], plan_dir


@contextlib.contextmanager
def _importable(plan_dir: str, dirs: set, stems: list):
  """Make the plan importable, and leave the process as it was found.

  A plan may read its own files while its module body runs, and its siblings import each
  other by plain name, so the working directory, sys.path and the plain-name aliases all
  matter - but only while loading. The plan's modules keep their own unique names
  afterwards, which is what pickling and the state codec refer to.
  """
  previous_cwd = os.getcwd()
  added = [d for d in dirs | {plan_dir} if d not in sys.path]
  previous_aliases = {stem: sys.modules.get(stem) for stem in stems}
  sys.path[:0] = added
  os.chdir(plan_dir)
  try:
    yield
  finally:
    os.chdir(previous_cwd)
    for d in added:
      if d in sys.path:
        sys.path.remove(d)
    for stem, previous in previous_aliases.items():
      if previous is None:
        sys.modules.pop(stem, None)
      else:
        sys.modules[stem] = previous


def _module_name(py_file: pathlib.Path) -> str:
  """Unique per file content, so two plans never claim one TorchScript qualified
  name, and the same plan always produces the same artifact."""
  digest = hashlib.sha256(py_file.read_bytes()).hexdigest()[:12]
  stem = re.sub(r"\W", "_", py_file.stem)
  return f"_ifed_plan_{stem}_{digest}"


def _sibling_imports(py_file: pathlib.Path, stems) -> set[str]:
  """Plan files this one imports. Loading depends on them being executed first."""
  try:
    tree = ast.parse(py_file.read_text())
  except (OSError, SyntaxError):
    return set()
  deps = set()
  for node in ast.walk(tree):
    if isinstance(node, ast.ImportFrom) and node.module and not node.level:
      deps.add(node.module.split(".")[0])
    elif isinstance(node, ast.Import):
      deps.update(a.name.split(".")[0] for a in node.names)
  return {d for d in deps if d in stems and d != py_file.stem}


def _import_plan_module(py_file: pathlib.Path):
  real = os.path.realpath(str(py_file))
  mod_name = _module_name(py_file)
  existing = sys.modules.get(mod_name)
  if existing is not None and os.path.realpath(getattr(existing, "__file__", "")) == real:
    return existing

  spec = importlib.util.spec_from_file_location(mod_name, str(py_file))
  mod = importlib.util.module_from_spec(spec)
  sys.modules[mod_name] = mod
  # siblings import by plain name, so alias it to this very object; loading in
  # dependency order means the alias is already executed when they reach it
  # Siblings import by plain name, so alias this very object onto the stem: loading in
  # dependency order means the alias is already executed when they reach it, and the plan
  # keeps one identity instead of a second copy imported through sys.path.
  sys.modules[py_file.stem] = mod
  spec.loader.exec_module(mod)
  return mod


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
      f"Typical body looks like `load_params(state.params)` plus any custom "
      f"buffer resets — but field names on the state class are user-chosen."
    )
  if not hasattr(model_class, 'dump') or not callable(getattr(model_class, 'dump')):
    raise ValueError(
      f"Model '{model_class.__name__}' must define a dump(self) -> AgentState method. "
      f"Typical body looks like `return AgentState(params=dump_params(), metrics=...)` "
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

  flow = config.flow
  needs_evaluate = is_flow_evaluate(flow) or (
    is_flow_train(flow) and getattr(flow, "evaluate", None) is not None
  )

  if needs_evaluate and not has_method:
    flow_name = "Flow.Evaluate()" if is_flow_evaluate(flow) else "Flow.Train(evaluate=...)"
    raise ValueError(
      f"{model_class.__name__}: {flow_name} requires the "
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


def _topo_sort(items: dict, get_deps, *, cycles: list[list] | None = None) -> list:
  """Order dependencies first; reject cycles unless a list is supplied to record them.

  Plan imports may form valid cycles, so their loader records cycles and lets Python
  execute the modules before deciding whether to report a circular dependency.
  """
  ordered = []
  visited: set = set()
  in_progress: set = set()
  path: list = []

  def _visit(key):
    if key in visited:
      return
    if key in in_progress:
      cycle = path[path.index(key):] + [key]
      if cycles is None:
        raise ValueError(f"Circular dependency detected: {' -> '.join(map(str, cycle))}")
      cycles.append(cycle)
      return
    in_progress.add(key)
    path.append(key)
    for dep in get_deps(key):
      if dep in items:
        _visit(dep)
    path.pop()
    in_progress.remove(key)
    visited.add(key)
    ordered.append(items[key])

  for key in items:
    _visit(key)
  return ordered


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
