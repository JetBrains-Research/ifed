"""Compiles the codec that writes agent-bound state.

The agent-bound state is the one the C++ bridge reads, so it stays a scripted
archive. Building that archive needs the state type, and the server has no source
to compile it from — so the compiler emits the wrapper once, here, where the plan
is still importable, and ships it as a binary.

Carrying the type also fixes empty containers: ``torch._C._pickle_save`` cannot
infer the element type of an empty dict, while a scripted ``put_state`` takes it
from the method schema.
"""

from typing import get_type_hints

from ifed._codec import wrapper_for
from ifed._torchscript import save as jit_save
from ifed._wire import CODEC_NAME

def agent_state_class(model_class):
  """The type the agent's load() declares — what prepare must produce."""
  load = getattr(model_class, "load", None)
  if load is None:
    return None
  try:
    hints = get_type_hints(load)
  except Exception:
    return None
  for name, hint in hints.items():
    if name != "return" and isinstance(hint, type):
      return hint
  return None


def build(model_class, path) -> bool:
  """Emit the agent-state codec next to the server plan, for the server to use."""
  state_cls = agent_state_class(model_class)
  if state_cls is None:
    return False
  jit_save(wrapper_for(state_cls), path)
  return True


def save_state(state, path) -> None:
  """Write a state as a scripted archive, typed by its own class.

  Only the compiler may do this: it still has the plan's source. The server
  writes agent state through the shipped codec instead.
  """
  from ifed._wire import as_plain_tuples

  wrapper = wrapper_for(type(state))
  wrapper.put_state(as_plain_tuples(state))
  jit_save(wrapper, path)
