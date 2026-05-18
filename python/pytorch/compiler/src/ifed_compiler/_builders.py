"""Builder compilation: Dataset.make() -> TorchScript .pt files."""

import ast
import importlib
import importlib.util
import inspect
import os
import sys
import textwrap

import torch

from ifed_compiler._duck import is_dataset_class, is_state_descriptor


def _compile_builders(plan, record_classes: dict[str, type], builders: dict, output_dir: str) -> dict[str, str]:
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
  from typing import get_type_hints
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
        if parent_cls is not None and is_dataset_class(parent_cls):
          return parent_cls
    return None
  if is_dataset_class(param_type):
    return param_type
  return None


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


def _get_record_fields(cls):
  if is_dataset_class(cls):
    return [f.name for f in cls._get_fields()]
  raise ValueError(f"{cls.__name__} is not a Dataset subclass")


def _get_state_vars(cls):
  if is_dataset_class(cls):
    result = {}
    for name in vars(cls):
      val = getattr(cls, name)
      if is_state_descriptor(val):
        result[name] = 0
    return result
  raise ValueError(f"{cls.__name__} is not a Dataset subclass")


def _load_builder_template():
  from importlib.resources import files
  from jinja2 import Environment, FileSystemLoader
  template_dir = str(files("ifed_compiler").joinpath("templates"))
  env = Environment(loader=FileSystemLoader(template_dir), keep_trailing_newline=True)
  return env.get_template("builder_template.py.tmpl")


class _BuilderRewriter(ast.NodeTransformer):
  """make() -> _make() with cls->self, plus Dataset.Record -> Dataset rewrites."""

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
    if isinstance(node, ast.Constant) and isinstance(node.value, str):
      s = node.value
      for name in self._dataset_names:
        s = s.replace(f"{name}.Record", name)
      node.value = s
      return node
    return self.visit(node)


def _make_source(record_cls, base_cls=None) -> str:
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
