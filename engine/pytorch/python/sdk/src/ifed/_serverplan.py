"""Turning a plan's callbacks into a bundle: wrap each in an adapter, then let the
ABI write it. Which modules travel is the ABI's call, from the reader's catalog."""

import dis
import inspect
import os

import ifed_server_abi
from ifed_server_abi import CALLBACKS_NAME, ServerAbi, check_phases, save

from ifed import _adapters, _dryrun
from ifed._callbacks import NAMES

# this package travels inside the bundle, so the reader has no copy to import
_SDK_ROOT = __name__.split(".")[0]


def dump(callbacks: dict, path) -> None:
  check_phases(callbacks, f"refusing to write '{path}'")
  for name in NAMES:
    _reject_call_time_imports(callbacks[name])
  save({name: _adapters.BY_PHASE[name](callbacks[name]) for name in NAMES}, path)


def dryrun(bundle_path) -> None:
  """Run the bundle the way the executor will: phases on dummy state, SDK not installed.

  Reaches where a bytecode scan cannot - helpers and nested code - but only along the path
  dummy state carries it. `dump` already rejected a call-time import written directly in a
  callback, so this is the deeper half of the same question.
  """
  if _SDK_ROOT in ifed_server_abi.BY_REFERENCE:
    return  # the contract still promises the SDK on the reader, so nothing to prove
  _dryrun.exercise(bundle_path, _SDK_ROOT)


def verify(bundle_path) -> None:
  """Check a bundle nothing local wrote: both halves, since `dump` never ran on it."""
  for adapter in ServerAbi(bundle_path).phases.values():
    _reject_call_time_imports(adapter.callback)
  dryrun(bundle_path)


def server_state_cls(bundle_path) -> type:
  """The plan's server-state type, read off prepare()'s annotation."""
  return _adapters._get_param_type(ServerAbi(bundle_path).phases["prepare"].callback, 0)


def _reject_call_time_imports(callback) -> None:
  """A call-time import of this package would run on the reader, which has no copy of it."""
  code = inspect.unwrap(callback).__code__
  for ins in dis.get_instructions(code):
    imported = ins.argval or ""
    if ins.opname != "IMPORT_NAME" or imported.split(".")[0] != _SDK_ROOT:
      continue
    line = getattr(getattr(ins, "positions", None), "lineno", None) or code.co_firstlineno
    raise ValueError(
      f"{os.path.basename(code.co_filename)}:{line} in {code.co_name}() imports "
      f"'{imported}' inside the function body. The '{_SDK_ROOT}' package travels inside "
      f"the plan bundle, so the executor has no installed copy and a call-time import "
      f"fails there. Move it to module scope: put 'from {imported} import ...' at the "
      f"top of the file."
    )
