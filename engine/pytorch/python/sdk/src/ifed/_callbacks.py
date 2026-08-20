"""The plan's server callbacks: passed explicitly, or discovered by name."""

import os

# the phase set is the ABI's contract, not ours
from ifed_server_abi import NAMES


def resolve(modules, prepare=None, aggregate=None, finalize=None) -> dict:
  passed = {"prepare": prepare, "aggregate": aggregate, "finalize": finalize}
  found = {}
  for name in NAMES:
    fn = passed[name] if passed[name] is not None else _discover(modules, name)
    if fn is None:
      continue
    if not callable(fn):
      raise ValueError(
        f"Server callback '{name}' is {type(fn).__name__}, not a callable."
      )
    found[name] = fn
  if not found:
    return {}
  missing = [name for name in NAMES if name not in found]
  if missing:
    raise ValueError(
      f"Incomplete server plan: found {sorted(found)} but not {missing}. "
      f"A plan defines all of {list(NAMES)} or none of them."
    )
  return found


def _discover(modules, name):
  found, owner = None, None
  for module in modules:
    candidate = getattr(module, name, None)
    if not callable(candidate):
      continue
    if found is None:
      found, owner = candidate, _label(module)
    elif candidate is not found:
      raise ValueError(
        f"Conflicting definition of '{name}' in {owner} and {_label(module)}; "
        f"each server callback may be defined in only one plan module."
      )
  return found


def _label(module) -> str:
  src = getattr(module, "__file__", None)
  return os.path.basename(src) if src else getattr(module, "__name__", str(module))
