"""``plan.loss``: the plan's own loss over rows this process holds, with no agent involved.

The builder knows which datasets the plan reads and in what order ``source()`` takes them, so
the builder installs this: a ``Spec`` and a helper on the generated model class, with
``Plan.loss`` only forwarding. The rows go through the plan's own ``source()`` and ``forward()``,
and the number comes off the same ``rows``/``loss_sum`` buffers a round reports as its ``loss``.
"""

import copy
from dataclasses import dataclass
from typing import Any, Dict, Iterator, List, Optional, Tuple

import torch

from ifed.builder.hooks import _loss_avg


@dataclass
class Spec:
  """What the generated class needs to run its own loss here, filled by ``build_train``."""

  datasets: Tuple[type, ...]
  # the plan's own, so scoring batches at the size the caller chose, not at one full batch
  batch_size: Optional[int] = None
  # the copy plan.loss runs, built on the first call so the caller's net is never touched
  model: Any = None
  source_template: Any = None


def loss(cls, params, dataset, *, batch_size: Optional[int] = None, device: str = "cpu") -> float:
  spec = cls._ifed_local
  model = _model(cls, spec, params)
  views = _views(spec, dataset)
  step = spec.batch_size if batch_size is None else batch_size
  model.rows.zero_()
  model.loss_sum.zero_()
  model.seen.zero_()
  # evaluate= draws its holdout by permuting inside source(), and none is drawn here: scoring
  # leaves the caller's own random stream where it found it
  with torch.random.fork_rng(devices=[]), torch.no_grad():
    data = model.source(*views)
    model.to(device)
    for output, batch in _forward(model, data, step, device):
      model.loss(output, batch)
  return _loss_avg(model.rows, model.loss_sum)


def _forward(
  model, data, batch_size, device,
) -> Iterator[Tuple[torch.Tensor, Dict[str, torch.Tensor]]]:
  """Each batch's forward output with the batch it came from; a future predict() reads the same."""
  if not data:
    raise ValueError("source() returned an empty Dict[str, Tensor]")
  row_counts = {name: column.size(0) for name, column in data.items()}
  count = next(iter(row_counts.values()))
  if any(rows != count for rows in row_counts.values()):
    columns = ", ".join(f"{name}={rows}" for name, rows in row_counts.items())
    raise ValueError(
      f"source() returned tensors with inconsistent row counts: {columns}. "
      "Every tensor in the source() dict must have the same number of rows (size in dim 0)."
    )
  if batch_size is None:
    step = max(count, 1)
  else:
    step = int(batch_size)
    if step < 1:
      raise ValueError(
        f"plan.loss(batch_size={batch_size!r}) needs at least one row per batch. Leave it out "
        f"for the plan's own build_train(batch_size=...)."
      )
  cpu = torch.device(device).type == "cpu"
  for start in range(0, count, step):
    end = min(start + step, count)
    if cpu:
      index = torch.arange(start, end)
      batch = {name: column.index_select(0, index).to(device) for name, column in data.items()}
    else:
      batch = {name: column[start:end].to(device, copy=True, memory_format=torch.contiguous_format)
               for name, column in data.items()}
    yield model(batch), batch


def _model(cls, spec, params):
  if spec.model is None:
    model = cls()
    model.net = copy.deepcopy(model.net)
    if model.from_obj:
      spec.source_template = copy.deepcopy(model.src)
    # its own accumulator, so a call can never land in the round's numbers
    model.metrics = copy.deepcopy(model.metrics)
    spec.model = model
  # Each score starts from the same source state, even after an earlier call failed.
  if spec.model.from_obj:
    spec.model.src = copy.deepcopy(spec.source_template)
  spec.model.cpu()
  spec.model.eval()
  _load(spec.model.net, params)
  return spec.model


def _load(net, params) -> None:
  """The weights a round hands the agents: every trainable one, as ``load_params`` requires."""
  if params is None:
    raise ValueError(
      "plan.loss(params=None) has no weights to run. FedAvg's init() leaves params None -- "
      "round one starts from the weights net= baked into the plan, so the server carries none "
      "yet. Pass plan.init_state.params, which fills those weights in, or a round's own "
      "state.params."
    )
  if not isinstance(params, dict):
    raise TypeError(
      f"plan.loss(params=...) takes the {{name: tensor}} dict plan.init() and every round's "
      f"ServerState carry, got {type(params).__name__}."
    )
  report = net.load_state_dict(params, strict=False)
  trained = {name for name, value in net.named_parameters() if value.requires_grad}
  absent = sorted(name for name in report.missing_keys if name in trained)
  if absent:
    raise ValueError(
      f"plan.loss(params=...) carries no parameter {absent}, and the plan's net trains those, "
      f"so an agent handed this state would fail loading it too. Pass the whole dict a round's "
      f"ServerState.params holds."
    )
  if report.unexpected_keys:
    raise ValueError(
      f"plan.loss(params=...) carries {sorted(report.unexpected_keys)}, and this plan's net "
      f"holds no weight of that name, so this is another net's state and the number would be "
      f"scored from whatever the two happen to share. Pass this plan's own "
      f"ServerState.params, or plan.init_state.params."
    )


def _views(spec, dataset) -> List[Any]:
  """One dataset view per declared dataset, in the order ``source()`` takes its parameters."""
  from ifed.player import dataset_columns
  from ifed.task import BuiltInDataset, ParquetDataset

  expected = [ds.__name__ for ds in spec.datasets]
  given = list(dataset) if isinstance(dataset, (list, tuple)) else [dataset]
  if not expected:
    if given:
      raise ValueError("plan.loss for a generator takes dataset=[]; it reads no datasets.")
    return []
  for item in given:
    if not isinstance(item, (BuiltInDataset, ParquetDataset)):
      raise TypeError(
        f"plan.loss takes the datasets LocalDatastore takes -- {expected[0]}.from_rows(rows) "
        f"or {expected[0]}.from_parquet(path) -- and got {type(item).__name__}, which "
        f"carries no dataset name for source() to read its fields under."
      )
  names = [item.name for item in given]
  if sorted(names) != sorted(expected):
    raise ValueError(
      f"plan.loss was handed {names} and this plan's source() reads {expected}. Pass one "
      f"dataset per name, as {expected[0]}.from_rows(rows)."
    )
  by_name = {item.name: item for item in given}
  views = []
  for dataset_class in spec.datasets:
    item = by_name[dataset_class.__name__]
    columns, metadata = dataset_columns(item.name, item._source, dataset_class)
    plain, strings, nulls = _split(columns, metadata)
    _check(dataset_class, item.name, plain, set(strings))
    views.append(dataset_class(_native(plain, strings, nulls, metadata)))
  return views


def _split(columns, metadata):
  """The file's columns bucketed the way ``Dataset.create`` takes them, split on the metadata
  the agent's own reader splits on rather than on the key names."""
  from ifed.player import DATA, NULL, OFFSETS

  plain = dict(columns)
  strings: Dict[str, Any] = {}
  for name in _listed(metadata, "string_columns"):
    offsets = plain.pop(name + OFFSETS)
    strings[name] = torch.classes.ifed.StringColumn.from_raw(offsets, plain.pop(name + DATA))
  nulls = {}
  for name in _listed(metadata, "null_columns"):
    mask = plain.pop(name + NULL, None)
    if mask is not None:
      nulls[name] = mask
  return plain, strings, nulls


def _listed(metadata, key) -> List[str]:
  """One of the file's comma-joined column lists."""
  value = metadata.get(key, "")
  return value.split(",") if value else []


def _native(plain, strings, nulls, metadata):
  """The native dataset an agent's source() reads, built in memory instead of from a file."""
  return torch.classes.ifed.Dataset.create(
    plain, strings, nulls, _listed(metadata, "categorical_columns"),
  )


def _check(dataset_class, ds_name, plain, text) -> None:
  """Every field the Dataset declares, present and of the kind source() will read it as."""
  for field in getattr(dataset_class, "schema", []) or []:
    if field.dtype == "string":
      if field.name in text:
        continue
      if field.name in plain:
        raise ValueError(
          f"plan.loss reads {field.name!r} as text, since {dataset_class.__name__} declares it "
          f"String(), and '{ds_name}' carries numbers there. An agent's dataset would fail the "
          f"same read."
        )
    elif field.dtype == "categorical":
      if field.name in text or field.name in plain:
        continue
    else:
      if field.name in plain:
        continue
      if field.name in text:
        raise ValueError(
          f"plan.loss reads {field.name!r} as a tensor, since {dataset_class.__name__} declares "
          f"it a number, and '{ds_name}' carries text there. data.tensors() leaves string "
          f"columns out, so an agent would fail the same lookup: give the field a number, or "
          f"declare it String()."
        )
    raise ValueError(
      f"plan.loss reads {field.name!r}, since {dataset_class.__name__} declares it, and "
      f"'{ds_name}' carries no such column -- it carries {sorted(set(plain) | text)}. Every "
      f"record declares every field the plan reads."
    )
  counts = {name: int(column.size(0)) for name, column in plain.items()}
  if len(set(counts.values())) > 1:
    raise ValueError(
      f"'{ds_name}' does not carry the same number of every column: {counts}. A row that omits "
      f"a field leaves that column short."
    )
