import ast
import importlib.util
import inspect
import io
import json
import os
import sys
import textwrap
import tempfile
import torch


def compile_plan(plan_path: str, model_output: str, model_class_output: str):
  plan = _load_plan(plan_path)

  model_class = find_model_class(plan)
  _prepare_loss_method(model_class)

  # Inspect forward/loss signatures for Dataset-typed params
  forward_bindings = _inspect_dataset_params(model_class.forward)
  loss_bindings = _inspect_dataset_params(model_class.loss)

  # Generate wrapper and save as model.pt
  wrapper = _generate_wrapper(model_class, forward_bindings, loss_bindings)
  try:
    scripted = torch.jit.script(wrapper)
  finally:
    tmp_path = getattr(wrapper, '_wrapper_tmp_path', None)
    if tmp_path and os.path.exists(tmp_path):
      os.unlink(tmp_path)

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
    config, record_classes, builders = _extract_config(plan, model_class, forward_bindings, loss_bindings)
    config["model_class"] = model_class.__name__

    # Compile builders to TorchScript .pt files
    if builders:
      output_dir = os.path.dirname(model_output)
      _compile_builders(plan, record_classes, builders, output_dir)

    with open(config_output, 'w') as f:
      json.dump(config, f, indent=2)


def _load_plan(plan_path: str):
  spec = importlib.util.spec_from_file_location("plan", plan_path)
  plan = importlib.util.module_from_spec(spec)
  sys.modules["plan"] = plan
  spec.loader.exec_module(plan)
  return plan


def _prepare_loss_method(model_class):
  """Validate that the model defines a loss() method and mark it for TorchScript export."""
  if not hasattr(model_class, 'loss') or not callable(getattr(model_class, 'loss')):
    raise ValueError(f"Model '{model_class.__name__}' must define a loss() method")
  method = getattr(model_class, 'loss')
  if not getattr(method, '_torchscript_modifier', None):
    setattr(model_class, 'loss', torch.jit.export(method))


def _inspect_dataset_params(method) -> list[tuple[str, type]]:
  """Inspect a method's type annotations for Dataset-typed parameters.

  Returns list of (param_name, dataset_class) for params annotated with a Dataset subclass.
  """
  from ifed import Dataset, _DatasetMeta
  from typing import get_type_hints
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


def find_model_class(module):
  import torch.nn as nn
  for name in dir(module):
    obj = getattr(module, name)
    if isinstance(obj, type) and issubclass(obj, nn.Module) and obj is not nn.Module:
      return obj
  raise ValueError("No nn.Module subclass found in plan.py")


# ---------------------------------------------------------------------------
# TorchScript model wrapper generation
# ---------------------------------------------------------------------------

def _get_class_source(cls):
  """Get source code for a class via inspect."""
  return inspect.getsource(cls)


class _DatasetRewriter(ast.NodeTransformer):
  """AST transformer that rewrites Dataset-typed params to Dict[str, Tensor]."""

  def __init__(self, rewrites: dict[str, list[tuple[str, type]]]):
    super().__init__()
    # Build lookup: param_name -> set of field names
    self._param_fields: dict[str, set[str]] = {}
    self._param_ds_names: dict[str, str] = {}
    for method_name, bindings in rewrites.items():
      for param_name, ds_cls in bindings:
        self._param_ds_names[param_name] = ds_cls.__name__
        self._param_fields[param_name] = {f.name for f in ds_cls._get_fields()}

  def visit_FunctionDef(self, node: ast.FunctionDef) -> ast.AST | None:
    # Remove @staticmethod and @classmethod decorated methods
    for dec in node.decorator_list:
      if isinstance(dec, ast.Name) and dec.id in ("staticmethod", "classmethod"):
        return None
      if isinstance(dec, ast.Attribute) and dec.attr in ("staticmethod", "classmethod"):
        return None
    # Rewrite annotations in method signatures
    for arg in node.args.args:
      if arg.arg in self._param_ds_names and arg.annotation is not None:
        # Replace annotation with Dict[str, torch.Tensor]
        arg.annotation = ast.Subscript(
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
    self.generic_visit(node)
    return node

  def visit_Attribute(self, node: ast.Attribute) -> ast.AST:
    self.generic_visit(node)
    # Replace param.field_name -> param["field_name"]
    if (isinstance(node.value, ast.Name) and
        node.value.id in self._param_fields and
        node.attr in self._param_fields[node.value.id]):
      return ast.Subscript(
        value=node.value,
        slice=ast.Constant(value=node.attr),
        ctx=node.ctx,
      )
    return node


def _generate_wrapper(model_class, forward_bindings, loss_bindings):
  """Rewrite the model class via AST so forward/loss take Dict[str, Tensor].

  Uses ast.NodeTransformer to:
  - Replace Dataset-typed parameter annotations with Dict[str, torch.Tensor]
  - Rewrite param.field access to param["field"] subscript
  - Remove @staticmethod/@classmethod decorated methods

  Returns the model instance ready for torch.jit.script.
  """
  import ast as _ast

  # Get the full class source and parse it
  class_source = textwrap.dedent(_get_class_source(model_class))
  tree = _ast.parse(class_source)

  # Collect all methods we need to rewrite
  rewrites = {}
  for param_name, ds_cls in forward_bindings:
    rewrites.setdefault("forward", []).append((param_name, ds_cls))
  for param_name, ds_cls in loss_bindings:
    rewrites.setdefault("loss", []).append((param_name, ds_cls))

  # Apply AST transform
  transformer = _DatasetRewriter(rewrites)
  tree = transformer.visit(tree)
  _ast.fix_missing_locations(tree)
  new_source = _ast.unparse(tree)

  # Need to add Dict import and common torch imports used in model code
  preamble = "import torch\nimport torch.nn as nn\nimport torch.nn.functional as F\nfrom typing import Dict\n\n"
  full_source = preamble + new_source

  # Write to temp file so torch.jit.script can inspect source.
  # The file must remain on disk during scripting (TorchScript reads source).
  # Store the tmp_path on the returned object so we can clean up after scripting.
  with tempfile.NamedTemporaryFile(mode="w", suffix=".py", delete=False,
                                    dir=os.path.dirname(os.path.abspath(__file__))) as f:
    f.write(full_source)
    tmp_path = f.name

  spec = importlib.util.spec_from_file_location("_wrapper", tmp_path)
  mod = importlib.util.module_from_spec(spec)
  spec.loader.exec_module(mod)
  wrapper_cls = getattr(mod, model_class.__name__)

  # Mark loss for export
  if hasattr(wrapper_cls, 'loss'):
    method = getattr(wrapper_cls, 'loss')
    if callable(method) and not getattr(method, '_torchscript_modifier', None):
      setattr(wrapper_cls, 'loss', torch.jit.export(method))

  instance = wrapper_cls()
  instance._wrapper_tmp_path = tmp_path
  return instance


# ---------------------------------------------------------------------------
# Builder compilation (@classmethod make → TorchScript via torch.jit.script)
# ---------------------------------------------------------------------------

def _compile_builders(plan, record_classes: dict[str, type], builders: dict, output_dir: str) -> dict[str, str]:
  """Compile @classmethod make() to TorchScript .pt files via torch.jit.script.

  Generates a .py file with:
  - NamedTuple declarations mirroring the dataclass fields (same class names)
  - The make() source copied verbatim with cls→self substitution
  - A Builder(nn.Module) wrapper that bridges Dict[str, Tensor] ↔ NamedTuple

  Returns a dict of {dataset_name: builder_pt_path}.
  """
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
      if kind == "transformer":
        base_cls = _resolve_base_class(make_fn)
        if base_cls is None:
          continue
        scripted = _script_builder(cls, base_cls)
      else:
        scripted = _script_builder(cls, None)

      os.makedirs(builders_dir, exist_ok=True)
      pt_path = os.path.join(builders_dir, f"{ds_name}.pt")
      torch.jit.save(scripted, pt_path)
      builder_pts[ds_name] = pt_path
      print(f"  Compiled builder: {cls.__name__}.make -> {pt_path}", file=sys.stderr)
    except Exception as e:
      # Extract first meaningful line from potentially multi-line TorchScript errors
      err_msg = str(e).strip().split('\n')[0]
      raise ValueError(
        f"Failed to compile {cls.__name__}.make to TorchScript: {err_msg}"
      ) from e

  return builder_pts


def _resolve_base_class(make_fn):
  """Resolve the base Dataset class from make()'s first parameter type annotation."""
  from typing import get_type_hints
  from ifed import Dataset, _DatasetMeta
  try:
    hints = get_type_hints(make_fn)
  except Exception as e:
    print(f"Warning: could not resolve type hints for {make_fn.__name__}: {e}", file=sys.stderr)
    hints = {}
  sig = inspect.signature(make_fn)
  # Skip self/cls, look at remaining params
  all_params = [p for name, p in sig.parameters.items() if name not in ("self", "cls")]
  if not all_params:
    return None
  param = all_params[0]
  param_type = hints.get(param.name, param.annotation)
  if param_type is inspect.Parameter.empty:
    return None
  # Check if it's a Dataset.Record type (a NamedTuple created by Dataset metaclass)
  # The record's parent Dataset class name is the prefix (e.g. Iris.Record -> Iris)
  if hasattr(param_type, '_fields'):
    # It's a NamedTuple — try to find the parent Dataset class via __qualname__
    qualname = getattr(param_type, '__qualname__', '')
    if '.Record' in qualname:
      parent_name = qualname.rsplit('.Record', 1)[0]
      # Look up the parent Dataset class in the plan module's namespace
      plan_module = sys.modules.get('plan')
      if plan_module:
        parent_cls = getattr(plan_module, parent_name, None)
        if parent_cls is not None and isinstance(parent_cls, _DatasetMeta) and issubclass(parent_cls, Dataset):
          return parent_cls
    return None
  # Check if it's a Dataset subclass
  if isinstance(param_type, _DatasetMeta) and issubclass(param_type, Dataset):
    return param_type
  return None


def _resolve_make(cls):
  """Find make() on a Dataset class — either @classmethod or instance method."""
  from ifed import Dataset, _DatasetMeta
  make = getattr(cls, "make", None)
  if make is None:
    return None
  static_attr = inspect.getattr_static(cls, "make")
  if isinstance(static_attr, classmethod):
    return make
  # Instance method (new Dataset pattern)
  if callable(static_attr):
    return make
  return None


def _get_record_fields(cls):
  """Get field() descriptor names from a Dataset (excludes state vars)."""
  from ifed import Dataset, _DatasetMeta
  if isinstance(cls, _DatasetMeta) and issubclass(cls, Dataset):
    return [f.name for f in cls._get_fields()]
  raise ValueError(f"{cls.__name__} is not a Dataset subclass")


def _get_state_vars(cls):
  """Get state descriptors from a Dataset."""
  from ifed import State, Dataset, _DatasetMeta
  if isinstance(cls, _DatasetMeta) and issubclass(cls, Dataset):
    result = {}
    for name in vars(cls):
      val = getattr(cls, name)
      if isinstance(val, State):
        result[name] = 0  # default value for state
    return result
  raise ValueError(f"{cls.__name__} is not a Dataset subclass")


def _load_builder_template():
  from jinja2 import Environment, FileSystemLoader
  template_dir = os.path.dirname(os.path.abspath(__file__))
  env = Environment(loader=FileSystemLoader(template_dir), keep_trailing_newline=True)
  return env.get_template("builder_template.py.tmpl")


class _BuilderRewriter(ast.NodeTransformer):
  """AST transformer that rewrites make() source for builder compilation.

  Handles:
  - Removes @classmethod decorator
  - Renames make → _make
  - Legacy @classmethod: cls → self, cls(...) → ClassName(...)
  - Dataset.Record(...) → Dataset(...) (NamedTuple constructor)
  - Dataset.Record in annotations → Dataset
  """

  def __init__(self, record_name: str, base_name: str | None, is_classmethod: bool):
    super().__init__()
    self._record_name = record_name
    self._base_name = base_name
    self._is_classmethod = is_classmethod
    # Names that need .Record stripping
    self._dataset_names = {record_name}
    if base_name:
      self._dataset_names.add(base_name)

  def visit_FunctionDef(self, node: ast.FunctionDef) -> ast.AST:
    # Remove @classmethod decorator
    node.decorator_list = [
      d for d in node.decorator_list
      if not (isinstance(d, ast.Name) and d.id == "classmethod")
    ]
    # Rename make → _make
    if node.name == "make":
      node.name = "_make"
    # Legacy @classmethod: rename first param cls → self
    if self._is_classmethod and node.args.args:
      first = node.args.args[0]
      if first.arg == "cls":
        first.arg = "self"
    # Rewrite annotations: Dataset.Record → Dataset
    for arg in node.args.args:
      if arg.annotation:
        arg.annotation = self._rewrite_record_ref(arg.annotation)
    if node.returns:
      node.returns = self._rewrite_record_ref(node.returns)
    self.generic_visit(node)
    return node

  def visit_Name(self, node: ast.Name) -> ast.AST:
    # Legacy @classmethod: cls → self in expressions
    if self._is_classmethod and node.id == "cls":
      node.id = "self"
    return node

  def visit_Call(self, node: ast.Call) -> ast.AST:
    self.generic_visit(node)
    # Legacy @classmethod: cls(...) → ClassName(...)
    if (self._is_classmethod and
        isinstance(node.func, ast.Name) and node.func.id == "cls"):
      node.func.id = self._record_name
    # Dataset.Record(...) → Dataset(...)
    if (isinstance(node.func, ast.Attribute) and
        node.func.attr == "Record" and
        isinstance(node.func.value, ast.Name) and
        node.func.value.id in self._dataset_names):
      node.func = ast.Name(id=node.func.value.id, ctx=ast.Load())
    return node

  def visit_Attribute(self, node: ast.Attribute) -> ast.AST:
    self.generic_visit(node)
    # Dataset.Record in non-call contexts (type refs) → Dataset
    if (node.attr == "Record" and
        isinstance(node.value, ast.Name) and
        node.value.id in self._dataset_names):
      return ast.copy_location(ast.Name(id=node.value.id, ctx=node.ctx), node)
    return node

  def _rewrite_record_ref(self, node: ast.AST) -> ast.AST:
    """Rewrite Dataset.Record references in annotations.

    Handles both real AST nodes (Attribute) and string forward references
    like "Optional[Normalized.Record]".
    """
    if isinstance(node, ast.Constant) and isinstance(node.value, str):
      # Forward reference as string — do text replacement for .Record
      s = node.value
      for name in self._dataset_names:
        s = s.replace(f"{name}.Record", name)
      node.value = s
      return node
    return self.visit(node)


def _make_source(record_cls, base_cls=None) -> str:
  """Extract make() source for builder compilation using AST transform."""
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


def _script_builder(record_cls, base_cls):
  """Compile a builder to TorchScript via torch.jit.script.

  Renders builder_template.py.tmpl with Jinja2, filling NamedTuple declarations,
  state, and the make() source, then scripts the resulting Builder module.
  """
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

  with tempfile.NamedTemporaryFile(mode="w", suffix=".py", delete=False, dir=os.path.dirname(os.path.abspath(__file__))) as f:
    f.write(code)
    tmp_path = f.name

  try:
    spec = importlib.util.spec_from_file_location("_builder", tmp_path)
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return torch.jit.script(mod.Builder())
  finally:
    os.unlink(tmp_path)


# ---------------------------------------------------------------------------
# Config extraction
# ---------------------------------------------------------------------------

def _extract_config(plan, model_class, forward_bindings, loss_bindings) -> tuple[dict, dict[str, type], dict]:
  """Extract training config from model_class.federate() and Dataset type annotations.

  Returns (config_json, record_classes, builders).
  """
  from ifed import Field, FederateConfig, Dataset, _DatasetMeta, _field_to_json

  # Get config from model class
  if not hasattr(model_class, 'federate') or not callable(getattr(model_class, 'federate')):
    raise ValueError("Model class must define a federate() staticmethod returning FederateConfig")
  config = model_class.federate()

  if not isinstance(config, FederateConfig):
    raise ValueError(f"federate() must return FederateConfig, got {type(config).__name__}")

  # Collect all Dataset classes from forward/loss bindings
  forward_params = [ds_cls.__name__ for _, ds_cls in forward_bindings]
  loss_params = [ds_cls.__name__ for _, ds_cls in loss_bindings]

  record_classes: dict[str, type] = {}
  for _, ds_cls in forward_bindings + loss_bindings:
    record_classes[ds_cls.__name__] = ds_cls

  # Build datasets with flat fields
  datasets_json = {}
  for ds_name, ds_cls in record_classes.items():
    fields_list = [_field_to_json(f) for f in ds_cls._get_fields()]
    datasets_json[ds_name] = {"fields": fields_list}

  result = config._to_json(
    datasets=datasets_json,
    forward_params=forward_params,
    loss_params=loss_params,
  )

  builders = _detect_builders(plan, record_classes)
  if builders:
    result["builders"] = builders
    # Embed base record schema in builder info (for transformers)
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

  # Log inferred datasets to stderr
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
  """Detect make() methods on Dataset/record classes."""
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
  compile_plan(sys.argv[1], sys.argv[2], sys.argv[3])
