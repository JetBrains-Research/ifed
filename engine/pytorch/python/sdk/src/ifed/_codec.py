"""The scripted wrapper that carries a state's type.

Agent-bound state stays a scripted archive because the C++ bridge reads it, and
because a schema is the only way to type an empty container. The compiler emits
one of these next to the server plan; a source-based plan can also build it on
demand, which a pickled plan cannot.
"""

import hashlib

from ifed._codegen import define_module
from ifed._torchscript import script as jit_script

_TEMPLATE = '''import torch
import torch.nn as nn
from typing import Optional
import {module} as _plan


class _StateWrapper(nn.Module):
  state: Optional[_plan.{cls}]

  def __init__(self):
    super().__init__()
    self.state = None

  @torch.jit.export
  def put_state(self, s: _plan.{cls}) -> None:
    self.state = s

  @torch.jit.export
  def get_state(self) -> _plan.{cls}:
    s = self.state
    assert s is not None
    return s

  def forward(self) -> torch.Tensor:
    return torch.zeros(1)
'''


def wrapper_for(state_cls):
  """A scripted ``_StateWrapper`` typed for ``state_cls``."""
  source = _TEMPLATE.format(module=state_cls.__module__, cls=state_cls.__name__)
  # name it after the source, or a second plan in the same process reuses this one
  digest = hashlib.sha256(source.encode()).hexdigest()[:12]
  module = define_module(
    f"_ifed_codec_{state_cls.__name__}_{digest}",
    source,
    f"<ifed codec {state_cls.__name__} {digest}>",
  )
  return jit_script(module._StateWrapper())
