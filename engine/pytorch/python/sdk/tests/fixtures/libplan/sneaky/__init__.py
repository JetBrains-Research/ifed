"""A plan whose call-time SDK import hides in a helper, one frame below the callback."""

from mylib.model import Tiny, aggregate, finalize, init, prepare as base_prepare
from mylib.shapes import ServerState


def _helper(state):
  import ifed  # noqa: F401 - the defect: runs on the executor, which has no ifed

  return state


def prepare(server_state: ServerState):
  return _helper(base_prepare(server_state))
