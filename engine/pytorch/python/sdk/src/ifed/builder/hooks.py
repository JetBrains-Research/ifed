"""The model methods ``build_train`` installs by default, and the losses it ships.

The ``_template_*`` functions are never called from Python: ``builder._install`` clones each
one under the name the model needs, with the classes its source text mentions injected into a
copy of this module's globals, and TorchScript compiles it from there. So every name a
template's text mentions has to be importable here.

``source`` and the named ``forward`` have no fixed arity, so they are generated at the shape the
plan needs and then cloned by the same ``_install``.
"""

import hashlib
from typing import TYPE_CHECKING, Callable, Dict, List, Union

import torch
import torch.nn.functional as F

from ifed._params import dump_params, load_params
from ifed._codegen import define_module
from ifed.config import EvalContext
from ifed.states import AgentState

# never executed: the names below only exist in the globals copy _install compiles against,
# and declaring them here is what lets an IDE and a type checker read the template text
if TYPE_CHECKING:
  _IFED_USER_LOSS: Callable[..., torch.Tensor]
  _IFED_USER_EVALUATE: Callable[..., Dict[str, Union[float, List[float]]]]


def _permute(out: Dict[str, torch.Tensor]) -> Dict[str, torch.Tensor]:
  """A fresh row order each round, so a held-out tail is not one end of a sorted column."""
  rows = -1
  device = torch.device("cpu")
  for key in out:
    size = out[key].size(0)
    if size > rows:
      rows = size
      device = out[key].device
  if rows <= 1:
    return out
  # A tensor-derived device keeps entropy seeding at runtime rather than frozen in TorchScript.
  generator = torch.Generator(device=device)
  generator = generator.manual_seed(generator.seed())
  order = torch.randperm(rows, generator=generator, device=device)
  shuffled: Dict[str, torch.Tensor] = {}
  for key in out:
    value = out[key]
    if value.size(0) == rows:
      shuffled[key] = value.index_select(0, order)
    else:
      shuffled[key] = value
  return shuffled


def _asis(out: Dict[str, torch.Tensor]) -> Dict[str, torch.Tensor]:
  """No holdout to draw, so the rows reach training as source() left them."""
  return out


def _define(name: str, text: str):
  """One generated module per shape: the text's digest names it, so equal shapes share one."""
  digest = hashlib.sha256(text.encode()).hexdigest()[:12]
  module = define_module(f"_ifed_{name}_{digest}", text, f"<ifed {name} {digest}>")
  return getattr(module, name)


_GENERATED_HEAD = "import torch\nfrom typing import Dict\n\n\n"


def _source_template(count: int, kind: str, columns: List[str], target: str, name: str):
  """``source`` over any number of datasets: the Dataset's own tensors, a source object, or a function."""
  params = ", ".join(f'd{index}: "_IFED_D{index}"' for index in range(count))
  args = ", ".join(f"d{index}" for index in range(count))
  if kind == "class":
    read = "d0.tensors()"
  elif kind == "obj":
    read = f"self.src({args})"
  else:
    read = f"_IFED_USER_SOURCE({args})"
  checks = ""
  for field in [*columns, target]:
    reason = "configured as target" if field == target else f"required by {name}.forward()"
    message = f"source() is missing {field!r}, {reason}. Available fields: "
    checks += (
      f"  if {field!r} not in out:\n"
      f"    raise ValueError({message!r} + str(list(out.keys())))\n"
    )
  # the row-order wrapper is one name in the text; which function it binds to arrives injected
  # With no input dataset, weight the agent by the rows it generated. Leave invalid scalar
  # columns for the runtime's source-rank validation rather than failing on size(0) here.
  seen = "float(d0.len())" if count else (
    f"float(out[{target!r}].size(0)) if out[{target!r}].dim() > 0 else 0.0"
  )
  count_rows = f"  if self.trains:\n    self.seen += {seen}\n"
  return _define("source", (
    f"{_GENERATED_HEAD}"
    f"def source(self, {params}) -> Dict[str, torch.Tensor]:\n"
    f"{count_rows if count else ''}"
    f"  out = {read}\n"
    f"{checks}"
    f"{count_rows if not count else ''}"
    f"  return _IFED_PERMUTE(out)\n"
  ))


def _collect_source_template(count: int, kind: str):
  """``source`` for a collect flow: run the map over the datasets and stash what it returned."""
  params = ", ".join(f'd{index}: "_IFED_D{index}"' for index in range(count))
  args = ", ".join(f"d{index}" for index in range(count))
  read = f"self.src({args})" if kind == "obj" else f"_IFED_USER_MAP({args})"
  return _define("source", (
    f"{_GENERATED_HEAD}"
    f"def source(self, {params}) -> Dict[str, torch.Tensor]:\n"
    f"  self.stash = {read}\n"
    f"  return {{}}\n"
  ))


def _collect_dump_template():
  """``dump`` for a collect flow: what the map stashed is the whole agent state."""
  return _define("dump", (
    f"{_GENERATED_HEAD}"
    f'def dump(self) -> "_IFED_STATS":\n'
    f"  return self.stash\n"
  ))


def _collect_load_template():
  """``load`` for a collect flow: no weights travel, so there is nothing to load."""
  return _define("load", (
    f"{_GENERATED_HEAD}"
    f'def load(self, state: "_IFED_STATS") -> None:\n'
    f"  pass\n"
  ))


def _tabular_forward_template(columns: List[str], unwrap: bool):
  """Flatten numeric fields per row and concatenate in schema declaration order."""
  lines = []
  for index, column in enumerate(columns):
    lines += [
      f"  c{index} = data[{column!r}]",
      f"  c{index} = c{index}.unsqueeze(1) if c{index}.dim() == 1 else c{index}.flatten(1)",
    ]
  args = ", ".join(f"c{index}.float()" for index in range(len(columns)))
  first = "[0]" if unwrap else ""
  lines.append(f"  return self.net(torch.cat([{args}], dim=1)){first}")
  return _define("forward", (
    f"{_GENERATED_HEAD}"
    f"def forward(self, data: Dict[str, torch.Tensor]) -> torch.Tensor:\n"
    + "\n".join(lines) + "\n"
  ))


def _named_forward_template(columns: List[str], unwrap: bool):
  """``forward`` over the columns the net's parameters name, at whatever arity the net has."""
  args = ", ".join(f"data[{column!r}]" for column in columns)
  first = "[0]" if unwrap else ""
  return _define("forward", (
    f"{_GENERATED_HEAD}"
    f"def forward(self, data: Dict[str, torch.Tensor]) -> torch.Tensor:\n"
    f"  return self.net({args}){first}\n"
  ))


def _template_loss(self, output: torch.Tensor, data: Dict[str, torch.Tensor]) -> torch.Tensor:
  target = data[self.target]
  # a Final bool, so TorchScript folds it and never compiles the arity the user did not write
  if self.loss_data:
    value = _IFED_USER_LOSS(output, target, data)
  else:
    value = _IFED_USER_LOSS(output, target)
  count = float(target.size(0))
  self.rows += count
  self.loss_sum += value.detach() * count
  return value * count if self.gradients else value


def _template_track(self, output: torch.Tensor, target: torch.Tensor, ctx: EvalContext) -> None:
  pass


def _template_track_update(self, output: torch.Tensor, target: torch.Tensor,
                           ctx: EvalContext) -> None:
  self.metrics.update(output, target, ctx)


def _template_eval(self, output: torch.Tensor, data: Dict[str, torch.Tensor],
                   ctx: EvalContext) -> None:
  target = data[self.target]
  self._track(output, target, ctx)
  if self.eval_data:
    tracked = _IFED_USER_EVALUATE(output, target, data)
  else:
    tracked = _IFED_USER_EVALUATE(output, target)
  # a per-key loop, not one typed dict: a user 'Dict[str, float]' is not the union track() takes
  weight = float(target.size(0))
  for key in tracked:
    self.metrics.track(key, tracked[key], ctx, weight)


def _template_load(self, state: AgentState) -> None:
  params = state.params
  # None is iteration-1 seeding: the model keeps the weights it initialized itself
  if params is not None:
    prefixed: Dict[str, torch.Tensor] = {}
    for key, value in params.items():
      prefixed[self.prefix + key] = value
    load_params(prefixed)
  if self.trains:
    self.rows.zero_()
    self.loss_sum.zero_()
    self.seen.zero_()


def _loss_avg(rows: torch.Tensor, loss_sum: torch.Tensor) -> float:
  """The round's own loss off the two buffers loss() accumulates: every row weighted once."""
  return float((loss_sum / rows.clamp_min(1.0)).item())


def _template_dump(self) -> AgentState:
  params: Dict[str, torch.Tensor] = {}
  # a Final bool, so a round that takes no gradient compiles neither the scalars nor the loop
  if self.trains:
    # EvalStage.NONE: these are the round's own numbers, not one evaluation stage's
    ctx = EvalContext(0, -1, False, False, False)
    loss_rows = float(self.rows.item())
    # Gradient weights count trained rows; parameter weights count the source dataset once.
    self.metrics.track("n", loss_rows if self.gradients else float(self.seen.item()), ctx)
    self.metrics.track("loss", _loss_avg(self.rows, self.loss_sum), ctx, loss_rows)
    cut = len(self.prefix)
    # a source submodule's parameters are cut to the same length, so only net.* travels
    for key, value in dump_params().items():
      if key[:cut] == self.prefix:
        params[key[cut:]] = value / max(loss_rows, 1.0) if self.gradients else value
  return AgentState(params=params, metrics=self.metrics.collect())


def _loss_cross_entropy(output: torch.Tensor, target: torch.Tensor) -> torch.Tensor:
  if output.size(-1) == 1:
    raise ValueError(
      "Loss.cross_entropy reads one output column per class and the net produced one column in "
      "all, over which cross entropy is constant, so nothing would train. Pass Loss.bce for a "
      "binary target, or widen the net's last layer to one column per class."
    )
  return F.cross_entropy(output, target.long())


def _loss_mse(output: torch.Tensor, target: torch.Tensor) -> torch.Tensor:
  return F.mse_loss(output.squeeze(-1), target.float())


def _loss_bce(output: torch.Tensor, target: torch.Tensor) -> torch.Tensor:
  if bool(torch.logical_or(target < 0.0, target > 1.0).any().item()):
    raise ValueError(
      "Loss.bce reads the target as a 0/1 probability, and this target holds a value outside "
      "0/1, over which binary cross entropy is unbounded below, so training would drive the "
      "reported loss past zero instead of fitting anything. Pass Loss.cross_entropy for a class "
      "index, or name a 0/1 field as target=."
    )
  return F.binary_cross_entropy_with_logits(output.squeeze(-1), target.float())


class Loss:
  """The losses ``build_train`` ships, each a plain ``loss(output, target) -> Tensor``.

  Your own ``loss=`` has the same shape, or takes a third ``data`` parameter for the rest
  of ``source()``'s columns. Neither takes ``self``: the row count and the mean loss the
  server needs are counted around the call, not inside it.
  """

  cross_entropy = staticmethod(_loss_cross_entropy)
  mse = staticmethod(_loss_mse)
  bce = staticmethod(_loss_bce)
