import ast
import dataclasses
import enum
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

  model_class = detect(plan)
  _reject_reserved_method_names(model_class)
  _prepare_loss_method(model_class)
  _prepare_load_dump_methods(model_class)
  config = _validate_federate_config(model_class)
  evaluate_present = _validate_evaluate_method(model_class, config)

  forward_bindings = _inspect_dataset_params(model_class.forward)
  if len(forward_bindings) != 1:
    raise ValueError(
      f"{model_class.__name__}.forward() must have exactly one Dataset-typed "
      f"parameter, got {len(forward_bindings)}. Use a converter to combine "
      f"multiple datasets into one."
    )
  loss_bindings = _inspect_dataset_params(model_class.loss)

  preprocess_info = _inspect_preprocess(model_class)
  _validate_context_and_loss(model_class, preprocess_info)

  evaluate_bindings = []
  if evaluate_present:
    evaluate_bindings = _inspect_dataset_params(model_class.evaluate)
    if len(evaluate_bindings) != 1:
      raise ValueError(
        f"{model_class.__name__}.evaluate() must have exactly one Dataset-typed "
        f"parameter, got {len(evaluate_bindings)}."
      )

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
    config, record_classes, converters = _extract_config(
      plan, model_class, forward_bindings, loss_bindings, preprocess_info,
    )
    config["model_class"] = model_class.__name__

    if converters:
      output_dir = os.path.dirname(model_output)
      _compile_converters(plan, converters, record_classes, output_dir)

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


def detect(module) -> type:
  import torch.nn as nn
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


def _string_fields_for_hint(hint) -> set[str]:
  if not isinstance(hint, type):
    return set()
  if hasattr(hint, '_get_fields') and callable(hint._get_fields):
    try:
      return {f.name for f in hint._get_fields() if f.dtype == str}
    except Exception:
      return set()
  return set()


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


def _dict_tensor_ann() -> ast.AST:
  return ast.Subscript(
    value=ast.Name(id="Dict", ctx=ast.Load()),
    slice=ast.Tuple(
      elts=[
        ast.Name(id="str", ctx=ast.Load()),
        ast.Attribute(
          value=ast.Name(id="torch", ctx=ast.Load()),
          attr="Tensor", ctx=ast.Load(),
        ),
      ],
      ctx=ast.Load(),
    ),
    ctx=ast.Load(),
  )


def _validate_self_arg(call: ast.Call, label: str) -> None:
  if not call.args:
    raise ValueError(f"{label} must take `self` as first arg; got no args")
  first = call.args[0]
  if not (isinstance(first, ast.Name) and first.id == "self"):
    raise ValueError(
      f"{label} can only be called inline as `{label}(self, ...)` from a "
      f"method of the model class — this call site has a non-`self` "
      f"first argument: {ast.unparse(first)}"
    )


def _string_column_assign(param_name: str, field_name: str) -> ast.stmt:
  return ast.Assign(
    targets=[ast.Name(id=field_name, ctx=ast.Store())],
    value=ast.Call(
      func=ast.Name(id="StringColumn", ctx=ast.Load()),
      args=[
        ast.Subscript(
          value=ast.Name(id=param_name, ctx=ast.Load()),
          slice=ast.Constant(value=f"{field_name}__offsets"),
          ctx=ast.Load(),
        ),
        ast.Subscript(
          value=ast.Name(id=param_name, ctx=ast.Load()),
          slice=ast.Constant(value=f"{field_name}__data"),
          ctx=ast.Load(),
        ),
      ],
      keywords=[],
    ),
    lineno=0,
  )


class PlanRewriter(ast.NodeTransformer):

  def __init__(
    self,
    erased_params: dict[str, set[str]],
    erased_returns: dict[str, str],
    constants: dict[str, dict[str, object]],
    const_types: dict[str, str],
    qualifiers: set[str],
    macros: dict[str, object],
    macro_bare: set[str],
    string_fields: dict[str, set[str]] | None = None,
  ):
    super().__init__()
    self._erased = erased_params
    self._ret_erased = erased_returns
    self._constants = constants
    self._const_types = const_types
    self._qualifiers = qualifiers
    self._macros = macros
    self._macro_bare = macro_bare
    self._string_fields = string_fields or {}
    self._method: str | None = None
    self._depth = 0

  def visit_FunctionDef(self, node: ast.FunctionDef) -> ast.AST | None:
    for dec in node.decorator_list:
      name = dec.id if isinstance(dec, ast.Name) else getattr(dec, 'attr', None)
      if name in ("staticmethod", "classmethod"):
        return None

    prev, top = self._method, self._depth == 0
    self._depth += 1
    if top:
      self._method = node.name
    try:
      for arg in node.args.args:
        if arg.annotation is not None:
          arg.annotation = self._rewrite_ann(arg.arg, arg.annotation)
      if top and node.name in self._ret_erased and node.returns:
        node.returns = _dict_tensor_ann()

      if top and self._string_fields:
        preamble: list[ast.stmt] = []
        for param_name, str_names in self._string_fields.items():
          if param_name in self._erased:
            for field_name in sorted(str_names):
              preamble.append(_string_column_assign(param_name, field_name))
        if preamble:
          node.body = preamble + node.body

      node.body = self._expand_body(node.body)
      self.generic_visit(node)
      return node
    finally:
      self._depth -= 1
      if top:
        self._method = prev

  def _rewrite_ann(self, param: str, ann: ast.AST) -> ast.AST:
    if param in self._erased:
      return _dict_tensor_ann()
    if isinstance(ann, ast.Name) and ann.id in self._const_types:
      return ast.Name(id=self._const_types[ann.id], ctx=ast.Load())
    if (isinstance(ann, ast.Attribute)
        and isinstance(ann.value, ast.Name)
        and ann.value.id in self._qualifiers
        and ann.attr in self._const_types):
      return ast.Name(id=self._const_types[ann.attr], ctx=ast.Load())
    return ann

  def visit_Attribute(self, node: ast.Attribute) -> ast.AST:
    self.generic_visit(node)
    if isinstance(node.value, ast.Name):
      str_names = self._string_fields.get(node.value.id)
      if str_names and node.attr in str_names:
        return ast.Name(id=node.attr, ctx=node.ctx)
      fields = self._erased.get(node.value.id)
      if fields and node.attr in fields:
        return ast.Subscript(
          value=node.value, slice=ast.Constant(value=node.attr), ctx=node.ctx,
        )
      members = self._constants.get(node.value.id)
      if members and node.attr in members:
        return ast.Constant(value=members[node.attr])
    if (isinstance(node.value, ast.Attribute)
        and isinstance(node.value.value, ast.Name)
        and node.value.value.id in self._qualifiers):
      members = self._constants.get(node.value.attr)
      if members and node.attr in members:
        return ast.Constant(value=members[node.attr])
    return node

  def visit_Return(self, node: ast.Return) -> ast.AST:
    self.generic_visit(node)
    cls_name = self._ret_erased.get(self._method)
    if (cls_name and node.value
        and isinstance(node.value, ast.Call)
        and isinstance(node.value.func, ast.Name)
        and node.value.func.id == cls_name):
      call = node.value
      if call.args:
        raise ValueError(
          f"preprocess() must construct {cls_name} with keyword arguments only."
        )
      if any(kw.arg is None for kw in call.keywords):
        return node
      keys = [ast.Constant(value=kw.arg) for kw in call.keywords]
      vals = [kw.value for kw in call.keywords]
      return ast.copy_location(ast.Return(value=ast.Dict(keys=keys, values=vals)), node)
    return node

  def _is_macro(self, call: ast.Call, name: str) -> bool:
    if isinstance(call.func, ast.Name) and call.func.id == name:
      return name in self._macro_bare
    if (isinstance(call.func, ast.Attribute)
        and isinstance(call.func.value, ast.Name)
        and call.func.value.id in self._qualifiers
        and call.func.attr == name):
      return True
    return False

  def _expand_body(self, body: list[ast.stmt]) -> list[ast.stmt]:
    out: list[ast.stmt] = []
    for stmt in body:
      if isinstance(stmt, ast.Expr) and isinstance(stmt.value, ast.Call):
        for name, macro in self._macros.items():
          if hasattr(macro, 'expand_stmt') and self._is_macro(stmt.value, name):
            out.extend(macro.expand_stmt(stmt.value))
            break
        else:
          out.append(self.visit(stmt))
      else:
        out.append(self.visit(stmt))
    return out

  def visit_Call(self, node: ast.Call) -> ast.AST:
    self.generic_visit(node)
    for name, macro in self._macros.items():
      if hasattr(macro, 'expand_expr') and self._is_macro(node, name):
        return macro.expand_expr(node)
    return node


class _LoadMacro:
  def __init__(self, param_paths: list[str]):
    self._paths = param_paths

  def expand_stmt(self, call: ast.Call) -> list[ast.stmt]:
    _validate_self_arg(call, "load_params")
    if len(call.args) < 2:
      raise ValueError("load_params(self, X) requires 2 args")
    return [_load_stmt(path, call.args[1]) for path in self._paths]


class _DumpMacro:
  def __init__(self, param_paths: list[str], use_grads: bool):
    self._paths = param_paths
    self._grads = use_grads

  def expand_expr(self, call: ast.Call) -> ast.AST:
    _validate_self_arg(call, "dump_params")
    return _dump_dict_expr(self._paths, self._grads)


class _ConverterRewriter(ast.NodeTransformer):

  def __init__(self, dataset_params: dict[str, set[str]], target_name: str,
               string_fields: dict[str, set[str]] | None = None,
               multi_source: bool = False):
    super().__init__()
    self._dataset_params = dataset_params
    self._target_name = target_name
    self._string_fields = string_fields or {}
    self._multi_source = multi_source
    self._merged_param = "_sources"

  def visit_FunctionDef(self, node: ast.FunctionDef) -> ast.AST:
    if self._multi_source:
      kept_args = []
      first_ds = True
      for arg in node.args.args:
        if arg.arg in self._dataset_params:
          if first_ds:
            arg.arg = self._merged_param
            arg.annotation = _dict_tensor_ann()
            kept_args.append(arg)
            first_ds = False
        else:
          kept_args.append(arg)
      node.args.args = kept_args
    else:
      for arg in node.args.args:
        if arg.arg in self._dataset_params and arg.annotation is not None:
          arg.annotation = _dict_tensor_ann()
    if node.returns is not None:
      node.returns = _dict_tensor_ann()

    preamble: list[ast.stmt] = []
    if not self._multi_source:
      for param_name, str_names in self._string_fields.items():
        for field_name in sorted(str_names):
          preamble.append(_string_column_assign(param_name, field_name))
    else:
      for param_name, str_names in self._string_fields.items():
        for field_name in sorted(str_names):
          preamble.append(_string_column_assign(
            self._merged_param, f"{param_name}__{field_name}",
          ))

    if preamble:
      node.body = preamble + node.body

    self.generic_visit(node)
    return node

  def visit_Attribute(self, node: ast.Attribute) -> ast.AST:
    self.generic_visit(node)
    if not self._multi_source:
      if (isinstance(node.value, ast.Name) and
          node.value.id in self._string_fields and
          node.attr in self._string_fields[node.value.id]):
        return ast.Name(id=node.attr, ctx=node.ctx)
      if (isinstance(node.value, ast.Name) and
          node.value.id in self._dataset_params and
          node.attr in self._dataset_params[node.value.id]):
        return ast.Subscript(
          value=node.value,
          slice=ast.Constant(value=node.attr),
          ctx=node.ctx,
        )
    else:
      if (isinstance(node.value, ast.Name) and
          node.value.id in self._string_fields and
          node.attr in self._string_fields[node.value.id]):
        return ast.Name(id=f"{node.value.id}__{node.attr}", ctx=node.ctx)
      if (isinstance(node.value, ast.Name) and
          node.value.id in self._dataset_params and
          node.attr in self._dataset_params[node.value.id]):
        return ast.Subscript(
          value=ast.Name(id=self._merged_param, ctx=ast.Load()),
          slice=ast.Constant(value=f"{node.value.id}__{node.attr}"),
          ctx=node.ctx,
        )
    return node

  def visit_Return(self, node: ast.Return) -> ast.AST:
    self.generic_visit(node)
    if (node.value is not None
        and isinstance(node.value, ast.Call)
        and isinstance(node.value.func, ast.Name)
        and node.value.func.id == self._target_name):
      call = node.value
      keys: list[ast.AST] = []
      values: list[ast.AST] = []
      for kw in call.keywords:
        if kw.arg is None:
          return node
        keys.append(ast.Constant(value=kw.arg))
        values.append(kw.value)
      if call.args:
        raise ValueError(
          f"Converter returning {self._target_name} must use keyword arguments "
          f"(e.g., return {self._target_name}(field1=val1, field2=val2))."
        )
      new_node = ast.Return(value=ast.Dict(keys=keys, values=values))
      return ast.copy_location(new_node, node)
    return node


def _generate_wrapper(model_class, forward_bindings, loss_bindings, preprocess_info=None,
                       config=None, evaluate_bindings=None, evaluate_present=False,
                       output_dir=None):
  class_source = textwrap.dedent(_get_class_source(model_class))
  tree = ast.parse(class_source)

  erased_params: dict[str, set[str]] = {}
  erased_returns: dict[str, str] = {}
  string_fields: dict[str, set[str]] = {}
  from typing import get_type_hints
  for attr_name in vars(model_class):
    method = getattr(model_class, attr_name, None)
    if not callable(method) or attr_name.startswith("_"):
      continue
    try:
      hints = get_type_hints(method)
    except Exception:
      continue
    sig = inspect.signature(method)
    for pname in sig.parameters:
      if pname == "self":
        continue
      hint = hints.get(pname)
      if hint is None:
        continue
      fields = _is_field_bearing(hint)
      if fields is not None:
        erased_params.setdefault(pname, set()).update(fields)
      sf = _string_fields_for_hint(hint)
      if sf:
        string_fields.setdefault(pname, set()).update(sf)

    ret = hints.get("return")
    if ret is not None:
      fields = _is_field_bearing(ret)
      if fields is not None:
        erased_returns[attr_name] = ret.__name__

  plan_module = sys.modules.get("plan")
  constants, const_types = _discover_enums(plan_module)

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

  tree = PlanRewriter(
    erased_params=erased_params,
    erased_returns=erased_returns,
    constants=constants,
    const_types=const_types,
    qualifiers=ifed_aliases | {"ifed"},
    macros={
      "load_params": _LoadMacro(param_paths),
      "dump_params": _DumpMacro(param_paths, use_grads),
    },
    macro_bare=bare_imported,
    string_fields=string_fields,
  ).visit(tree)
  ast.fix_missing_locations(tree)

  new_source = ast.unparse(tree)

  preamble = (
    "import torch\n"
    "import torch.nn as nn\n"
    "import torch.nn.functional as F\n"
    "from typing import Dict, NamedTuple\n"
    "from ifed import StringColumn\n"
    "\n"
  )

  for cls_name, members in constants.items():
    for member_name, value in members.items():
      preamble += f"{member_name}: int = {value}\n"
  if constants:
    preamble += "\n"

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


# --- Converter infrastructure (batch-level Dataset transformations) ---
def _topo_sort_converters(converters: dict) -> list[str]:
  targets_with_sources: dict[str, list[str]] = {}
  for name, info in converters.items():
    targets_with_sources[name] = [
      entry["dataset"] for entry in info.get("source_datasets", [])
    ]

  ordered: list[str] = []
  visited: set[str] = set()
  in_progress: set[str] = set()

  def _visit(name: str) -> None:
    if name in visited:
      return
    if name in in_progress:
      return
    in_progress.add(name)
    for src in targets_with_sources.get(name, []):
      if src in targets_with_sources:
        _visit(src)
    in_progress.discard(name)
    visited.add(name)
    ordered.append(name)

  for name in converters:
    _visit(name)

  return ordered


def _get_converter_dataset_params(callable_obj, is_class: bool) -> tuple[dict[str, set[str]], dict[str, set[str]]]:
  from ifed import Dataset, _DatasetMeta
  fn = callable_obj.__call__ if is_class else callable_obj
  try:
    hints = get_type_hints(fn)
  except Exception:
    hints = {}
  sig = inspect.signature(fn)
  result: dict[str, set[str]] = {}
  string_fields: dict[str, set[str]] = {}
  for pname, _ in sig.parameters.items():
    if pname == "self":
      continue
    phint = hints.get(pname)
    if phint is not None and isinstance(phint, _DatasetMeta) and issubclass(phint, Dataset):
      result[pname] = {f.name for f in phint._get_fields()}
      str_names = {f.name for f in phint._get_fields() if f.dtype == str}
      if str_names:
        string_fields[pname] = str_names
  return result, string_fields


def _compile_converters(plan_module, converters: dict, record_classes: dict[str, type], output_dir: str) -> None:
  converters_dir = os.path.join(output_dir, "converters")
  os.makedirs(converters_dir, exist_ok=True)

  order = _topo_sort_converters(converters)

  for target_name in order:
    conv_info = converters[target_name]
    callable_name = conv_info["callable_name"]
    is_class = conv_info["is_class"]

    callable_obj = getattr(plan_module, callable_name, None)
    if callable_obj is None:
      raise ValueError(
        f"Converter '{callable_name}' for target '{target_name}' not found in plan module"
      )

    dataset_params, string_fields = _get_converter_dataset_params(callable_obj, is_class)

    try:
      if is_class:
        scripted = _compile_class_converter(
          callable_obj, callable_name, target_name, dataset_params, string_fields, converters_dir,
        )
      else:
        scripted = _compile_fn_converter(
          callable_obj, callable_name, target_name, dataset_params, string_fields, converters_dir,
        )

      pt_path = os.path.join(converters_dir, f"{target_name}.pt")
      torch.jit.save(scripted, pt_path)
      print(f"  Compiled converter: {callable_name} -> {pt_path}", file=sys.stderr)
    except Exception as e:
      err_msg = str(e).strip().split('\n')[0]
      raise ValueError(
        f"Failed to compile converter '{callable_name}' for '{target_name}' to TorchScript: {err_msg}"
      ) from e


def _compile_fn_converter(fn, callable_name: str, target_name: str,
                          dataset_params: dict[str, set[str]],
                          string_fields: dict[str, set[str]], output_dir: str):
  src = textwrap.dedent(inspect.getsource(fn))
  tree = ast.parse(src)

  multi_source = len(dataset_params) > 1
  rewriter = _ConverterRewriter(dataset_params, target_name, string_fields, multi_source=multi_source)
  tree = rewriter.visit(tree)
  ast.fix_missing_locations(tree)

  new_source = ast.unparse(tree)

  preamble = (
    "import torch\n"
    "from typing import Dict\n"
    "from ifed import StringColumn\n"
    "\n"
  )
  full_source = preamble + new_source

  src_path = os.path.join(output_dir, f"{target_name}.py")
  with open(src_path, "w") as f:
    f.write(full_source)

  spec = importlib.util.spec_from_file_location(f"_converter_{target_name}", src_path)
  mod = importlib.util.module_from_spec(spec)
  spec.loader.exec_module(mod)

  fn_obj = getattr(mod, callable_name)
  return torch.jit.script(fn_obj)


def _compile_class_converter(cls, callable_name: str, target_name: str,
                             dataset_params: dict[str, set[str]],
                             string_fields: dict[str, set[str]], output_dir: str):
  instance = cls()

  tensor_attrs: dict[str, torch.Tensor] = {}
  for attr_name in vars(instance):
    val = getattr(instance, attr_name)
    if isinstance(val, torch.Tensor):
      tensor_attrs[attr_name] = val

  call_method = getattr(cls, "__call__")
  call_src = textwrap.dedent(inspect.getsource(call_method))
  call_tree = ast.parse(call_src)

  multi_source = len(dataset_params) > 1
  rewriter = _ConverterRewriter(dataset_params, target_name, string_fields, multi_source=multi_source)
  call_tree = rewriter.visit(call_tree)
  ast.fix_missing_locations(call_tree)

  for node in ast.walk(call_tree):
    if isinstance(node, ast.FunctionDef) and node.name == "__call__":
      node.name = "forward"

  call_source = ast.unparse(call_tree)

  buffer_lines = []
  for attr_name, tensor_val in tensor_attrs.items():
    shape = list(tensor_val.shape)
    buffer_lines.append(f"        self.{attr_name}: torch.Tensor = torch.zeros({shape})")

  init_body = "        super().__init__()\n"
  if buffer_lines:
    init_body += "\n".join(buffer_lines) + "\n"
  else:
    init_body += "        pass\n"

  forward_indented = "\n".join("    " + line for line in call_source.strip().split("\n"))

  preamble = (
    "import torch\n"
    "import torch.nn as nn\n"
    "from typing import Dict\n"
    "from ifed import StringColumn\n"
    "\n"
  )
  class_source = (
    f"class Converter(nn.Module):\n"
    f"    def __init__(self):\n"
    f"{init_body}"
    f"{forward_indented}\n"
  )
  full_source = preamble + class_source

  src_path = os.path.join(output_dir, f"{target_name}.py")
  with open(src_path, "w") as f:
    f.write(full_source)

  spec = importlib.util.spec_from_file_location(f"_converter_{target_name}", src_path)
  mod = importlib.util.module_from_spec(spec)
  spec.loader.exec_module(mod)

  wrapper_instance = mod.Converter()
  for attr_name, tensor_val in tensor_attrs.items():
    getattr(wrapper_instance, attr_name).data.copy_(tensor_val)

  return torch.jit.script(wrapper_instance)


def _discover_converters(plan_module) -> dict:
  from ifed import Dataset, _DatasetMeta
  import torch.nn as nn

  converters = {}
  for name in dir(plan_module):
    obj = getattr(plan_module, name, None)
    if obj is None:
      continue

    if isinstance(obj, type) and (issubclass(obj, nn.Module) or isinstance(obj, _DatasetMeta)):
      continue

    if inspect.isfunction(obj):
      try:
        hints = get_type_hints(obj)
      except Exception:
        continue
      ret = hints.get("return")
      if ret is None or not isinstance(ret, _DatasetMeta) or not issubclass(ret, Dataset):
        continue
      source_datasets = []
      sig = inspect.signature(obj)
      for pname, _ in sig.parameters.items():
        phint = hints.get(pname)
        if phint is not None and isinstance(phint, _DatasetMeta) and issubclass(phint, Dataset):
          source_datasets.append({"param": pname, "dataset": phint.__name__})
      target_name = ret.__name__
      kind = "converter" if source_datasets else "generator"
      converters[target_name] = {
        "kind": kind,
        "source_datasets": source_datasets,
        "is_class": False,
        "callable_name": name,
      }
      continue

    if isinstance(obj, type):
      call_method = getattr(obj, "__call__", None)
      if call_method is None:
        continue
      try:
        hints = get_type_hints(call_method)
      except Exception:
        continue
      ret = hints.get("return")
      if ret is None or not isinstance(ret, _DatasetMeta) or not issubclass(ret, Dataset):
        continue
      source_datasets = []
      sig = inspect.signature(call_method)
      for pname, _ in sig.parameters.items():
        if pname == "self":
          continue
        phint = hints.get(pname)
        if phint is not None and isinstance(phint, _DatasetMeta) and issubclass(phint, Dataset):
          source_datasets.append({"param": pname, "dataset": phint.__name__})
      target_name = ret.__name__
      kind = "converter" if source_datasets else "generator"
      converters[target_name] = {
        "kind": kind,
        "source_datasets": source_datasets,
        "is_class": True,
        "callable_name": name,
      }

  return converters


def _resolve_chain(converters: dict, record_classes: dict[str, type],
                   forward_params: list[str], loss_params: list[str]) -> tuple[dict, dict[str, type]]:
  from ifed import Dataset, _DatasetMeta

  plan_module = sys.modules.get("plan")
  needed = set(forward_params) | set(loss_params)

  visited: set[str] = set()

  def _trace(ds_name: str, path: list[str]) -> None:
    if ds_name in visited:
      return
    if ds_name in path:
      cycle = " -> ".join(path + [ds_name])
      raise ValueError(f"Converter cycle detected: {cycle}")
    path = path + [ds_name]
    conv = converters.get(ds_name)
    if conv is None:
      return
    sources = conv.get("source_datasets", [])
    if not sources:
      visited.add(ds_name)
      return
    for entry in sources:
      source = entry["dataset"]
      if source not in record_classes and plan_module is not None:
        src_cls = getattr(plan_module, source, None)
        if src_cls is not None and isinstance(src_cls, _DatasetMeta) and issubclass(src_cls, Dataset):
          record_classes[source] = src_cls
      if source not in record_classes:
        raise ValueError(
          f"Converter for '{ds_name}' references source dataset '{source}' "
          f"which is not a known Dataset subclass"
        )
      _trace(source, path)
    visited.add(ds_name)

  for ds_name in list(needed):
    _trace(ds_name, [])

  return converters, record_classes


# --- Config extraction ---

def _extract_config(
  plan, model_class, forward_bindings, loss_bindings, preprocess_info=None,
) -> tuple[dict, dict[str, type], dict, dict]:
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

  converters = _discover_converters(plan)
  if converters:
    converters, record_classes = _resolve_chain(
      converters, record_classes, forward_params, loss_params,
    )
    for ds_name, ds_cls in record_classes.items():
      if ds_name not in datasets_json:
        fields_list = [_field_to_json(f) for f in ds_cls._get_fields()]
        datasets_json[ds_name] = {"fields": fields_list}
    result["datasets"] = datasets_json
    result["converters"] = {
      name: {
        "kind": info["kind"],
        "source_datasets": info["source_datasets"],
        "is_class": info["is_class"],
      }
      for name, info in converters.items()
    }

  for ds_name, cls in record_classes.items():
    converter_info = converters.get(ds_name) if converters else None
    if converter_info:
      kind = converter_info["kind"]
      sources = converter_info.get("source_datasets", [])
      source_names = [e["dataset"] for e in sources]
      detail = f" of {source_names}" if source_names else ""
      print(f"  {cls.__name__:30s} -> converter ({kind}{detail})", file=sys.stderr)
    else:
      print(f"  {cls.__name__:30s} -> dataset \"{ds_name}\"", file=sys.stderr)

  return result, record_classes, converters if converters else {}


if __name__ == "__main__":
  if len(sys.argv) < 4:
    print(f"Usage: {sys.argv[0]} <plan.py> <model_output.pt> <model_class_output.txt> [--export-weights <path>] [--extract-config <path>]", file=sys.stderr)
    sys.exit(1)
  for i in range(1, len(sys.argv)):
    if sys.argv[i].startswith("-"):
      continue
    if i > 1 and sys.argv[i - 1].startswith("-"):
      sys.argv[i] = os.path.abspath(sys.argv[i])
      continue
    sys.argv[i] = os.path.abspath(sys.argv[i])
  compile_plan(sys.argv[1], sys.argv[2], sys.argv[3])
