"""FunctionalModel — a jit-compatible FederatedModel built from a functional loss.

The opaque-style entry point for interactive tasks: instead of subclassing
``FederatedModel``, the caller supplies a single functional loss with explicit
parameters::

    def loss_fn(params: Dict[str, torch.Tensor], data: Dict[str, torch.Tensor]) -> torch.Tensor:
        pred = data["sepal_length"].unsqueeze(1) @ params["w"] + params["b"]
        return ((pred.squeeze(-1) - data["sepal_width"]) ** 2).mean()

    model = ifed.FunctionalModel(
        loss_fn,
        params={"w": torch.zeros(1, 1), "b": torch.zeros(1)},
        data=Iris,
        batch_size=32,
    )

``generate_plan()`` emits a normal plan module around it, using the
forward-is-loss trick: the generated ``forward(data)`` rebuilds the params
dict from the module's registered parameters and returns ``loss_fn(params,
data)``; the generated ``loss(output, data)`` is the identity, so the C++
training contract (forward -> loss -> backward) is satisfied with the output
*being* the loss. With the default FedSGD flow (``Flow.Train(optimizer=None)``)
gradients accumulate over the local data and ``dump()`` returns them.

Constraints (inherited from ``torch.jit.script`` and source generation):

- ``loss_fn`` and the ``data`` Dataset class must be top-level,
  source-available definitions (no lambdas, no closures over runtime state)
  written in the TorchScript subset, with TorchScript-friendly annotations.
- ``params`` keys must be valid Python identifiers; values define the
  parameter shapes/dtypes (actual values travel per round via ``load``).
- The loss reduction (``.mean()`` vs ``.sum()`` over the local batch) is part
  of the caller's contract — it determines the scale of the gradients the
  server aggregates.
"""

import inspect
import keyword
import os
import textwrap
from typing import Callable, Dict, NamedTuple, Optional

import torch

from ifed.config import Flow, _OptimizerBase
from ifed.metrics import MetricsBundle
from ifed.types import Dataset


class AgentState(NamedTuple):
  """The agent round-trip state every functional plan uses.

  ``params`` carries model parameters to the agent and — with the FedSGD
  flow — gradients back from it. Pickled server callbacks (prepare /
  aggregate) construct and receive this exact shape.
  """
  params: Optional[Dict[str, torch.Tensor]]
  metrics: MetricsBundle


def empty_metrics() -> MetricsBundle:
  return MetricsBundle(scalars={}, histograms={})


_MODEL_CLASS_NAME = "FunctionalLossModel"

_DTYPE_NAMES = {
  torch.float16: "torch.float16",
  torch.bfloat16: "torch.bfloat16",
  torch.float32: "torch.float32",
  torch.float64: "torch.float64",
  torch.int8: "torch.int8",
  torch.int16: "torch.int16",
  torch.int32: "torch.int32",
  torch.int64: "torch.int64",
  torch.uint8: "torch.uint8",
  torch.bool: "torch.bool",
}


def _optimizer_source(optimizer) -> str:
  if optimizer is None:
    return "None"
  if not isinstance(optimizer, _OptimizerBase):
    raise ValueError(f"Unsupported optimizer: {optimizer!r}")
  # Reconstruct the constructor call from the instance attributes; every
  # Optimizer.* class takes only float keyword arguments.
  name = {"sgd": "Sgd", "adam": "Adam", "adamw": "AdamW"}.get(optimizer._type)
  if name is None:
    raise ValueError(f"Unsupported optimizer type: {optimizer._type!r}")
  args = ", ".join(
    f"{field}={value!r}"
    for field, value in vars(optimizer).items()
    if not field.startswith("_")
  )
  return f"Optimizer.{name}({args})"


def _flow_source(flow) -> str:
  if not isinstance(flow, Flow.Train):
    raise ValueError(
      f"FunctionalModel supports Flow.Train only; got {type(flow).__qualname__}"
    )
  if flow.evaluate is not None:
    raise ValueError("FunctionalModel does not support TrainEvaluate (forward output is the loss)")
  return (
    f"Flow.Train(optimizer={_optimizer_source(flow.optimizer)}, "
    f"local_epochs={flow.local_epochs}, shuffle={flow.shuffle})"
  )


def _source_of(obj, kind: str) -> str:
  name = getattr(obj, "__name__", None)
  if name == "<lambda>":
    raise ValueError(f"{kind} must be a named top-level function, not a lambda")
  if getattr(obj, "__qualname__", name) != name:
    raise ValueError(f"{kind} '{name}' must be defined at module top level")
  try:
    return textwrap.dedent(inspect.getsource(obj))
  except (OSError, TypeError) as e:
    raise ValueError(
      f"cannot read the source of {kind} '{name}': it must be defined in a "
      f"source file (not a REPL cell or generated code)"
    ) from e


class FunctionalModel:
  """A plan factory: functional loss + params template -> compilable plan."""

  def __init__(
    self,
    loss_fn: Callable,
    *,
    params: Dict[str, torch.Tensor],
    data: type,
    flow: Optional[Flow.Train] = None,
    batch_size: Optional[int] = None,
  ):
    if not callable(loss_fn):
      raise ValueError("loss_fn must be callable")
    signature = inspect.signature(loss_fn)
    if len(signature.parameters) != 2:
      raise ValueError(
        f"loss_fn must take exactly (params, data); got {list(signature.parameters)}"
      )
    if not params:
      raise ValueError("params template must contain at least one entry")
    for name, value in params.items():
      if not name.isidentifier() or keyword.iskeyword(name):
        raise ValueError(f"params key {name!r} must be a valid Python identifier")
      if name in ("flow", "batch_size", "training") or name.startswith("_"):
        raise ValueError(f"params key {name!r} collides with a reserved attribute")
      if not isinstance(value, torch.Tensor):
        raise ValueError(f"params[{name!r}] must be a torch.Tensor, got {type(value).__name__}")
      if value.dtype not in _DTYPE_NAMES:
        raise ValueError(f"params[{name!r}] has unsupported dtype {value.dtype}")
    if not (isinstance(data, type) and issubclass(data, Dataset)):
      raise ValueError("data must be an ifed.Dataset subclass")

    self.loss_fn = loss_fn
    self.params = dict(params)
    self.data = data
    self.flow = flow if flow is not None else Flow.Train(optimizer=None)
    self.batch_size = batch_size
    # Validate flow + sources eagerly so mistakes surface at construction.
    self._flow_src = _flow_source(self.flow)
    self._loss_src = _source_of(loss_fn, "loss_fn")
    self._data_src = _source_of(data, "the data Dataset class")

  @property
  def model_class_name(self) -> str:
    return _MODEL_CLASS_NAME

  def plan_source(self) -> str:
    """The generated plan module (model class only; server callbacks are
    submitted separately as pickled objects)."""
    loss_name = self.loss_fn.__name__
    data_name = self.data.__name__

    param_defs = "\n".join(
      f"    self.{name} = nn.Parameter(torch.zeros("
      f"{tuple(tensor.shape)!r}, dtype={_DTYPE_NAMES[tensor.dtype]}))"
      for name, tensor in self.params.items()
    )
    params_dict = ", ".join(f'"{name}": self.{name}' for name in self.params)

    return f'''"""Generated by ifed.FunctionalModel — do not edit."""

import torch
import torch.nn as nn
from typing import Dict, List, NamedTuple, Optional

import ifed
from ifed import (
  Dataset, Integer, Float, Boolean, String, Categorical,
  FederatedModel, Flow, Optimizer, MetricsBundle, load_params, dump_params,
)


{self._data_src.rstrip()}


{self._loss_src.rstrip()}


class AgentState(NamedTuple):
  params: Optional[Dict[str, torch.Tensor]]
  metrics: MetricsBundle


class {_MODEL_CLASS_NAME}(FederatedModel):
  def __init__(self):
    super().__init__(
      flow={self._flow_src},
      batch_size={self.batch_size!r},
    )
{param_defs}

  def load(self, state: AgentState) -> None:
    load_params(self, state.params)

  def dump(self) -> AgentState:
    hist: Dict[str, List[float]] = {{}}
    return AgentState(params=dump_params(self), metrics=MetricsBundle(scalars={{"_": 0.0}}, histograms=hist))

  def source(self, data: {data_name}) -> Dict[str, torch.Tensor]:
    return data.tensors()

  def forward(self, data: Dict[str, torch.Tensor]) -> torch.Tensor:
    params: Dict[str, torch.Tensor] = {{{params_dict}}}
    return {loss_name}(params, data)

  # noinspection PyMethodMayBeStatic
  def loss(self, output: torch.Tensor, data: Dict[str, torch.Tensor]) -> torch.Tensor:
    return output
'''

  def generate_plan(self, target_dir: str) -> str:
    """Write the generated plan module into ``target_dir``; returns the
    plan.py path (the input for ``ifed_compiler.compile_plan``)."""
    os.makedirs(target_dir, exist_ok=True)
    plan_path = os.path.join(target_dir, "plan.py")
    with open(plan_path, "w") as f:
      f.write(self.plan_source())
    return plan_path
