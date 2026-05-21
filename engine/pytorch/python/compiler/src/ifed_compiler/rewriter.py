"""AST transformation logic for the plan compiler."""

import ast
import importlib.util
import inspect
import os
import sys
import textwrap

import torch

from ifed_compiler.duck import is_flow_train
from ifed_compiler.frozen import _detect_frozen_param_prefixes, _is_frozen
from ifed_compiler.plan import (
  _collect_user_named_tuple_sources,
  _detect_ifed_import_context,
  _discover_enums,
  _is_field_bearing,
  _is_foldable_enum,
  _string_fields_for_hint,
)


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


def _get_class_source(cls):
  return inspect.getsource(cls)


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

  helper_model = model_class()
  prefixes, exacts = _detect_frozen_param_prefixes(helper_model)
  param_paths = [
    name for name, _ in helper_model.named_parameters()
    if not _is_frozen(name, prefixes, exacts)
  ]
  if config is None:
    config = model_class.federate()
  use_grads = is_flow_train(config.flow) and config.flow.optimizer is None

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
  wrapper_path = os.path.join(output_dir, ".ifed_compiled_plan.py")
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
