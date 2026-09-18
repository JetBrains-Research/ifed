"""Defines generated modules in memory.

TorchScript compiles from retrieved source, not from files: ``inspect.getsource``
reads through ``linecache``, so registering the text there is enough. This is the
same mechanism that lets notebooks be scripted, and it keeps generated modules out
of the filesystem.

Set ``IFED_DUMP_GENERATED=<dir>`` to also write the text to disk when a scripting
error needs reading.
"""

import linecache
import os
import sys
import types
import weakref


def publish_class(module: types.ModuleType, cls: type, *, clear_source: bool = False):
  """Keep a generated class importable for its lifetime without owning it."""
  name = cls.__name__
  reference = weakref.ref(cls)
  namespace = module.__dict__
  namespace.pop(name, None)

  def get_attribute(attr):
    value = reference() if attr == name else None
    if value is None:
      raise AttributeError(f"module {module.__name__!r} has no attribute {attr!r}")
    return value

  module.__getattr__ = get_attribute
  module.__dir__ = lambda: sorted(set(namespace) | {name})
  sys.modules[module.__name__] = module
  weakref.finalize(cls, _release_module, module.__name__, weakref.ref(module),
                   module.__file__ if clear_source else None)
  return cls


def _release_module(name, reference, origin):
  if sys.modules.get(name) is reference():
    sys.modules.pop(name, None)
    if origin is not None:
      linecache.cache.pop(origin, None)


def define_module(mod_name: str, source: str, origin: str):
  """Execute ``source`` as ``mod_name`` and make its source retrievable."""
  cached = sys.modules.get(mod_name)
  if cached is not None and getattr(cached, "__file__", None) == origin:
    return cached

  # mtime None marks the entry as never stale, so checkcache() keeps it
  linecache.cache[origin] = (len(source), None, source.splitlines(keepends=True), origin)

  dump_dir = os.environ.get("IFED_DUMP_GENERATED")
  if dump_dir:
    os.makedirs(dump_dir, exist_ok=True)
    with open(os.path.join(dump_dir, mod_name + ".py"), "w") as f:
      f.write(source)

  mod = types.ModuleType(mod_name)
  mod.__file__ = origin
  sys.modules[mod_name] = mod
  try:
    exec(compile(source, origin, "exec"), mod.__dict__)
  except Exception:
    del sys.modules[mod_name]
    linecache.cache.pop(origin, None)
    raise
  return mod
