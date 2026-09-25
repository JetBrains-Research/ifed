"""Run a compiled bundle's phases where the SDK is not importable, as the executor will.

State is synthesized from the plan's own annotations, so it satisfies the declared types
but not necessarily the plan's logic. Only an SDK import failure counts: anything else
means the dummy data did not carry far enough, which says nothing about the artifact.
"""

import os
import subprocess
import sys
import tempfile
from typing import Union, get_args, get_origin, get_type_hints

import torch

from ifed import _adapters
from ifed._wire import save_python_state

_TIMEOUT_SECONDS = 30


def exercise(bundle_path, sdk_root: str) -> None:
  import ifed_server_abi

  prepare = ifed_server_abi.ServerAbi(bundle_path).phases["prepare"].callback
  # Rehearsing needs a state of the declared shape to carry the call. A plan that declares
  # none cannot be rehearsed, which is not the same as a plan that fails: decline instead.
  try:
    state = _zero(_adapters._get_param_type(prepare, 0))
  except Exception as e:
    print(f"not exercised: {type(e).__name__}: {e}")
    return
  with tempfile.TemporaryDirectory(prefix="ifed-dryrun-") as work:
    server_state = os.path.join(work, "server.state")
    save_python_state(state, server_state)
    try:
      done = subprocess.run(
        [sys.executable, "-c", _READER, os.fspath(bundle_path), work, server_state, sdk_root],
        capture_output=True, text=True, timeout=_TIMEOUT_SECONDS,
      )
    except subprocess.TimeoutExpired:
      raise TimeoutError(
        f"Callback verification timed out after {_TIMEOUT_SECONDS} seconds for '{bundle_path}'. "
        "Check for blocking server callbacks, or use Compiler(..., verify=False) to skip the dry-run."
      ) from None
  if done.returncode != 0:
    raise ValueError(
      f"'{bundle_path}' fails when run without '{sdk_root}' installed, so it will fail on "
      f"the executor:\n{(done.stderr or done.stdout).strip()}"
    )


def _zero(hint):
  """A value of the declared type: the emptiest one, which is also round one's shape."""
  origin = get_origin(hint)
  if origin is Union:
    present = [a for a in get_args(hint) if a is not type(None)]
    return None if len(present) < len(get_args(hint)) else _zero(present[0])
  if origin is dict:
    return {}
  if origin is list:
    return []
  if _adapters._is_namedtuple_type(hint):
    return hint(**{f: _zero(h) for f, h in get_type_hints(hint).items()})
  if isinstance(hint, type):
    if issubclass(hint, bool):
      return False
    if issubclass(hint, int):
      return 0
    if issubclass(hint, float):
      return 0.0
    if issubclass(hint, str):
      return ""
    if issubclass(hint, torch.Tensor):
      return torch.zeros(1)
  return None


# Each phase feeds the next, so only the server state is synthesized: the agent and
# intermediate states are the ones prepare actually produced.
_READER = """
import os, sys
import cloudpickle, ifed_server_abi

bundle, work, server_state, sdk_root = sys.argv[1:5]


class Blocker:
  def find_spec(self, name, path=None, target=None):
    if name.split(".")[0] == sdk_root:
      raise ImportError(f"the executor has no {name}")
    return None


sys.meta_path.insert(0, Blocker())
abi = ifed_server_abi.ServerAbi(bundle)
agent, inter = os.path.join(work, "a.state"), os.path.join(work, "i.state")
aggr, out = os.path.join(work, "g.state"), os.path.join(work, "o.state")

for name, call in (
  ("prepare", lambda: abi.prepare(server_state, agent, inter)),
  ("aggregate", lambda: abi.aggregate([agent], aggr)),
  ("finalize", lambda: abi.finalize(aggr, inter, out)),
):
  try:
    call()
  except ImportError as e:
    print(f"{name}() imports the SDK where it is not installed: {e}", file=sys.stderr)
    sys.exit(3)
  except Exception as e:
    print(f"{name} not exercised: dummy state stopped at {type(e).__name__}: {e}")
    break
"""
