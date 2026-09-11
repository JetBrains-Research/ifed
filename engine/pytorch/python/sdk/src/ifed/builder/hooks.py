"""The model methods ``build_train`` installs by default, and the losses it ships.

The ``_template_*`` functions are never called from Python: ``builder._install`` clones each
one under the name the model needs, with the classes its source text mentions injected into a
copy of this module's globals, and TorchScript compiles it from there. So every name a
template's text mentions has to be importable here.
"""

from typing import TYPE_CHECKING, Callable, Dict, List, Union

import torch
import torch.nn.functional as F

from ifed import dump_params, load_params
from ifed.config import EvalContext
from ifed.states import AgentState

# never executed: the names below only exist in the globals copy _install compiles against,
# and declaring them here is what lets an IDE and a type checker read the template text
if TYPE_CHECKING:
  from ifed.types import Dataset

  _IFED_D0 = Dataset
  _IFED_D1 = Dataset
  _IFED_D2 = Dataset
  _IFED_USER_SOURCE: Callable[..., Dict[str, torch.Tensor]]
  _IFED_PERMUTE: Callable[[Dict[str, torch.Tensor]], Dict[str, torch.Tensor]]
  _IFED_USER_LOSS: Callable[..., torch.Tensor]
  _IFED_USER_EVALUATE: Callable[..., Dict[str, Union[float, List[float]]]]


def _permute(out: Dict[str, torch.Tensor]) -> Dict[str, torch.Tensor]:
  """A fresh row order each round, so a held-out tail is not one end of a sorted column."""
  rows = -1
  for key in out:
    size = out[key].size(0)
    if size > rows:
      rows = size
  if rows <= 1:
    return out
  order = torch.randperm(rows)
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


def _template_source1(self, d0: "_IFED_D0") -> Dict[str, torch.Tensor]:
  # every guard here is Final, so only the branch this plan uses is ever compiled
  if self.from_class:
    out = d0.tensors()
    if self.has_tok:
      strings = d0.strings()
      # the field and column names travel in self.emb*, so none of them is baked into this text
      for index in range(len(self.emb)):
        input_ids, attention_mask = strings.get(self.emb[index]).tokenize(self.tok)
        out[self.emb_ids[index]] = input_ids
        out[self.emb_mask[index]] = attention_mask
  elif self.source_is_module:
    out = self.source_module(d0)
  elif self.has_tok:
    out = _IFED_USER_SOURCE(d0, self.tok)
  else:
    out = _IFED_USER_SOURCE(d0)
  return _IFED_PERMUTE(out)


def _template_source2(self, d0: "_IFED_D0", d1: "_IFED_D1") -> Dict[str, torch.Tensor]:
  if self.source_is_module:
    out = self.source_module(d0, d1)
  elif self.has_tok:
    out = _IFED_USER_SOURCE(d0, d1, self.tok)
  else:
    out = _IFED_USER_SOURCE(d0, d1)
  return _IFED_PERMUTE(out)


def _template_source3(
  self, d0: "_IFED_D0", d1: "_IFED_D1", d2: "_IFED_D2",
) -> Dict[str, torch.Tensor]:
  if self.source_is_module:
    out = self.source_module(d0, d1, d2)
  elif self.has_tok:
    out = _IFED_USER_SOURCE(d0, d1, d2, self.tok)
  else:
    out = _IFED_USER_SOURCE(d0, d1, d2)
  return _IFED_PERMUTE(out)


# one per dataset count: TorchScript reads each parameter's type off the template's own text
_SOURCE_TEMPLATES = (_template_source1, _template_source2, _template_source3)


def _template_forward(self, data: Dict[str, torch.Tensor]) -> torch.Tensor:
  columns: List[torch.Tensor] = []
  for name in self.features:
    column = data[name]
    columns.append(column.reshape([column.size(0), -1]).float())
  return self.net(torch.cat(columns, dim=1))


def _template_forward_first(self, data: Dict[str, torch.Tensor]) -> torch.Tensor:
  columns: List[torch.Tensor] = []
  for name in self.features:
    column = data[name]
    columns.append(column.reshape([column.size(0), -1]).float())
  return self.net(torch.cat(columns, dim=1))[0]


def _template_forward_named1(self, data: Dict[str, torch.Tensor]) -> torch.Tensor:
  return self.net(data[self.arg0])


def _template_forward_named2(self, data: Dict[str, torch.Tensor]) -> torch.Tensor:
  return self.net(data[self.arg0], data[self.arg1])


def _template_forward_named3(self, data: Dict[str, torch.Tensor]) -> torch.Tensor:
  return self.net(data[self.arg0], data[self.arg1], data[self.arg2])


def _template_forward_named4(self, data: Dict[str, torch.Tensor]) -> torch.Tensor:
  return self.net(data[self.arg0], data[self.arg1], data[self.arg2], data[self.arg3])


def _template_forward_named5(self, data: Dict[str, torch.Tensor]) -> torch.Tensor:
  return self.net(
    data[self.arg0], data[self.arg1], data[self.arg2],
    data[self.arg3], data[self.arg4],
  )


def _template_forward_named6(self, data: Dict[str, torch.Tensor]) -> torch.Tensor:
  return self.net(
    data[self.arg0], data[self.arg1], data[self.arg2],
    data[self.arg3], data[self.arg4], data[self.arg5],
  )


def _template_forward_named7(self, data: Dict[str, torch.Tensor]) -> torch.Tensor:
  return self.net(
    data[self.arg0], data[self.arg1], data[self.arg2],
    data[self.arg3], data[self.arg4], data[self.arg5],
    data[self.arg6],
  )


def _template_forward_named8(self, data: Dict[str, torch.Tensor]) -> torch.Tensor:
  return self.net(
    data[self.arg0], data[self.arg1], data[self.arg2],
    data[self.arg3], data[self.arg4], data[self.arg5],
    data[self.arg6], data[self.arg7],
  )


# one per parameter count: TorchScript needs the call written out, so the arity is in
# the text, and self.argN are Final so each lookup compiles against a constant name
_NAMED_FORWARDS = {
  1: _template_forward_named1,
  2: _template_forward_named2,
  3: _template_forward_named3,
  4: _template_forward_named4,
  5: _template_forward_named5,
  6: _template_forward_named6,
  7: _template_forward_named7,
  8: _template_forward_named8,
}


# the '_first' twins are for a net whose outputs arrive as a tuple, as a traced model's do
def _template_forward_named1_first(self, data: Dict[str, torch.Tensor]) -> torch.Tensor:
  return self.net(data[self.arg0])[0]


def _template_forward_named2_first(self, data: Dict[str, torch.Tensor]) -> torch.Tensor:
  return self.net(data[self.arg0], data[self.arg1])[0]


def _template_forward_named3_first(self, data: Dict[str, torch.Tensor]) -> torch.Tensor:
  return self.net(data[self.arg0], data[self.arg1], data[self.arg2])[0]


def _template_forward_named4_first(self, data: Dict[str, torch.Tensor]) -> torch.Tensor:
  return self.net(data[self.arg0], data[self.arg1], data[self.arg2], data[self.arg3])[0]


def _template_forward_named5_first(self, data: Dict[str, torch.Tensor]) -> torch.Tensor:
  return self.net(
    data[self.arg0], data[self.arg1], data[self.arg2],
    data[self.arg3], data[self.arg4],
  )[0]


def _template_forward_named6_first(self, data: Dict[str, torch.Tensor]) -> torch.Tensor:
  return self.net(
    data[self.arg0], data[self.arg1], data[self.arg2],
    data[self.arg3], data[self.arg4], data[self.arg5],
  )[0]


def _template_forward_named7_first(self, data: Dict[str, torch.Tensor]) -> torch.Tensor:
  return self.net(
    data[self.arg0], data[self.arg1], data[self.arg2],
    data[self.arg3], data[self.arg4], data[self.arg5],
    data[self.arg6],
  )[0]


def _template_forward_named8_first(self, data: Dict[str, torch.Tensor]) -> torch.Tensor:
  return self.net(
    data[self.arg0], data[self.arg1], data[self.arg2],
    data[self.arg3], data[self.arg4], data[self.arg5],
    data[self.arg6], data[self.arg7],
  )[0]


_NAMED_FORWARDS_FIRST = {
  1: _template_forward_named1_first,
  2: _template_forward_named2_first,
  3: _template_forward_named3_first,
  4: _template_forward_named4_first,
  5: _template_forward_named5_first,
  6: _template_forward_named6_first,
  7: _template_forward_named7_first,
  8: _template_forward_named8_first,
}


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
  return value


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
  self.rows.zero_()
  self.loss_sum.zero_()


def _loss_avg(rows: torch.Tensor, loss_sum: torch.Tensor) -> float:
  """The round's own loss off the two buffers loss() accumulates: every row weighted once."""
  return float((loss_sum / rows.clamp_min(1.0)).item())


def _template_dump(self) -> AgentState:
  # EvalStage.NONE: these are the round's own numbers, not one evaluation stage's
  ctx = EvalContext(0, -1, False, False, False)
  seen = float(self.rows.item())
  # loss() counts every row of every local epoch, so n_sum needs the epochs divided back out
  self.metrics._add_sum("n", seen / float(self.epochs), ctx)
  self.metrics.track_avg("loss", _loss_avg(self.rows, self.loss_sum), ctx, seen)
  params: Dict[str, torch.Tensor] = {}
  cut = len(self.prefix)
  for key, value in dump_params().items():
    params[key[cut:]] = value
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
