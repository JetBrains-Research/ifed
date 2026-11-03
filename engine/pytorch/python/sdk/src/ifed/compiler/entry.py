"""Phase 3: build the scriptable entry point for the plan's model.

Dataset parameters are typed as generated view classes (see ``ifed._viewgen``), so
the user's methods are already scriptable as written. What is missing is a way for
the native bridge to hand over a raw ``torch.classes.ifed.Dataset``: that is what
the generated ``Entry`` subclass provides. TorchScript refuses to redefine an
inherited compiled method, so a dataset-taking method ``m`` gets an ``m_entry``
companion rather than an override.
"""

import hashlib
import inspect
import weakref
from typing import get_args, get_type_hints

import torch
import torch.nn as nn

from ifed._torchscript import script as jit_script
from ifed.compiler.duck import is_dataset_meta

_ENTRY_MODULE = "_ifed_entry"
_entries = weakref.WeakKeyDictionary()


def _own_method_names(model_class) -> list:
  """Methods the plan author wrote: everything above nn.Module and the SDK base."""
  from ifed.config import FederatedModel

  names = []
  for cls in model_class.__mro__:
    if cls in (nn.Module, FederatedModel, object):
      continue
    for attr in vars(cls):
      if not attr.startswith("_") and attr not in names:
        names.append(attr)
  return names


def _annotation_source(hint) -> str:
  if hint is None or hint is type(None):
    return "None"
  if isinstance(hint, type) and hint.__module__ not in ("builtins", "typing"):
    return f"{hint.__module__}.{hint.__name__}"
  return str(hint).replace("typing.", "")


def _annotation_modules(hint) -> set[str]:
  """The modules a rendered annotation names, including types nested in generics.

  A model and the types in its signatures need not share a package once a plan lives in a
  library, and a dotted name only resolves if its root is bound in the entry's namespace.
  """
  modules = set()
  if isinstance(hint, type) and hint.__module__ not in ("builtins", "typing"):
    modules.add(hint.__module__)
  for arg in get_args(hint):
    modules.update(_annotation_modules(arg))
  return modules


def _classify(model_class):
  """Methods needing a raw-handle entry, and methods exported under their own name.

  ``source`` always gets an entry: the bridge calls ``source_entry`` even for a
  generator flow, whose ``source(self)`` declares no dataset at all.
  """
  dataset_methods, plain = {}, []
  for attr in _own_method_names(model_class):
    static = inspect.getattr_static(model_class, attr)
    if isinstance(static, (staticmethod, classmethod)) or not inspect.isfunction(static):
      continue
    try:
      hints = get_type_hints(static)
    except Exception as e:
      raise ValueError(
        f"Failed to resolve type hints for {model_class.__name__}.{attr}(): {e}"
      ) from e
    params = [p for p in inspect.signature(static).parameters if p != "self"]
    datasets = {p: hints[p] for p in params if is_dataset_meta(hints.get(p))}
    if datasets or attr == "source":
      dataset_methods[attr] = (params, datasets, hints)
    elif attr != "forward":
      plain.append(attr)
  return dataset_methods, plain


def _script_signature_dataclasses(model_class) -> None:
  """TorchScript can only use a dataclass it has compiled: its synthesised
  ``__init__`` has no source for the recursive scripter to find."""
  import dataclasses

  seen = set()
  for attr in _own_method_names(model_class):
    static = inspect.getattr_static(model_class, attr)
    if not inspect.isfunction(static):
      continue
    try:
      hints = get_type_hints(static)
    except Exception:
      continue
    for hint in hints.values():
      if (
        isinstance(hint, type)
        and dataclasses.is_dataclass(hint)
        and id(hint) not in seen
        and not getattr(hint, "_ifed_scripted", False)
      ):
        seen.add(id(hint))
        jit_script(hint)
        hint._ifed_scripted = True


def _export(model_class, attr) -> None:
  fn = inspect.getattr_static(model_class, attr)
  if not getattr(fn, "_torchscript_modifier", None):
    setattr(model_class, attr, torch.jit.export(fn))


def _render(dataset_methods, needs_dummy_forward: bool) -> str:
  view_mods = {v.__module__ for _, ds, _ in dataset_methods.values() for v in ds.values()}
  annotation_mods = {
    m
    for _, ds, hints in dataset_methods.values()
    for p, hint in hints.items()
    if p not in ds
    for m in _annotation_modules(hint)
  }
  lines = ["import torch", "from typing import Dict, List, Optional, Tuple"]
  lines += [f"import {m}" for m in sorted(view_mods | annotation_mods)]
  for attr, (params, datasets, hints) in dataset_methods.items():
    # The agent loads config.json's datasets into a map and binds source()'s arguments
    # positionally, so the entry must declare them sorted by dataset class name. The call
    # through to the user's method stays in its own declaration order.
    order = (
      sorted(params, key=lambda p: datasets[p].__name__ if p in datasets else p)
      if attr == "source" else params
    )
    sig = [
      f"{p}: torch.classes.ifed.Dataset" if p in datasets
      else f"{p}: {_annotation_source(hints.get(p))}"
      for p in order
    ]
    call = [
      f"{datasets[p].__module__}.{datasets[p].__name__}({p})" if p in datasets else p
      for p in params
    ]
    lines += [
      "@torch.jit.export",
      f"def {attr}_entry(self, {', '.join(sig)}) -> "
      f"{_annotation_source(hints.get('return'))}:",
      f"  return self.{attr}({', '.join(call)})",
    ]
  if needs_dummy_forward:
    lines += [
      "def forward(self) -> torch.Tensor:",
      "  return torch.zeros(1)",
    ]
  return "\n".join(lines) + "\n"


def _import_entry(source: str, model_class, dataset_methods, needs_dummy_forward: bool):
  from ifed._codegen import define_module

  reference = _entries.get(model_class)
  cached = reference() if reference is not None else None
  if cached is not None:
    return cached

  # Only the adapters need source for TorchScript. Their module owns no model state and
  # can be shared by unrelated classes with the same dataset signatures.
  digest = hashlib.sha256(source.encode()).hexdigest()[:12]
  mod_name = f"{_ENTRY_MODULE}_{digest}"
  origin = f"<ifed entry {digest}>"
  module = define_module(mod_name, source, origin)
  methods = {f"{attr}_entry": getattr(module, f"{attr}_entry") for attr in dataset_methods}
  if needs_dummy_forward:
    methods["forward"] = module.forward
  cls = type("Entry", (model_class,), {"__module__": __name__, **methods})
  # Neither the cache nor the shared methods may keep a discarded model alive.
  _entries[model_class] = weakref.ref(cls)
  return cls


def build(model_class, analysis):
  _script_signature_dataclasses(model_class)
  dataset_methods, plain = _classify(model_class)
  flow_kind = analysis.config_json["flow"]["kind"]
  is_collect = flow_kind == "collect"
  required = ["source", "load", "dump"]
  if not is_collect:
    required.append("forward")
  if flow_kind == "train":
    required.append("loss")
  if analysis.evaluate_present:
    required.append("evaluate")
  for name in required:
    method = getattr(model_class, name, None)
    if not callable(method) or (name == "forward" and method is nn.Module.forward):
      raise ValueError(f"Model '{model_class.__name__}' must define '{name}()'")

  for attr in plain:
    _export(model_class, attr)
  if analysis.evaluate_present:
    _export(model_class, "evaluate")

  needs_dummy_forward = is_collect and not hasattr(model_class, "forward")
  source = _render(dataset_methods, needs_dummy_forward)
  return _import_entry(source, model_class, dataset_methods, needs_dummy_forward)()
