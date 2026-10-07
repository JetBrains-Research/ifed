"""TorchScript deprecation filtering and SDK wrappers."""

import ast
import inspect
import textwrap
import typing
import warnings

import torch

_DEPRECATION = r"`torch\.jit\.[a-z_]+` is deprecated"


def suppress_deprecations():
  warnings.filterwarnings("ignore", category=FutureWarning, message=_DEPRECATION)


def _validate_annotations(target, seen=None, methods=None, owner=None):
  if seen is None:
    seen = set()
  key = (id(target), id(owner))
  if key in seen:
    return
  seen.add(key)
  if isinstance(target, torch.nn.Module):
    for module in target.modules():
      _validate_annotations(type(module), seen)
    return
  if inspect.isclass(target):
    resolved = {}
    properties = {}
    for cls in target.__mro__:
      if cls.__module__.startswith("torch."):
        continue
      for name, value in vars(cls).items():
        if name in resolved or name in ("__init__", "__new__"):
          continue
        if isinstance(value, (staticmethod, classmethod)):
          value = value.__func__
        if isinstance(value, property) and name not in getattr(target, "__jit_unused_properties__", []):
          properties[name] = value
        resolved[name] = value.fget if isinstance(value, property) else value
    for prop in properties.values():
      _validate_annotations(prop.fget, seen, resolved, target)
      if prop.fset:
        _validate_annotations(prop.fset, seen, resolved, target)
    for name, value in resolved.items():
      if inspect.isfunction(value) and (
        not issubclass(target, torch.nn.Module) or name == "forward"
        or getattr(value, "_torchscript_modifier", None) is torch._jit_internal.FunctionModifiers.EXPORT
      ):
        _validate_annotations(value, seen, resolved, target)
    return
  if not inspect.isfunction(target) or (target.__module__ or "").startswith("torch."):
    return
  modifier = getattr(target, "_torchscript_modifier", None)
  if modifier in (torch._jit_internal.FunctionModifiers.IGNORE, torch._jit_internal.FunctionModifiers.UNUSED):
    return
  annotation = inspect.signature(target).return_annotation
  try:
    annotation = typing.get_type_hints(target).get("return", annotation)
  except (NameError, TypeError):
    pass

  def untyped_list(hint):
    return hint is list or hint is typing.List or hint in ("list", "List", "typing.List") or any(
      untyped_list(arg) for arg in typing.get_args(hint)
    )

  # TorchScript can crash in native code when a list literal has an untyped return hint.
  if untyped_list(annotation):
    raise ValueError(
      f"{target.__qualname__}() has an unparameterized list return annotation; "
      "use list[torch.Tensor] or typing.List[torch.Tensor] with the actual element type."
    )
  scope = dict(target.__globals__)
  scope.update(inspect.getclosurevars(target).nonlocals)
  for name in target.__code__.co_names + target.__code__.co_freevars:
    helper = scope.get(name)
    if inspect.isfunction(helper):
      _validate_annotations(helper, seen)
  try:
    source = ast.parse(textwrap.dedent(inspect.getsource(target)))
  except (OSError, TypeError, SyntaxError):
    return
  for node in ast.walk(source):
    if not isinstance(node, ast.Attribute):
      continue
    names, root = [], node
    while isinstance(root, ast.Attribute):
      names.append(root.attr)
      root = root.value
    helper = scope.get(root.id) if isinstance(root, ast.Name) else None
    if isinstance(root, ast.Name) and root.id in ("self", "cls") and methods:
      helper = methods.get(names.pop())
    for name in reversed(names):
      if not (inspect.ismodule(helper) or inspect.isclass(helper)):
        helper = None
        break
      helper = inspect.getattr_static(helper, name, None)
      if isinstance(helper, (staticmethod, classmethod)):
        helper = helper.__func__
    if inspect.isfunction(helper):
      _validate_annotations(helper, seen, methods, owner)


def script(*args, **kwargs):
  """``torch.jit.script``, without the deprecation warning."""
  _validate_annotations(args[0] if args else kwargs.get("obj"))
  with warnings.catch_warnings():
    suppress_deprecations()
    return torch.jit.script(*args, **kwargs)


def save(*args, **kwargs):
  """``torch.jit.save``, without the deprecation warning. Takes a path or a file object."""
  with warnings.catch_warnings():
    suppress_deprecations()
    return torch.jit.save(*args, **kwargs)


def load(*args, **kwargs):
  """``torch.jit.load``, without the deprecation warning."""
  with warnings.catch_warnings():
    suppress_deprecations()
    return torch.jit.load(*args, **kwargs)
