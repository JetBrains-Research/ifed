"""plan.loss: the plan's own loss over rows the driver holds, and the round it has to match."""

from pathlib import Path
from typing import Dict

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


IRIS_PATH = str(_repo_root() / "examples" / "pytorch-script" / "iris.parquet")
IRIS = ifed.ParquetDataset("Iris", path=IRIS_PATH)


class Iris(Dataset):
  sepal_length = Float(); sepal_width = Float()
  petal_length = Float(); petal_width = Float(); species = Integer()


class Extra(Dataset):
  bonus = Float()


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


def _plan(**kwargs):
  kwargs.setdefault("net", MyNet())
  kwargs.setdefault("source", Iris)
  kwargs.setdefault("target", "species")
  kwargs.setdefault("loss", Loss.cross_entropy)
  kwargs.setdefault("strategy", FedSgd())
  kwargs.setdefault("batch_size", None)
  kwargs.setdefault("shuffle", False)
  return ifed.build_train(**kwargs)


def _text_plan():
  tokenizer = ifed.Tokenizer.from_file(
    str(_repo_root() / "examples" / "pytorch-text-classification" / "tokenizer.json"), 16,
  )
  return _plan(
    net=Embed(tokenizer.vocab_size(), tokenizer.pad_id()), source=Reviews,
    features_emb=["text"], target="label", tokenizer=tokenizer,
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
  seed = plan.init(None).params
  state = _round(plan, ifed.LocalDatastore(datasets=[IRIS, IRIS]))
  assert plan.loss(seed, IRIS) == pytest.approx(state.metrics.scalars["loss"], rel=1e-6)


def test_the_batch_size_does_not_move_the_number():
  plan = _plan()
  seed = plan.init(None).params
  assert plan.loss(seed, IRIS, batch_size=3) == pytest.approx(plan.loss(seed, IRIS), rel=1e-6)


def test_it_leaves_the_net_it_was_built_from_alone():
  net = MyNet()
  plan = _plan(net=net)
  before = {name: value.clone() for name, value in net.state_dict().items()}
  shifted = {name: value + 1.0 for name, value in plan.init(None).params.items()}
  plan.loss(shifted, IRIS)
  after = net.state_dict()
  assert set(before) == set(after)
  for name, value in before.items():
    assert torch.equal(value, after[name])


def test_two_calls_at_the_same_weights_give_the_same_number():
  plan = _plan()
  seed = plan.init(None).params
  first = plan.loss(seed, IRIS)
  plan.loss({name: value + 1.0 for name, value in seed.items()}, IRIS)
  assert plan.loss(seed, IRIS) == pytest.approx(first, rel=1e-9)


def test_it_adds_nothing_to_the_metrics_accumulator():
  metrics = ifed.Metrics().register_avg("acc")
  plan = _plan(metrics=metrics)
  plan.loss(plan.init(None).params, IRIS)
  assert metrics.collect().scalars == {}
  # its own accumulator, so nothing it did could have landed in the round's
  assert plan.model._ifed_local.model.metrics is not metrics
  assert plan.model._ifed_local.model.metrics.collect().scalars == {}


def test_rows_written_in_the_script_score_the_same_as_the_parquet_file():
  plan = _plan()
  seed = plan.init(None).params
  rows = ifed.BuiltInDataset("Iris", _rows())
  assert plan.loss(seed, rows) == pytest.approx(plan.loss(seed, IRIS), rel=1e-6)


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
  seed = plan.init(None).params
  state = _round(plan, ifed.LocalDatastore(datasets=[IRIS, IRIS]))
  assert plan.loss(seed, IRIS) == pytest.approx(state.metrics.scalars["loss"], rel=1e-6)


def test_it_scores_a_round_that_moved_the_weights():
  plan = _plan()
  state = _round(plan, ifed.LocalDatastore(datasets=[IRIS, IRIS]))
  assert plan.loss(state.params, IRIS) != pytest.approx(plan.loss(plan.init(None).params, IRIS))


def test_a_source_of_your_own_runs_here_too():
  """The rows go through the plan's own source(), so a filter in it moves the number the same
  way it moves the round's."""
  def source(data: Iris) -> Dict[str, torch.Tensor]:
    return data.filter(data.sepal_length.tensor() > 5.0).tensors()

  plan = _plan(source=source)
  seed = plan.init(None).params
  state = _round(plan, ifed.LocalDatastore(datasets=[IRIS, IRIS]))
  assert plan.loss(seed, IRIS) == pytest.approx(state.metrics.scalars["loss"], rel=1e-6)
  assert plan.loss(seed, IRIS) != pytest.approx(_plan().loss(seed, IRIS))


def test_a_source_that_reads_two_datasets_runs_here_too():
  def source(iris: Iris, extra: Extra) -> Dict[str, torch.Tensor]:
    out = iris.tensors()
    out["bonus"] = extra.bonus.tensor()
    return out

  plan = _plan(net=FiveColumn(), source=source)
  seed = plan.init(None).params
  state = _round(plan, ifed.LocalDatastore(datasets=[IRIS, EXTRA]))
  assert plan.loss(seed, [IRIS, EXTRA]) == pytest.approx(state.metrics.scalars["loss"], rel=1e-6)


def test_a_tokenized_plan_runs_here_too():
  """source() tokenizes natively, and the native tokenizer runs in this process as it does in
  the agent's."""
  plan = _text_plan()
  seed = plan.init(None).params
  reviews = ifed.BuiltInDataset("Reviews", REVIEWS)
  state = _round(plan, ifed.LocalDatastore(datasets=[reviews, reviews]))
  assert plan.loss(seed, reviews) == pytest.approx(state.metrics.scalars["loss"], rel=1e-6)


def test_a_categorical_column_reads_here_as_it_does_in_the_agent():
  """The native dataset plan.loss builds puts categoricals in their own bucket, as the file's
  metadata tells the agent's reader to."""
  def source(data: Grouped) -> Dict[str, torch.Tensor]:
    return {
      "value": data.value.tensor(),
      "group": data.group.tensor().to(torch.float32),
      "species": data.species.tensor(),
    }

  plan = _plan(net=TwoWide(), source=source)
  seed = plan.init(None).params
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
               metrics=ifed.Metrics().register_avg("acc"))
  seed = plan.init(None).params
  first = plan.loss(seed, IRIS)
  # a fresh row order per call only reorders the summation, so the mean holds to float noise
  assert plan.loss(seed, IRIS) == pytest.approx(first, rel=1e-6)
  assert first == pytest.approx(_plan().loss(seed, IRIS), rel=1e-6)

  agents = 2
  state = _round(plan, ifed.LocalDatastore(datasets=[IRIS] * agents))
  # n sums over agents, and each trained on 60% of its rows
  assert state.metrics.scalars["n"] == pytest.approx(len(_rows()) * 0.6 * agents)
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


def test_a_dataset_the_plan_does_not_read_is_refused():
  plan = _plan()
  match = r"handed \['Other'\] and this plan's source\(\) reads \['Iris'\]"
  with pytest.raises(ValueError, match=match):
    plan.loss(plan.init(None).params, ifed.ParquetDataset("Other", path=IRIS_PATH))


def test_a_bare_row_list_is_refused():
  plan = _plan()
  with pytest.raises(TypeError, match="carries no dataset name"):
    plan.loss(plan.init(None).params, _rows())


def test_a_field_the_plan_reads_and_the_rows_do_not_carry_is_refused():
  plan = _plan()
  rows = [{name: value for name, value in row.items() if name != "petal_width"} for row in _rows()]
  with pytest.raises(ValueError, match="carries no such column"):
    plan.loss(plan.init(None).params, ifed.BuiltInDataset("Iris", rows))


def test_a_row_that_omits_a_field_is_refused():
  plan = _plan()
  rows = _rows()
  rows[0] = {name: value for name, value in rows[0].items() if name != "petal_width"}
  with pytest.raises(ValueError, match="does not carry the same number of every column"):
    plan.loss(plan.init(None).params, ifed.BuiltInDataset("Iris", rows))


def test_a_string_where_a_tensor_column_is_expected_is_refused():
  plan = _plan()
  rows = [{**row, "petal_width": str(row["petal_width"])} for row in _rows()]
  with pytest.raises(ValueError, match="carries text there"):
    plan.loss(plan.init(None).params, ifed.BuiltInDataset("Iris", rows))


def test_a_number_where_a_string_field_is_declared_is_refused():
  plan = _text_plan()
  rows = [{**row, "text": index} for index, row in enumerate(REVIEWS)]
  with pytest.raises(ValueError, match="carries numbers there"):
    plan.loss(plan.init(None).params, ifed.BuiltInDataset("Reviews", rows))


def test_params_without_a_trained_weight_is_refused():
  plan = _plan()
  seed = dict(plan.init(None).params)
  seed.pop("fc2.bias")
  with pytest.raises(ValueError, match=r"carries no parameter \['fc2.bias'\]"):
    plan.loss(seed, IRIS)


def test_fedavgs_empty_init_params_is_refused_by_name():
  plan = _plan(strategy=FedAvg())
  with pytest.raises(ValueError, match="FedAvg's init"):
    plan.loss(plan.init(None).params, IRIS)


def test_a_batch_size_of_zero_is_refused():
  plan = _plan()
  with pytest.raises(ValueError, match="at least one row per batch"):
    plan.loss(plan.init(None).params, IRIS, batch_size=0)
