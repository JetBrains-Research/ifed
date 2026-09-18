"""Generates the scriptable view class behind every ``ifed.Dataset`` subclass.

TorchScript resolves attributes against the static type of an expression, so
``data.sepal_length`` only compiles if the annotated type really has that
attribute. Each Dataset subclass therefore becomes a small generated class with
one ``@property`` per declared field, forwarding to the native accessor.

Passthrough methods come from ``types.pyi``, which keeps the stub and the
generated surface from drifting apart.
"""

import ast
import hashlib
import json
import pathlib

_ACCESSOR_BY_DTYPE = {
  "string": "get_string",
  "bool": "get_boolean",
  "categorical": "get_categorical",
}

_SELF_NAMES = ("Dataset", "Self")

_STUB = pathlib.Path(__file__).with_name("types.pyi")

_stub_cache = None


def _accessor(dtype: str) -> str:
  if dtype in _ACCESSOR_BY_DTYPE:
    return _ACCESSOR_BY_DTYPE[dtype]
  return "get_float" if "float" in dtype else "get_integer"


def _dataset_typevars(tree) -> set:
  names = set()
  for node in ast.walk(tree):
    if not (isinstance(node, ast.Assign) and isinstance(node.value, ast.Call)):
      continue
    func = node.value.func
    if getattr(func, "id", None) != "TypeVar" and getattr(func, "attr", None) != "TypeVar":
      continue
    for kw in node.value.keywords:
      if kw.arg == "bound" and ast.unparse(kw.value).strip("\"'") == "Dataset":
        names.update(t.id for t in node.targets if isinstance(t, ast.Name))
  return names


def _stub_methods():
  """Parsed once per process: {name: (params, return)} plus self-returning names."""
  global _stub_cache
  if _stub_cache is not None:
    return _stub_cache
  tree = ast.parse(_STUB.read_text())
  self_names = set(_SELF_NAMES) | _dataset_typevars(tree)
  methods = {}
  for node in tree.body:
    if not (isinstance(node, ast.ClassDef) and node.name == "Dataset"):
      continue
    for item in node.body:
      if not isinstance(item, ast.FunctionDef) or item.name.startswith("_"):
        continue
      # a classmethod is a Dataset constructor (from_rows, from_parquet, ...), which the
      # metaclass attaches in Python and TorchScript never sees
      if any(getattr(d, "id", None) == "classmethod" for d in item.decorator_list):
        continue
      params = [
        (a.arg, ast.unparse(a.annotation) if a.annotation else None)
        for a in item.args.args
        if a.arg != "self"
      ]
      methods[item.name] = (params, ast.unparse(item.returns) if item.returns else None)
  _stub_cache = (methods, self_names)
  return _stub_cache


def _runtime_ann(stub_ann, view: str, self_names):
  if stub_ann is None:
    return None
  bare = stub_ann.strip("\"'")
  if bare in self_names:
    return f"'{view}'"
  if bare.endswith(("Column", "Columns")) or bare == "Tokenizer":
    return f"torch.classes.ifed.{bare}"
  return stub_ann


def render(name: str, fields) -> str:
  """``fields`` is a sequence of (field_name, dtype)."""
  methods, self_names = _stub_methods()
  lines = [
    "import torch",
    "from typing import Dict, List",
    "",
    f"class {name}:",
    "  def __init__(self, _h: torch.classes.ifed.Dataset):",
    "    self._h = _h",
  ]
  for field_name, dtype in fields:
    lines += [
      "  @property",
      f"  def {field_name}(self):",
      f'    return self._h.{_accessor(dtype)}("{field_name}")',
    ]
  declared = {f for f, _ in fields}
  for meth, (params, ret) in methods.items():
    if meth in declared:
      continue
    sig, call = [], []
    for pname, pann in params:
      forwards_handle = pann is not None and pann.strip("\"'") in self_names
      ann = _runtime_ann(pann, name, self_names)
      sig.append(f"{pname}: {ann}" if ann else pname)
      call.append(f"{pname}._h" if forwards_handle else pname)
    returns_self = ret is not None and ret.strip("\"'") in self_names
    ann = _runtime_ann(ret, name, self_names)
    head = f"  def {meth}(self{''.join(', ' + s for s in sig)})"
    head += f" -> {ann}:" if ann and ann != "None" else ":"
    body = f"self._h.{meth}({', '.join(call)})"
    lines += [head, f"    return {name}({body})" if returns_self else f"    return {body}"]
  return "\n".join(lines) + "\n"


def build(name: str, fields):
  """Return the generated view class for a Dataset subclass."""
  source = render(name, [(f.name, f.dtype) for f in fields])
  schema = [(f.name, f.dtype, f.shape, f.bits, f.tags) for f in fields]
  identity = json.dumps((source, schema), separators=(",", ":"))
  digest = hashlib.sha256(identity.encode()).hexdigest()[:16]
  mod_name = f"_ifed_view_{name}_{digest}"

  # the generated annotations name torch.classes.ifed.Dataset, so the bridge
  # must be loaded before the module body runs
  import ifed_agent_abi

  ifed_agent_abi.get_library()

  from ifed._codegen import define_module

  mod = define_module(mod_name, source, f"<ifed view {name} {digest}>")
  view = getattr(mod, name)

  # the view's metaclass is plain `type`, so _DatasetMeta never sees a subclass
  def _reject_subclass(cls, **kwargs):
    raise TypeError(
      f"'{cls.__name__}' subclasses the Dataset '{name}'. Dataset schemas cannot "
      f"be extended — declare the full field set on each Dataset."
    )

  view.__init_subclass__ = classmethod(_reject_subclass)
  return view
