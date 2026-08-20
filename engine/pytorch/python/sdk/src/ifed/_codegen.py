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
