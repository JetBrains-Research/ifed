"""plan.loss: the plan's own loss over rows the driver holds, and the round it has to match."""

from pathlib import Path
from typing import Dict, List

import pytest
import torch
import torch.nn as nn

import ifed
from ifed import Categorical, Dataset, Evaluate, FedAvg, FedSgd, Float, Integer, Loss, String


def _repo_root() -> Path:
  for parent in Path(__file__).resolve().parents:
    if (parent / ".git").exists():
      return parent
  raise RuntimeError("could not locate repo root above " + __file__)


IRIS_PATH = str(_repo_root() / "examples" / "pytorch-builder" / "iris.parquet")
IRIS = ifed.ParquetDataset("Iris", path=IRIS_PATH)


class Iris(Dataset):
  sepal_length = Float(); sepal_width = Float()
  petal_length = Float(); petal_width = Float(); species = Integer()


class Extra(Dataset):
  bonus = Float()


class Wide(Dataset):
  """Iris declared at the width a pandas-written file carries."""

  sepal_length = Float(bits=64); sepal_width = Float(bits=64)
  petal_length = Float(bits=64); petal_width = Float(bits=64); species = Integer()


class Grouped(Dataset):
  value = Float()
  group = Categorical()
  species = Integer()


class Reviews(Dataset):
  text = String()
  label = Integer()


REVIEWS = [
  {"text": "good movie", "label": 1},
  {"text": "awful film", "label": 0},
  {"text": "loved every minute", "label": 1},
  {"text": "hated all of it", "label": 0},
]


def _with_bonus(table):
  """A column iris.parquet does not carry, so a second dataset can be read off the same file."""
  import pyarrow as pa

  return table.append_column("bonus", pa.array([0.5] * table.num_rows, type=pa.float32()))


EXTRA = ifed.ParquetDataset("Extra", path=IRIS_PATH, transform=_with_bonus)


class MyNet(nn.Module):
  def __init__(self):
    super().__init__()
    torch.manual_seed(42)
    self.fc1 = nn.Linear(4, 16)
    self.fc2 = nn.Linear(16, 3)

  def forward(self, x: torch.Tensor) -> torch.Tensor:
    return self.fc2(torch.relu(self.fc1(x)))


class FiveColumn(nn.Module):
  def __init__(self):
    super().__init__()
    torch.manual_seed(42)
    self.fc = nn.Linear(5, 3)

  def forward(self, x: torch.Tensor) -> torch.Tensor:
    return self.fc(x)


class TwoWide(nn.Module):
  def __init__(self):
    super().__init__()
    torch.manual_seed(42)
    self.fc = nn.Linear(2, 3)

  def forward(self, x: torch.Tensor) -> torch.Tensor:
    return self.fc(x)


class Embed(nn.Module):
  def __init__(self, vocab: int, pad: int):
    super().__init__()
    torch.manual_seed(42)
    self.emb = nn.Embedding(vocab, 8, padding_idx=pad)
    self.fc = nn.Linear(8, 2)

  def forward(self, input_ids: torch.Tensor, attention_mask: torch.Tensor) -> torch.Tensor:
    mask = attention_mask.unsqueeze(-1).float()
    pooled = (self.emb(input_ids) * mask).sum(dim=1) / mask.sum(dim=1).clamp_min(1.0)
    return self.fc(pooled)


def iris_source(data: Iris) -> Dict[str, torch.Tensor]:
  out = data.tensors()
  out["x"] = torch.stack([
    out["sepal_length"], out["sepal_width"], out["petal_length"], out["petal_width"],
  ], dim=1)
  return out


def _plan(**kwargs):
  kwargs.setdefault("net", MyNet())
  kwargs.setdefault("source", iris_source)
  kwargs.setdefault("target", "species")
  kwargs.setdefault("loss", Loss.cross_entropy)
  kwargs.setdefault("strategy", FedSgd())
  kwargs.setdefault("batch_size", None)
  kwargs.setdefault("shuffle", False)
  return ifed.build_train(**kwargs)


class TextSource(ifed.Source):
  def __init__(self, tokenizer):
    super().__init__()
    self.tokenizer = tokenizer

  def forward(self, data: Reviews) -> Dict[str, torch.Tensor]:
    input_ids, attention_mask = data.text.tokenize(self.tokenizer)
    return {
      "input_ids": input_ids, "attention_mask": attention_mask, "label": data.label.tensor(),
    }


def _text_plan():
  tokenizer = ifed.Tokenizer.from_file(
    str(_repo_root() / "examples" / "pytorch-text-session" / "tokenizer.json"), 16,
  )
  return _plan(
    net=Embed(tokenizer.vocab_size(), tokenizer.pad_id()), source=TextSource(tokenizer),
    target="label",
  )


def _rows() -> list:
  """The parquet file as hand-written rows, so both dataset shapes carry the same data."""
  import pyarrow.parquet as pq

  table = pq.ParquetFile(IRIS_PATH).read()
  columns = {name: table.column(name).to_pylist() for name in table.column_names}
  count = len(next(iter(columns.values())))
  return [{name: values[index] for name, values in columns.items()} for index in range(count)]


def _grouped_rows() -> list:
  """Iris rows reshaped so one column is declared Categorical()."""
  return [
    {"value": row["sepal_length"], "group": int(row["species"]), "species": int(row["species"])}
    for row in _rows()
  ]


def _round(plan, store):
  with ifed.submit(plan, store, iterations=1) as task:
    task.wait()
    return task.result()


# --- the contract ---

def test_the_number_is_what_those_rows_contribute_to_a_round():
  """Parity holds because local_epochs=1, batch_size=None and shuffle=False make the round one
  full-batch forward at the seed weights, which is exactly what plan.loss runs."""
  plan = _plan()
  seed = plan.init().params
  state = _round(plan, ifed.LocalDatastore(datasets=[IRIS, IRIS]))
  assert plan.loss(seed, IRIS) == pytest.approx(state.metrics.scalars["loss"], rel=1e-6)


def test_the_batch_size_does_not_move_the_number():
  plan = _plan()
  seed = plan.init().params
  assert plan.loss(seed, IRIS, batch_size=3) == pytest.approx(plan.loss(seed, IRIS), rel=1e-6)


def test_the_batch_size_defaults_to_the_plans_own(monkeypatch):
  """A holdout too large to forward whole is batched the way the plan trains, not at a size
  nothing chose -- and being row-weighted, the batching does not move the number."""
  from ifed.builder import local

  batches = []
  forward = local._forward
  monkeypatch.setattr(
    local, "_forward",
    lambda model, data, batch_size, device: (
      batches.append(batch_size) or forward(model, data, batch_size, device)
    ),
  )
  plan = _plan(batch_size=32)
  seed = plan.init().params
  first = plan.loss(seed, IRIS)
  assert plan.loss(seed, IRIS, batch_size=len(_rows())) == pytest.approx(first, rel=1e-6)
  assert batches == [32, len(_rows())]


def test_it_leaves_the_callers_random_stream_where_it_found_it():
  """A plan built with evaluate= draws its holdout by permuting rows inside source(), and no
  holdout is drawn here: a call that costs nothing and sends nothing must not shift a seeded
  stream the caller draws its own noise from."""
  plan = _plan(evaluate=Evaluate(_accuracy, holdout=0.4),
               metrics=ifed.Metrics().register(avg=["acc"]))
  seed = plan.init().params
  torch.manual_seed(0)
  before = torch.get_rng_state().clone()
  plan.loss(seed, IRIS)
  assert torch.equal(before, torch.get_rng_state())


def test_it_leaves_the_net_it_was_built_from_alone():
  net = MyNet()
  plan = _plan(net=net)
  before = {name: value.clone() for name, value in net.state_dict().items()}
  shifted = {name: value + 1.0 for name, value in plan.init().params.items()}
  plan.loss(shifted, IRIS)
  after = net.state_dict()
  assert set(before) == set(after)
  for name, value in before.items():
    assert torch.equal(value, after[name])


def test_two_calls_at_the_same_weights_give_the_same_number():
  plan = _plan()
  seed = plan.init().params
  first = plan.loss(seed, IRIS)
  plan.loss({name: value + 1.0 for name, value in seed.items()}, IRIS)
  assert plan.loss(seed, IRIS) == pytest.approx(first, rel=1e-9)


class StatefulRows(Dataset):
  value = Float()
  target = Float()


@pytest.fixture(params=["cpu", "mps", "cuda"])
def scoring_device(request):
  device = request.param
  if device == "mps" and not torch.backends.mps.is_available():
    pytest.skip("MPS unavailable")
  if device == "cuda" and not torch.cuda.is_available():
    pytest.skip("CUDA unavailable")
  return device


@pytest.mark.parametrize("source_on_device", [False, True])
@pytest.mark.parametrize("batch_size", [None, 2])
def test_scoring_batches_preserve_rows_types_and_isolation(scoring_device, source_on_device, batch_size):
  from ifed.builder.local import _forward

  source_device = scoring_device if source_on_device else "cpu"
  values = torch.arange(20, dtype=torch.float32, device=source_device).reshape(5, 4)[:, ::2]
  row_ids = torch.arange(5, device=source_device)
  mask = row_ids % 2 == 0
  images = torch.arange(30, dtype=torch.float32, device=source_device).reshape(5, 2, 3).transpose(1, 2)
  data = {"x": values, "target": values, "row_id": row_ids, "mask": mask, "image": images}
  original = values.cpu().clone()

  for _ in range(2):
    batches = list(_forward(lambda batch: batch["x"].add_(100), data, batch_size, scoring_device))
    assert [len(output) for output, _ in batches] == ([5] if batch_size is None else [2, 2, 1])
    torch.testing.assert_close(torch.cat([output.cpu() for output, _ in batches]), original + 100)
    torch.testing.assert_close(torch.cat([batch["target"].cpu() for _, batch in batches]), original)
    torch.testing.assert_close(torch.cat([batch["row_id"].cpu() for _, batch in batches]), row_ids.cpu())
    torch.testing.assert_close(torch.cat([batch["mask"].cpu() for _, batch in batches]), mask.cpu())
    torch.testing.assert_close(torch.cat([batch["image"].cpu() for _, batch in batches]), images.cpu())
    for _, batch in batches:
      assert all(column.device.type == scoring_device for column in batch.values())
      assert all(column.is_contiguous() for column in batch.values())
    torch.testing.assert_close(values.cpu(), original)


class InplaceScoringNet(nn.Module):
  def __init__(self):
    super().__init__()
    self.weight = nn.Parameter(torch.ones(()))

  def forward(self, x: torch.Tensor) -> torch.Tensor:
    x.add_(1)
    return x * self.weight


def aliased_scoring_source(data: StatefulRows) -> ifed.Rows:
  values = data.value.tensor()
  return {"x": values.unsqueeze(1), "target": values}


def test_loss_is_stable_when_forward_modifies_an_aliased_input(scoring_device):
  plan = ifed.build_train(net=InplaceScoringNet(), source=aliased_scoring_source, loss=Loss.mse)
  data = StatefulRows.from_columns(value=[1., 2., 3., 4., 5.], target=[0.] * 5)
  params = plan.init_state.params
  for batch_size in [2, 5, 2]:
    assert plan.loss(params, data, batch_size=batch_size, device=scoring_device) == pytest.approx(1.)
  assert data.columns["value"] == [1., 2., 3., 4., 5.]


@pytest.mark.parametrize("input_count,target_count", [(2, 3), (3, 2), (0, 3), (3, 0)])
@pytest.mark.parametrize("target_first", [False, True])
@pytest.mark.parametrize("batch_size", [None, 1])
def test_mismatched_source_rows_fail_before_forward(input_count, target_count, target_first, batch_size):
  class MustNotRun(nn.Linear):
    def forward(self, input: torch.Tensor) -> torch.Tensor:
      raise AssertionError("forward must not run on inconsistent source rows")

  def source(data: StatefulRows) -> ifed.Rows:
    features = data.value.tensor()[:input_count].unsqueeze(1)
    labels = data.target.tensor()[:target_count]
    if target_first:
      return {"target": labels, "input": features}
    return {"input": features, "target": labels}

  plan = ifed.build_train(net=MustNotRun(1, 1), source=source, loss=Loss.mse, batch_size=batch_size)
  data = StatefulRows.from_rows([
    {"value": 1.0, "target": 1.0}, {"value": 2.0, "target": 2.0},
    {"value": 3.0, "target": 1000.0},
  ])
  with pytest.raises(ValueError, match="inconsistent row counts") as error:
    plan.loss(plan.init_state.params, data)
  assert f"input={input_count}" in str(error.value)
  assert f"target={target_count}" in str(error.value)


@pytest.mark.parametrize("count,expected", [(0, 0.0), (2, 2.5)])
@pytest.mark.parametrize("batch_size", [None, 1])
def test_filtering_all_source_columns_together_still_scores(count, expected, batch_size):
  def source(data: StatefulRows) -> ifed.Rows:
    return {"input": data.value.tensor()[:count].unsqueeze(1),
            "target": data.target.tensor()[:count]}

  plan = ifed.build_train(net=nn.Linear(1, 1), source=source, loss=Loss.mse, batch_size=batch_size)
  params = {"weight": torch.zeros(1, 1), "bias": torch.zeros(1)}
  data = StatefulRows.from_rows([
    {"value": 1.0, "target": 1.0}, {"value": 2.0, "target": 2.0},
    {"value": 3.0, "target": 1000.0},
  ])
  assert plan.loss(params, data) == pytest.approx(expected)


def test_source_returning_no_columns_has_a_clear_error():
  def source(data: StatefulRows) -> ifed.Rows:
    return {}

  plan = ifed.build_train(net=nn.Linear(1, 1), source=source, loss=Loss.mse)
  data = StatefulRows.from_rows([{"value": 1.0, "target": 1.0}])
  with pytest.raises(ValueError, match=r"source\(\) is missing 'input'.*Available fields: \[\]"):
    plan.loss(plan.init_state.params, data)


class StatefulSource(ifed.Source):
  history: List[float]

  def __init__(self):
    super().__init__()
    self.calls = 0
    self.offset = torch.zeros(1, device="cpu")
    self.history = []

  def forward(self, data: StatefulRows) -> ifed.Rows:
    self.calls += 1
    self.offset.add_(1.0)
    self.history.append(1.0)
    if self.training:
      raise ValueError("source must run in eval mode")
    if bool((data.value.tensor() < 0).any()):
      raise ValueError("negative input")
    return {
      "input": (data.value.tensor() + self.calls + self.offset + len(self.history)).unsqueeze(1),
      "target": data.target.tensor(),
    }


@pytest.mark.parametrize("device", [
  "cpu", pytest.param("mps", marks=pytest.mark.skipif(
    not torch.backends.mps.is_available(), reason="MPS unavailable",
  )),
])
@pytest.mark.parametrize("failure", [None, "source", "batch"])
def test_each_loss_call_starts_with_fresh_source_state(device, failure):
  source = StatefulSource()
  plan = ifed.build_train(
    net=nn.Linear(1, 1), source=source, target="target", loss=Loss.mse,
  )
  params = {"weight": torch.ones(1, 1), "bias": torch.zeros(1)}
  data = StatefulRows.from_rows([
    {"value": 1.0, "target": 0.0}, {"value": 2.0, "target": 0.0},
  ])
  assert plan.loss(params, data, device=device) == pytest.approx(20.5)
  if failure == "source":
    invalid = StatefulRows.from_rows([{"value": -1.0, "target": 0.0}])
    with pytest.raises(ValueError, match="negative input"):
      plan.loss(params, invalid, device=device)
  elif failure == "batch":
    with pytest.raises(ValueError, match="at least one row"):
      plan.loss(params, data, batch_size=0, device=device)
  else:
    shifted = {"weight": params["weight"] * 2, "bias": params["bias"]}
    assert plan.loss(shifted, data, device=device) == pytest.approx(82.0)
  assert plan.loss(params, data, device=device) == pytest.approx(20.5)
  assert source.calls == 0
  assert torch.equal(source.offset, torch.zeros(1))
  assert source.history == []
  assert source.training


def test_it_adds_nothing_to_the_metrics_accumulator():
  metrics = ifed.Metrics().register(avg=["acc"])
  plan = _plan(metrics=metrics)
  plan.loss(plan.init().params, IRIS)
  assert metrics.collect().scalars == {}
  # its own accumulator, so nothing it did could have landed in the round's
  assert plan.model._ifed_local.model.metrics is not metrics
  assert plan.model._ifed_local.model.metrics.collect().scalars == {}


def test_rows_written_in_the_script_score_the_same_as_the_parquet_file():
  plan = _plan()
  seed = plan.init().params
  rows = ifed.BuiltInDataset("Iris", _rows())
  assert plan.loss(seed, rows) == pytest.approx(plan.loss(seed, IRIS), rel=1e-6)


def test_tensor_columns_score_the_same_as_rows_and_train_locally():
  plan = _plan()
  seed = plan.init().params
  rows = _rows()
  data = Iris.from_columns(**{name: torch.tensor([row[name] for row in rows]) for name in rows[0]})
  originals = {name: value.clone() for name, value in data.columns.items()}
  expected = plan.loss(seed, Iris.from_rows(rows))
  assert plan.loss(seed, data) == pytest.approx(expected, rel=1e-6)
  state = _round(plan, ifed.LocalDatastore(datasets=[data, data]))
  assert state.metrics.scalars["loss"] == pytest.approx(expected, rel=1e-6)
  for name, value in data.columns.items():
    torch.testing.assert_close(value, originals[name])


def test_a_named_forward_reads_its_own_columns():
  class TwoColumn(nn.Module):
    def __init__(self):
      super().__init__()
      torch.manual_seed(42)
      self.fc = nn.Linear(2, 3)

    def forward(self, sepal_length: torch.Tensor, petal_width: torch.Tensor) -> torch.Tensor:
      columns = [sepal_length.reshape([-1, 1]), petal_width.reshape([-1, 1])]
      return self.fc(torch.cat(columns, dim=1))

  plan = _plan(net=TwoColumn())
  seed = plan.init().params
  state = _round(plan, ifed.LocalDatastore(datasets=[IRIS, IRIS]))
  assert plan.loss(seed, IRIS) == pytest.approx(state.metrics.scalars["loss"], rel=1e-6)


def test_it_scores_a_round_that_moved_the_weights():
  plan = _plan()
  state = _round(plan, ifed.LocalDatastore(datasets=[IRIS, IRIS]))
  assert plan.loss(state.params, IRIS) != pytest.approx(plan.loss(plan.init().params, IRIS))


def test_a_source_of_your_own_runs_here_too():
  """The rows go through the plan's own source(), so a filter in it moves the number the same
  way it moves the round's."""
  def source(data: Iris) -> Dict[str, torch.Tensor]:
    return iris_source(data.filter(data.sepal_length.tensor() > 5.0))

  plan = _plan(source=source)
  seed = plan.init().params
  state = _round(plan, ifed.LocalDatastore(datasets=[IRIS, IRIS]))
  assert plan.loss(seed, IRIS) == pytest.approx(state.metrics.scalars["loss"], rel=1e-6)
  assert plan.loss(seed, IRIS) != pytest.approx(_plan().loss(seed, IRIS))


def test_a_source_that_reads_two_datasets_runs_here_too():
  def source(iris: Iris, extra: Extra) -> Dict[str, torch.Tensor]:
    out = iris.tensors()
    out["bonus"] = extra.bonus.tensor()
    out["x"] = torch.stack([out["sepal_length"], out["sepal_width"], out["petal_length"], out["petal_width"], out["bonus"]], dim=1)
    return out

  plan = _plan(net=FiveColumn(), source=source)
  seed = plan.init().params
  state = _round(plan, ifed.LocalDatastore(datasets=[IRIS, EXTRA]))
  assert plan.loss(seed, [IRIS, EXTRA]) == pytest.approx(state.metrics.scalars["loss"], rel=1e-6)


def test_a_tokenized_plan_runs_here_too():
  """source() tokenizes natively, and the native tokenizer runs in this process as it does in
  the agent's."""
  plan = _text_plan()
  seed = plan.init().params
  reviews = ifed.BuiltInDataset("Reviews", REVIEWS)
  state = _round(plan, ifed.LocalDatastore(datasets=[reviews, reviews]))
  assert plan.loss(seed, reviews) == pytest.approx(state.metrics.scalars["loss"], rel=1e-6)


def test_a_categorical_column_reads_here_as_it_does_in_the_agent():
  """The native dataset plan.loss builds puts categoricals in their own bucket, as the file's
  metadata tells the agent's reader to."""
  def source(data: Grouped) -> Dict[str, torch.Tensor]:
    return {
      "x": torch.stack([data.value.tensor(), data.group.tensor().float()], dim=1),
      "species": data.species.tensor(),
    }

  plan = _plan(net=TwoWide(), source=source)
  seed = plan.init().params
  grouped = ifed.BuiltInDataset("Grouped", _grouped_rows())
  state = _round(plan, ifed.LocalDatastore(datasets=[grouped, grouped]))
  assert plan.loss(seed, grouped) == pytest.approx(state.metrics.scalars["loss"], rel=1e-6)


def _accuracy(output: torch.Tensor, target: torch.Tensor) -> Dict[str, float]:
  hits = float((output.argmax(dim=1) == target.long()).sum().item())
  return {"acc": hits / float(target.size(0))}


def test_a_holdout_plan_scores_every_row_and_so_parts_from_the_round():
  """A round with evaluate= trains on a random 1 - holdout share and reports the loss of only
  those rows. This scores them all, and the random row order it draws does not move the mean."""
  plan = _plan(evaluate=Evaluate(_accuracy, holdout=0.4),
               metrics=ifed.Metrics().register(avg=["acc"]))
  seed = plan.init().params
  first = plan.loss(seed, IRIS)
  # a fresh row order per call only reorders the summation, so the mean holds to float noise
  assert plan.loss(seed, IRIS) == pytest.approx(first, rel=1e-6)
  assert first == pytest.approx(_plan().loss(seed, IRIS), rel=1e-6)

  agents = 2
  state = _round(plan, ifed.LocalDatastore(datasets=[IRIS] * agents))
  # n sums over agents: every row each one holds
  assert state.metrics.scalars["n"] == pytest.approx(len(_rows()) * agents)
  assert first != pytest.approx(state.metrics.scalars["loss"], rel=1e-6)


# --- what it refuses ---

def test_a_plan_written_by_hand_is_refused():
  plan = _plan()
  hand = ifed.Plan(
    model=type("ByHand", (), {}), init=plan.init, prepare=plan.prepare,
    aggregate=plan.aggregate, finalize=plan.finalize,
  )
  with pytest.raises(ValueError, match="was written by hand"):
    hand.loss({}, IRIS)


def test_a_hand_written_plan_that_happens_to_annotate_stash_is_not_called_a_collect_plan():
  plan = _plan()
  hand = ifed.Plan(
    model=type("WithStash", (), {"__annotations__": {"stash": Dict[str, torch.Tensor]}}),
    init=plan.init, prepare=plan.prepare, aggregate=plan.aggregate, finalize=plan.finalize,
  )
  with pytest.raises(ValueError) as caught:
    hand.loss({}, IRIS)
  message = str(caught.value)
  assert "was written by hand" in message
  assert "build_collect" not in message


def test_a_dataset_the_plan_does_not_read_is_refused():
  plan = _plan()
  match = r"handed \['Other'\] and this plan's source\(\) reads \['Iris'\]"
  with pytest.raises(ValueError, match=match):
    plan.loss(plan.init().params, ifed.ParquetDataset("Other", path=IRIS_PATH))


def test_a_bare_row_list_is_refused():
  plan = _plan()
  with pytest.raises(TypeError, match="carries no dataset name"):
    plan.loss(plan.init().params, _rows())


def test_a_field_the_plan_reads_and_the_rows_do_not_carry_is_refused():
  plan = _plan()
  rows = [{name: value for name, value in row.items() if name != "petal_width"} for row in _rows()]
  with pytest.raises(ValueError, match="Iris.*row 0.*missing fields.*petal_width"):
    plan.loss(plan.init().params, ifed.BuiltInDataset("Iris", rows))


def test_a_row_that_omits_a_field_is_refused():
  plan = _plan()
  rows = _rows()
  rows[0] = {name: value for name, value in rows[0].items() if name != "petal_width"}
  with pytest.raises(ValueError, match="Iris.*row 0.*missing fields.*petal_width"):
    plan.loss(plan.init().params, ifed.BuiltInDataset("Iris", rows))


def test_a_string_where_a_tensor_column_is_expected_is_refused():
  plan = _plan()
  rows = [{**row, "petal_width": str(row["petal_width"])} for row in _rows()]
  with pytest.raises(TypeError, match="Iris.*petal_width.*expected torch.float32"):
    plan.loss(plan.init().params, ifed.BuiltInDataset("Iris", rows))


def test_a_number_where_a_string_field_is_declared_is_refused():
  plan = _text_plan()
  rows = [{**row, "text": index} for index, row in enumerate(REVIEWS)]
  with pytest.raises(TypeError, match="Reviews.*text.*expected string"):
    plan.loss(plan.init().params, ifed.BuiltInDataset("Reviews", rows))


def test_params_without_a_trained_weight_is_refused():
  plan = _plan()
  seed = dict(plan.init().params)
  seed.pop("fc2.bias")
  with pytest.raises(ValueError, match=r"carries no parameter \['fc2.bias'\]"):
    plan.loss(seed, IRIS)


def test_fedavgs_empty_init_params_is_refused_by_name():
  plan = _plan(strategy=FedAvg())
  with pytest.raises(ValueError, match="FedAvg's init"):
    plan.loss(plan.init().params, IRIS)


def test_a_batch_size_of_zero_is_refused():
  plan = _plan()
  with pytest.raises(ValueError, match="at least one row per batch"):
    plan.loss(plan.init().params, IRIS, batch_size=0)


def test_a_state_carrying_a_weight_this_net_does_not_have_is_refused():
  """Every trainable name present and one more: the net loads fine and the number is right,
  which is exactly why it has to be refused -- the caller is scoring plan A with plan B's
  state and nothing else would say so."""
  plan = _plan()
  seed = {**plan.init().params, "head.weight": torch.zeros(2)}
  with pytest.raises(ValueError, match=r"carries \['head.weight'\]"):
    plan.loss(seed, IRIS)


def test_a_column_wider_than_the_plan_declares_is_refused_with_a_way_out(tmp_path):
  """The holdout file is written by the caller, and pandas and pyarrow both write a float
  column as double, so this is the first thing plan.loss hits on real data."""
  plan = _plan()
  with pytest.raises(ValueError) as caught:
    plan.loss(plan.init().params, ifed.ParquetDataset("Iris", path=_double(tmp_path)))
  assert "Float(bits=64)" in str(caught.value)


def test_both_ways_out_of_a_double_column_score_the_original_file(tmp_path):
  def wide_source(data: Wide) -> Dict[str, torch.Tensor]:
    return {
      "x": torch.stack([
        data.sepal_length.tensor(), data.sepal_width.tensor(),
        data.petal_length.tensor(), data.petal_width.tensor(),
      ], dim=1).float(),
      "species": data.species.tensor(),
    }

  path = _double(tmp_path)
  wide = _plan(source=wide_source)
  narrow = _plan()
  seed = narrow.init().params
  declared = wide.loss(wide.init().params, ifed.ParquetDataset("Wide", path=path))
  cast = narrow.loss(seed, ifed.ParquetDataset("Iris", path=path, transform=_to_float32))
  assert declared == pytest.approx(cast, rel=1e-6)
  assert declared == pytest.approx(narrow.loss(seed, IRIS), rel=1e-6)


_FLOATS = ["sepal_length", "sepal_width", "petal_length", "petal_width"]


def _to_float32(table):
  import pyarrow as pa

  for name in _FLOATS:
    index = table.schema.get_field_index(name)
    table = table.set_column(index, name, table.column(name).cast(pa.float32()))
  return table


def _double(tmp_path) -> str:
  """iris.parquet with its float columns written as double, which is what pandas writes."""
  import pyarrow as pa
  import pyarrow.parquet as pq

  table = pq.ParquetFile(IRIS_PATH).read()
  for name in _FLOATS:
    index = table.schema.get_field_index(name)
    table = table.set_column(index, name, table.column(name).cast(pa.float64()))
  path = str(tmp_path / "double.parquet")
  pq.write_table(table, path)
  return path
