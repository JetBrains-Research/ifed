import ast
import dataclasses
import importlib.util
import inspect
import io
import json
import os
import sys
import textwrap
from typing import get_type_hints
import torch


def compile_plan(plan_path: str, model_output: str, model_class_output: str):
  plan_dir = os.path.dirname(os.path.abspath(plan_path))
  os.chdir(plan_dir)
  plan = _load_plan(plan_path)

  model_class = find_model_class(plan)
  _reject_reserved_method_names(model_class)
  _prepare_loss_method(model_class)
  _prepare_load_dump_methods(model_class)
  config = _validate_federate_config(model_class)
  evaluate_present = _validate_evaluate_method(model_class, config)

  forward_bindings = _inspect_dataset_params(model_class.forward)
  loss_bindings = _inspect_dataset_params(model_class.loss)

  preprocess_info = _inspect_preprocess(model_class)
  _validate_context_and_loss(model_class, preprocess_info)

  evaluate_bindings = []
  if evaluate_present:
    evaluate_bindings = _inspect_dataset_params(model_class.evaluate)

  wrapper = _generate_wrapper(
    model_class, forward_bindings, loss_bindings, preprocess_info,
    config=config, evaluate_bindings=evaluate_bindings,
    evaluate_present=evaluate_present,
    output_dir=plan_dir,
  )
  scripted = torch.jit.script(wrapper)

  buf = io.BytesIO()
  torch.jit.save(scripted, buf)
  with open(model_output, 'wb') as f:
    f.write(buf.getvalue())

  with open(model_class_output, 'w') as f:
    f.write(model_class.__name__)

  if "--export-weights" in sys.argv:
    idx = sys.argv.index("--export-weights")
    weights_output = sys.argv[idx + 1]
    from safetensors.torch import save_file
    model = model_class()
    save_file(dict(model.state_dict()), weights_output)

  if "--extract-config" in sys.argv:
    idx = sys.argv.index("--extract-config")
    config_output = sys.argv[idx + 1]
    config, record_classes, builders = _extract_config(
      plan, model_class, forward_bindings, loss_bindings, preprocess_info,
    )
    config["model_class"] = model_class.__name__

    # Compile builders to TorchScript .pt files
    if builders:
      output_dir = os.path.dirname(model_output)
      _compile_builders(plan, record_classes, builders, output_dir)

    with open(config_output, 'w') as f:
      json.dump(config, f, indent=2)


_plan_dir: str | None = None


def _load_plan(plan_path: str):
  global _plan_dir
  plan_dir = os.path.dirname(os.path.realpath(plan_path))
  _plan_dir = plan_dir
  if plan_dir not in sys.path:
    sys.path.insert(0, plan_dir)
  spec = importlib.util.spec_from_file_location("plan", plan_path)
  plan = importlib.util.module_from_spec(spec)
  sys.modules["plan"] = plan
  spec.loader.exec_module(plan)
  return plan


def _prepare_loss_method(model_class):
  if not hasattr(model_class, 'loss') or not callable(getattr(model_class, 'loss')):
    raise ValueError(f"Model '{model_class.__name__}' must define a loss() method")
  method = getattr(model_class, 'loss')
  if not getattr(method, '_torchscript_modifier', None):
    setattr(model_class, 'loss', torch.jit.export(method))


def _reject_reserved_method_names(model_class):
  """``save`` is reserved by torch::jit::Module — defining it shadows the
  C++ serializer and crashes torch.jit.save with a confusing arity error."""
  if "save" in vars(model_class):
    raise ValueError(
      f"Model '{model_class.__name__}' defines a method named 'save' which is "
      f"reserved by the TorchScript module serializer (torch::jit::Module.save). "
      f"Use 'dump' instead — it is the Python idiom paired with 'load' "
      f"(mirror pickle.dump / json.dump)."
    )


def _prepare_load_dump_methods(model_class):
  """Validate + export-mark load/dump on the user class. AST rewriting of
  their bodies happens later in :func:`_generate_wrapper`."""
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
  """Validate federate() and the AgentState NamedTuple shape (from dump()'s
  return annotation). Returns the FederateConfig — the AST helper rewriter
  needs config.flow to mode-lock the dump expansion."""
  from ifed import FederateConfig, _validate_flow, _validate_agent_state_class

  config = model_class.federate()
  if not isinstance(config, FederateConfig):
    raise ValueError(
      f"federate() must return FederateConfig, got {type(config).__name__}"
    )
  _validate_flow(config.flow)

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
  _validate_agent_state_class(agent_state_cls)
  return config


def _validate_evaluate_method(model_class, config) -> bool:
  from ifed import Flow

  has_method = (
    hasattr(model_class, "evaluate")
    and callable(getattr(model_class, "evaluate"))
  )

  needs_evaluate = False
  flow = config.flow
  if isinstance(flow, Flow.Train) and flow.evaluate is not None:
    needs_evaluate = True

  if needs_evaluate and not has_method:
    raise ValueError(
      f"{model_class.__name__}: Flow.Train(evaluate=...) requires the "
      f"model to define `evaluate(self, output, data, stage: int) -> None`."
    )

  return has_method


def _inspect_dataset_params(method) -> list[tuple[str, type]]:
  """Return [(param_name, dataset_class), ...] for Dataset-annotated params."""
  from ifed import Dataset, _DatasetMeta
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
    if hint is not None and isinstance(hint, _DatasetMeta) and issubclass(hint, Dataset):
      result.append((name, hint))
  return result


# Preprocess context = preprocess()'s return class; must be @dataclass with
# all fields torch.Tensor.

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
  """Return ``{method, dataset_params, context_class, context_fields}`` or None."""
  from ifed import Dataset, _DatasetMeta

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
    if isinstance(hint, _DatasetMeta) and issubclass(hint, Dataset):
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
  """The context param must sit at position 2 of loss() (right after output).
  Returns (ctx_name, ctx_cls) or (None, None); raises on mismatches."""
  from ifed import Dataset, _DatasetMeta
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
    return isinstance(hint, _DatasetMeta) and issubclass(hint, Dataset)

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


def find_model_class(module):
  import torch.nn as nn
  for name in dir(module):
    obj = getattr(module, name)
    if (isinstance(obj, type) and issubclass(obj, nn.Module) and obj is not nn.Module
        and hasattr(obj, "federate") and callable(getattr(obj, "federate"))):
      return obj
  raise ValueError("No nn.Module subclass with a federate() method found in plan.py")


def _is_user_named_tuple(cls) -> bool:
  """User-defined NamedTuple defined in the plan module or any sibling .py
  file under the plan directory; excludes typing.NamedTuple, bare tuple, and
  auto-generated Dataset.Record classes."""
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
  """User NamedTuple types referenced by cls's field annotations (direct or
  via generic __args__). Resolution failures yield no edges."""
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
  """User NamedTuples in topological order (deps first); excludes model_class."""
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
      # Cycle — bail without raising; better to skip than fail compile.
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
  """Topo-ordered source for user NamedTuples reachable from model_class."""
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


class _DatasetRewriter(ast.NodeTransformer):
  """Rewrites Dataset- and context-typed params to Dict[str, Tensor], drops
  @staticmethod/@classmethod methods, rewrites preprocess() return-class
  construction into a dict literal."""

  def __init__(
    self,
    rewrites: dict[str, list[tuple[str, type]]],
    context_params: dict[str, tuple[str, list[str]]] | None = None,
    preprocess_return_cls: type | None = None,
  ):
    super().__init__()
    self._param_fields: dict[str, set[str]] = {}
    self._param_ds_names: dict[str, str] = {}
    for method_name, bindings in rewrites.items():
      for param_name, ds_cls in bindings:
        self._param_ds_names[param_name] = ds_cls.__name__
        self._param_fields[param_name] = {f.name for f in ds_cls._get_fields()}

    self._context_params: dict[str, tuple[str, list[str]]] = context_params or {}

    self._current_method: str | None = None

    self._method_depth: int = 0

    self._preprocess_return_cls_name: str | None = (
      preprocess_return_cls.__name__ if preprocess_return_cls is not None else None
    )

    self._eval_stage_values = {
      "BEFORE_TRAIN": 1,
      "AFTER_EPOCH": 2,
      "AFTER_TRAIN": 4,
    }

  def visit_FunctionDef(self, node: ast.FunctionDef) -> ast.AST | None:
    for dec in node.decorator_list:
      if isinstance(dec, ast.Name) and dec.id in ("staticmethod", "classmethod"):
        return None
      if isinstance(dec, ast.Attribute) and dec.attr in ("staticmethod", "classmethod"):
        return None

    prev_method = self._current_method
    is_top_level = (self._method_depth == 0)
    self._method_depth += 1
    if is_top_level:
      self._current_method = node.name
    try:
      for arg in node.args.args:
        if arg.arg in self._param_ds_names and arg.annotation is not None:
          arg.annotation = self._dict_tensor_annotation()

      ctx_entry = self._context_params.get(node.name)
      if is_top_level and ctx_entry is not None:
        ctx_param_name, _ = ctx_entry
        for arg in node.args.args:
          if arg.arg == ctx_param_name and arg.annotation is not None:
            arg.annotation = self._dict_tensor_annotation()

      if is_top_level and node.name == "preprocess" and self._preprocess_return_cls_name is not None:
        if node.returns is not None:
          node.returns = self._dict_tensor_annotation()

      for arg in node.args.args:
        if arg.annotation is not None:
          arg.annotation = self._rewrite_eval_stage_annotation(arg.annotation)

      self.generic_visit(node)
      return node
    finally:
      self._method_depth -= 1
      if is_top_level:
        self._current_method = prev_method

  def _dict_tensor_annotation(self) -> ast.AST:
    return ast.Subscript(
      value=ast.Name(id="Dict", ctx=ast.Load()),
      slice=ast.Tuple(
        elts=[
          ast.Name(id="str", ctx=ast.Load()),
          ast.Attribute(
            value=ast.Name(id="torch", ctx=ast.Load()),
            attr="Tensor",
            ctx=ast.Load(),
          ),
        ],
        ctx=ast.Load(),
      ),
      ctx=ast.Load(),
    )

  def _rewrite_eval_stage_annotation(self, node):
    if isinstance(node, ast.Name) and node.id == "EvalStage":
      return ast.Name(id="int", ctx=ast.Load())
    if (isinstance(node, ast.Attribute) and node.attr == "EvalStage"
        and isinstance(node.value, ast.Name) and node.value.id == "ifed"):
      return ast.Name(id="int", ctx=ast.Load())
    return node

  def visit_Attribute(self, node: ast.Attribute) -> ast.AST:
    self.generic_visit(node)
    # EvalStage.BEFORE_TRAIN etc. -> integer literal
    if (isinstance(node.value, ast.Name) and node.value.id == "EvalStage"
        and node.attr in self._eval_stage_values):
      return ast.Constant(value=self._eval_stage_values[node.attr])
    # ifed.EvalStage.X -> integer literal
    if (isinstance(node.value, ast.Attribute)
        and isinstance(node.value.value, ast.Name)
        and node.value.value.id == "ifed"
        and node.value.attr == "EvalStage"
        and node.attr in self._eval_stage_values):
      return ast.Constant(value=self._eval_stage_values[node.attr])
    if (isinstance(node.value, ast.Name) and
        node.value.id in self._param_fields and
        node.attr in self._param_fields[node.value.id]):
      return ast.Subscript(
        value=node.value,
        slice=ast.Constant(value=node.attr),
        ctx=node.ctx,
      )
    if self._current_method is not None:
      ctx_entry = self._context_params.get(self._current_method)
      if ctx_entry is not None:
        ctx_param_name, ctx_fields = ctx_entry
        if (isinstance(node.value, ast.Name) and
            node.value.id == ctx_param_name and
            node.attr in ctx_fields):
          return ast.Subscript(
            value=node.value,
            slice=ast.Constant(value=node.attr),
            ctx=node.ctx,
          )
    return node

  def visit_Return(self, node: ast.Return) -> ast.AST:
    self.generic_visit(node)
    if (self._current_method == "preprocess"
        and self._preprocess_return_cls_name is not None
        and node.value is not None
        and isinstance(node.value, ast.Call)
        and isinstance(node.value.func, ast.Name)
        and node.value.func.id == self._preprocess_return_cls_name):
      call = node.value
      keys: list[ast.AST] = []
      values: list[ast.AST] = []
      for kw in call.keywords:
        if kw.arg is None:
          return node
        keys.append(ast.Constant(value=kw.arg))
        values.append(kw.value)
      # Positional context construction would require positional->field
      # mapping we don't have; require kwargs (idiomatic for dataclasses).
      if call.args:
        raise ValueError(
          "preprocess() must construct its context return value with keyword "
          "arguments only (e.g., return PPOContext(advantage=adv, old_value=v))."
        )
      new_node = ast.Return(value=ast.Dict(keys=keys, values=values))
      return ast.copy_location(new_node, node)
    return node


def _generate_wrapper(model_class, forward_bindings, loss_bindings, preprocess_info=None,
                       config=None, evaluate_bindings=None, evaluate_present=False,
                       output_dir=None):
  """Rewrite the model class via AST: Dataset/context annotations -> Dict[str, Tensor],
  expand load_params/dump_params helpers, drop @staticmethod/@classmethod, etc.
  Returns an instance ready for torch.jit.script."""
  class_source = textwrap.dedent(_get_class_source(model_class))
  tree = ast.parse(class_source)

  rewrites = {}
  for param_name, ds_cls in forward_bindings:
    rewrites.setdefault("forward", []).append((param_name, ds_cls))
  for param_name, ds_cls in loss_bindings:
    rewrites.setdefault("loss", []).append((param_name, ds_cls))
  if evaluate_bindings:
    for param_name, ds_cls in evaluate_bindings:
      rewrites.setdefault("evaluate", []).append((param_name, ds_cls))

  preprocess_return_cls = None
  context_params: dict[str, tuple[str, list[str]]] = {}
  if preprocess_info is not None:
    for param_name, ds_cls in preprocess_info["dataset_params"]:
      rewrites.setdefault("preprocess", []).append((param_name, ds_cls))
    preprocess_return_cls = preprocess_info["context_class"]
    ctx_param_name = preprocess_info.get("loss_ctx_param")
    if ctx_param_name is not None:
      context_params["loss"] = (ctx_param_name, preprocess_info["context_fields"])

  transformer = _DatasetRewriter(rewrites, context_params, preprocess_return_cls)
  tree = transformer.visit(tree)
  ast.fix_missing_locations(tree)

  # Param paths and weights-vs-grads mode are mode-locked at compile time
  # via Flow; frozen subtrees are filtered before emission.
  from ifed import Flow, _detect_frozen_param_prefixes, _is_frozen
  helper_model = model_class()
  prefixes, exacts = _detect_frozen_param_prefixes(helper_model)
  param_paths = [
    name for name, _ in helper_model.named_parameters()
    if not _is_frozen(name, prefixes, exacts)
  ]
  if config is None:
    config = model_class.federate()
  use_grads = isinstance(config.flow, Flow.Train) and config.flow.optimizer is None

  named_tuple_sources = _collect_user_named_tuple_sources(model_class)

  ifed_aliases, bare_imported = _detect_ifed_import_context(model_class)

  helper_rewriter = _IfedHelperRewriter(
    param_paths,
    use_grads=use_grads,
    ifed_aliases=ifed_aliases,
    bare_imported=bare_imported,
  )
  tree = helper_rewriter.visit(tree)
  ast.fix_missing_locations(tree)

  new_source = ast.unparse(tree)

  # User NamedTuples (AgentState/AggrState/...) used in load/dump signatures
  # must be in the wrapper module's namespace at exec time.
  preamble = (
    "import torch\n"
    "import torch.nn as nn\n"
    "import torch.nn.functional as F\n"
    "from typing import Dict, NamedTuple\n"
    "\n"
  )
  preamble += "BEFORE_TRAIN: int = 1\nAFTER_EPOCH: int = 2\nAFTER_TRAIN: int = 4\n\n"
  if named_tuple_sources:
    preamble = preamble + "\n\n".join(named_tuple_sources) + "\n\n"
  full_source = preamble + new_source

  if output_dir is None:
    output_dir = os.path.dirname(os.path.abspath(__file__))
  os.makedirs(output_dir, exist_ok=True)
  wrapper_path = os.path.join(output_dir, "wrapper.py")
  with open(wrapper_path, "w") as f:
    f.write(full_source)

  spec = importlib.util.spec_from_file_location("_wrapper", wrapper_path)
  mod = importlib.util.module_from_spec(spec)
  spec.loader.exec_module(mod)
  wrapper_cls = getattr(mod, model_class.__name__)

  # Re-mark exports on the wrapper class — it is a fresh re-import, so
  # the marks set on the user's original class (in _prepare_*) don't carry over.
  if hasattr(wrapper_cls, 'loss'):
    method = getattr(wrapper_cls, 'loss')
    if callable(method) and not getattr(method, '_torchscript_modifier', None):
      setattr(wrapper_cls, 'loss', torch.jit.export(method))

  if preprocess_info is not None and hasattr(wrapper_cls, 'preprocess'):
    method = getattr(wrapper_cls, 'preprocess')
    if callable(method) and not getattr(method, '_torchscript_modifier', None):
      setattr(wrapper_cls, 'preprocess', torch.jit.export(method))

  if hasattr(wrapper_cls, 'load'):
    method = getattr(wrapper_cls, 'load')
    if callable(method) and not getattr(method, '_torchscript_modifier', None):
      setattr(wrapper_cls, 'load', torch.jit.export(method))
  if hasattr(wrapper_cls, 'dump'):
    method = getattr(wrapper_cls, 'dump')
    if callable(method) and not getattr(method, '_torchscript_modifier', None):
      setattr(wrapper_cls, 'dump', torch.jit.export(method))
  if evaluate_present and hasattr(wrapper_cls, 'evaluate'):
    method = getattr(wrapper_cls, 'evaluate')
    if callable(method) and not getattr(method, '_torchscript_modifier', None):
      setattr(wrapper_cls, 'evaluate', torch.jit.export(method))

  return wrapper_cls()


def _attr_chain(path: str) -> ast.AST:
  """Dotted path -> chain of Attribute/Subscript. Numeric segments become
  Subscript (for ModuleList/Sequential indexing); names become Attribute."""
  node: ast.AST = ast.Name(id="self", ctx=ast.Load())
  for part in path.split("."):
    if part.isdigit():
      node = ast.Subscript(
        value=node,
        slice=ast.Constant(value=int(part)),
        ctx=ast.Load(),
      )
    else:
      node = ast.Attribute(value=node, attr=part, ctx=ast.Load())
  return node


def _load_stmt(path: str, arg_expr: ast.AST) -> ast.stmt:
  """``self.<path>.data.copy_(<arg_expr>["<path>"])``."""
  target = _attr_chain(path)
  return ast.Expr(value=ast.Call(
    func=ast.Attribute(
      value=ast.Attribute(value=target, attr="data", ctx=ast.Load()),
      attr="copy_",
      ctx=ast.Load(),
    ),
    args=[ast.Subscript(
      value=arg_expr,
      slice=ast.Constant(value=path),
      ctx=ast.Load(),
    )],
    keywords=[],
  ))


def _detach_clone(expr: ast.AST) -> ast.AST:
  return ast.Call(
    func=ast.Attribute(
      value=ast.Call(
        func=ast.Attribute(value=expr, attr="detach", ctx=ast.Load()),
        args=[], keywords=[],
      ),
      attr="clone",
      ctx=ast.Load(),
    ),
    args=[], keywords=[],
  )


def _dump_dict_expr(param_paths: list[str], use_grads: bool) -> ast.AST:
  """Compile-time-baked ``Dict[str, Tensor]`` literal: weights or grads
  per Flow. No runtime branching or Optional narrowing."""
  values: list[ast.AST] = []
  for path in param_paths:
    base = _attr_chain(path)
    if use_grads:
      target = ast.Attribute(value=base, attr="grad", ctx=ast.Load())
    else:
      target = base
    values.append(_detach_clone(target))
  return ast.Dict(
    keys=[ast.Constant(value=p) for p in param_paths],
    values=values,
  )


def _detect_ifed_import_context(model_class) -> tuple[set[str], set[str]]:
  """Walk the model class's module top-level imports.

  Returns ``(ifed_aliases, bare_imported)`` — names bound to the ifed
  module (qualified form) and the subset of ``{load_params, dump_params}``
  pulled in via ``from ifed import ...`` (bare-name form). Aliased
  ``from ifed import X as Y`` does not land in ``bare_imported``.
  """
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
    # Top-level imports only; nested ones don't bind at module scope.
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


class _IfedHelperRewriter(ast.NodeTransformer):
  """Expand ``load_params(self, X)`` / ``dump_params(self)`` (qualified or
  bare-name form) into compile-time-baked per-parameter copy_/detach.clone()
  bodies. Mode (weights/grads) and param paths (frozen-filtered) are locked
  at construction time from Flow."""

  def __init__(
    self,
    param_paths: list[str],
    use_grads: bool,
    ifed_aliases: set[str] | None = None,
    bare_imported: set[str] | None = None,
  ):
    super().__init__()
    self._param_paths = param_paths
    self._use_grads = use_grads
    self._ifed_aliases: set[str] = ifed_aliases if ifed_aliases is not None else {"ifed"}
    self._bare_imported: set[str] = bare_imported if bare_imported is not None else set()

  def _is_ifed_attr_call(self, call: ast.AST, name: str) -> bool:
    return (isinstance(call, ast.Call)
        and isinstance(call.func, ast.Attribute)
        and isinstance(call.func.value, ast.Name)
        and call.func.value.id in self._ifed_aliases
        and call.func.attr == name)

  def _is_ifed_bare_call(self, call: ast.AST, name: str) -> bool:
    return (isinstance(call, ast.Call)
        and isinstance(call.func, ast.Name)
        and call.func.id == name
        and name in self._bare_imported)

  def _is_ifed_helper_call(self, call: ast.AST, name: str) -> bool:
    return self._is_ifed_attr_call(call, name) or self._is_ifed_bare_call(call, name)

  def _validate_self_arg(self, call: ast.Call, label: str) -> None:
    if not call.args:
      raise ValueError(f"{label} must take `self` as first arg; got no args")
    first = call.args[0]
    if not (isinstance(first, ast.Name) and first.id == "self"):
      raise ValueError(
        f"{label} can only be called inline as `{label}(self, ...)` from a "
        f"method of the model class — this call site has a non-`self` "
        f"first argument: {ast.unparse(first)}"
      )

  def visit_FunctionDef(self, node: ast.FunctionDef) -> ast.AST:
    new_body: list[ast.stmt] = []
    for stmt in node.body:
      if (isinstance(stmt, ast.Expr)
          and self._is_ifed_helper_call(stmt.value, "load_params")):
        call = stmt.value
        self._validate_self_arg(call, "load_params")
        if len(call.args) < 2:
          raise ValueError("load_params(self, X) requires 2 args")
        state_arg = call.args[1]
        for path in self._param_paths:
          new_body.append(_load_stmt(path, state_arg))
        continue
      new_body.append(self.visit(stmt))
    node.body = new_body
    return node

  def visit_Call(self, node: ast.Call) -> ast.AST:
    self.generic_visit(node)
    if self._is_ifed_helper_call(node, "dump_params"):
      self._validate_self_arg(node, "dump_params")
      return _dump_dict_expr(self._param_paths, self._use_grads)
    return node


def _compile_builders(plan, record_classes: dict[str, type], builders: dict, output_dir: str) -> dict[str, str]:
  """Compile each Dataset.make() to a TorchScript builder .pt; returns
  {dataset_name: pt_path}."""
  builders_dir = os.path.join(output_dir, "builders")
  builder_pts = {}

  for ds_name, builder_info in builders.items():
    cls = record_classes.get(ds_name)
    if cls is None:
      continue

    make_fn = _resolve_make(cls)
    if make_fn is None:
      continue

    kind = builder_info.get("kind")
    try:
      os.makedirs(builders_dir, exist_ok=True)
      if kind == "transformer":
        base_cls = _resolve_base_class(make_fn)
        if base_cls is None:
          continue
        scripted = _script_builder(cls, base_cls, builders_dir)
      else:
        scripted = _script_builder(cls, None, builders_dir)

      pt_path = os.path.join(builders_dir, f"{ds_name}.pt")
      torch.jit.save(scripted, pt_path)
      builder_pts[ds_name] = pt_path
      print(f"  Compiled builder: {cls.__name__}.make -> {pt_path}", file=sys.stderr)
    except Exception as e:
      err_msg = str(e).strip().split('\n')[0]
      raise ValueError(
        f"Failed to compile {cls.__name__}.make to TorchScript: {err_msg}"
      ) from e

  return builder_pts


def _resolve_base_class(make_fn):
  """Base Dataset class from make()'s first parameter annotation."""
  from typing import get_type_hints
  from ifed import Dataset, _DatasetMeta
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
    # NamedTuple — find parent Dataset via the auto-generated __qualname__.
    qualname = getattr(param_type, '__qualname__', '')
    if '.Record' in qualname:
      parent_name = qualname.rsplit('.Record', 1)[0]
      plan_module = sys.modules.get('plan')
      if plan_module:
        parent_cls = getattr(plan_module, parent_name, None)
        if parent_cls is not None and isinstance(parent_cls, _DatasetMeta) and issubclass(parent_cls, Dataset):
          return parent_cls
    return None
  if isinstance(param_type, _DatasetMeta) and issubclass(param_type, Dataset):
    return param_type
  return None


def _resolve_make(cls):
  from ifed import Dataset, _DatasetMeta
  make = getattr(cls, "make", None)
  if make is None:
    return None
  static_attr = inspect.getattr_static(cls, "make")
  if isinstance(static_attr, classmethod):
    return make
  if callable(static_attr):
    return make
  return None


def _get_record_fields(cls):
  from ifed import Dataset, _DatasetMeta
  if isinstance(cls, _DatasetMeta) and issubclass(cls, Dataset):
    return [f.name for f in cls._get_fields()]
  raise ValueError(f"{cls.__name__} is not a Dataset subclass")


def _get_state_vars(cls):
  from ifed import State, Dataset, _DatasetMeta
  if isinstance(cls, _DatasetMeta) and issubclass(cls, Dataset):
    result = {}
    for name in vars(cls):
      val = getattr(cls, name)
      if isinstance(val, State):
        result[name] = 0
    return result
  raise ValueError(f"{cls.__name__} is not a Dataset subclass")


def _load_builder_template():
  from jinja2 import Environment, FileSystemLoader
  template_dir = os.path.dirname(os.path.abspath(__file__))
  env = Environment(loader=FileSystemLoader(template_dir), keep_trailing_newline=True)
  return env.get_template("builder_template.py.tmpl")


class _BuilderRewriter(ast.NodeTransformer):
  """make() -> _make() with cls→self for legacy @classmethod, plus
  Dataset.Record → Dataset rewrites in calls and annotations."""

  def __init__(self, record_name: str, base_name: str | None, is_classmethod: bool):
    super().__init__()
    self._record_name = record_name
    self._base_name = base_name
    self._is_classmethod = is_classmethod
    self._dataset_names = {record_name}
    if base_name:
      self._dataset_names.add(base_name)

  def visit_FunctionDef(self, node: ast.FunctionDef) -> ast.AST:
    node.decorator_list = [
      d for d in node.decorator_list
      if not (isinstance(d, ast.Name) and d.id == "classmethod")
    ]
    if node.name == "make":
      node.name = "_make"
    if self._is_classmethod and node.args.args:
      first = node.args.args[0]
      if first.arg == "cls":
        first.arg = "self"
    for arg in node.args.args:
      if arg.annotation:
        arg.annotation = self._rewrite_record_ref(arg.annotation)
    if node.returns:
      node.returns = self._rewrite_record_ref(node.returns)
    self.generic_visit(node)
    return node

  def visit_Name(self, node: ast.Name) -> ast.AST:
    if self._is_classmethod and node.id == "cls":
      node.id = "self"
    return node

  def visit_Call(self, node: ast.Call) -> ast.AST:
    self.generic_visit(node)
    if (self._is_classmethod and
        isinstance(node.func, ast.Name) and node.func.id == "cls"):
      node.func.id = self._record_name
    if (isinstance(node.func, ast.Attribute) and
        node.func.attr == "Record" and
        isinstance(node.func.value, ast.Name) and
        node.func.value.id in self._dataset_names):
      node.func = ast.Name(id=node.func.value.id, ctx=ast.Load())
    return node

  def visit_Attribute(self, node: ast.Attribute) -> ast.AST:
    self.generic_visit(node)
    if (node.attr == "Record" and
        isinstance(node.value, ast.Name) and
        node.value.id in self._dataset_names):
      return ast.copy_location(ast.Name(id=node.value.id, ctx=node.ctx), node)
    return node

  def _rewrite_record_ref(self, node: ast.AST) -> ast.AST:
    """Handles both real AST nodes and string forward refs like
    ``"Optional[Normalized.Record]"``."""
    if isinstance(node, ast.Constant) and isinstance(node.value, str):
      s = node.value
      for name in self._dataset_names:
        s = s.replace(f"{name}.Record", name)
      node.value = s
      return node
    return self.visit(node)


def _make_source(record_cls, base_cls=None) -> str:
  from ifed import Dataset, _DatasetMeta
  make_fn = _resolve_make(record_cls)
  src = textwrap.dedent(inspect.getsource(make_fn))

  is_classmethod = isinstance(inspect.getattr_static(record_cls, 'make', None), classmethod)
  base_name = base_cls.__name__ if base_cls else None

  tree = ast.parse(src)
  rewriter = _BuilderRewriter(record_cls.__name__, base_name, is_classmethod)
  tree = rewriter.visit(tree)
  ast.fix_missing_locations(tree)
  src = ast.unparse(tree)

  return "\n".join("    " + line for line in src.strip().split("\n"))


def _script_builder(record_cls, base_cls, output_dir):
  """Render builder_template.py.tmpl with Jinja2, then torch.jit.script."""
  out_fields = _get_record_fields(record_cls)
  state_vars = _get_state_vars(record_cls)

  if base_cls is not None:
    base_fields = _get_record_fields(base_cls)
    unpack = ", ".join(f'{n}=d["{n}"]' for n in base_fields)
    forward_call = f"out = self._make({base_cls.__name__}({unpack}))"
  else:
    base_fields = []
    forward_call = "out = self._make()"

  template = _load_builder_template()
  code = template.render(
    base_record_name=base_cls.__name__ if base_cls else None,
    base_fields=base_fields,
    output_record_name=record_cls.__name__,
    output_fields=out_fields,
    state_vars=[(n, type(v).__name__) for n, v in state_vars.items()],
    state_init=[(n, repr(v)) for n, v in state_vars.items()],
    make_method=_make_source(record_cls, base_cls),
    forward_call=forward_call,
    pack="{" + ", ".join(f'"{n}": out.{n}' for n in out_fields) + "}",
  )

  os.makedirs(output_dir, exist_ok=True)
  src_path = os.path.join(output_dir, f"{record_cls.__name__}.py")
  with open(src_path, "w") as f:
    f.write(code)

  spec = importlib.util.spec_from_file_location("_builder", src_path)
  mod = importlib.util.module_from_spec(spec)
  spec.loader.exec_module(mod)
  return torch.jit.script(mod.Builder())


def _extract_config(
  plan, model_class, forward_bindings, loss_bindings, preprocess_info=None,
) -> tuple[dict, dict[str, type], dict]:
  """Returns (config_json, record_classes, builders)."""
  from ifed import Field, FederateConfig, Dataset, _DatasetMeta, _field_to_json, Flow

  if not hasattr(model_class, 'federate') or not callable(getattr(model_class, 'federate')):
    raise ValueError("Model class must define a federate() staticmethod returning FederateConfig")
  config = model_class.federate()

  if not isinstance(config, FederateConfig):
    raise ValueError(f"federate() must return FederateConfig, got {type(config).__name__}")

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
  result["preprocess_context_size_limit_bytes"] = int(
    getattr(
      config,
      "preprocess_context_size_limit_bytes",
      FederateConfig.DEFAULT_PREPROCESS_CONTEXT_SIZE_LIMIT_BYTES,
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


def _detect_builders(plan, record_classes: dict[str, type]) -> dict:
  from ifed import Dataset, _DatasetMeta
  builders = {}
  for ds_name, cls in record_classes.items():
    make_fn = _resolve_make(cls)
    if make_fn is None:
      continue

    base_cls = _resolve_base_class(make_fn)
    if base_cls is not None and base_cls is not cls:
      if isinstance(base_cls, _DatasetMeta) and issubclass(base_cls, Dataset):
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


if __name__ == "__main__":
  if len(sys.argv) < 4:
    print(f"Usage: {sys.argv[0]} <plan.py> <model_output.pt> <model_class_output.txt> [--export-weights <path>] [--extract-config <path>]", file=sys.stderr)
    sys.exit(1)
  # Resolve all path arguments to absolute before compile_plan does chdir.
  for i in range(1, len(sys.argv)):
    if sys.argv[i].startswith("-"):
      continue
    if i > 1 and sys.argv[i - 1].startswith("-"):
      sys.argv[i] = os.path.abspath(sys.argv[i])
      continue
    sys.argv[i] = os.path.abspath(sys.argv[i])
  compile_plan(sys.argv[1], sys.argv[2], sys.argv[3])
