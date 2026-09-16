"""build_train: real compiled local runs over iris.parquet -- floor, every rung, both strategies."""

import atexit
import os
import shutil
import tempfile
from pathlib import Path
from typing import Dict, List

import pytest
import torch
import torch.nn as nn
import torch.nn.functional as F

import ifed
from ifed import (
  AggrState, AgentState, Dataset, EvalStage, Evaluate, FedAvg, FedSgd, Float,
  Integer, InterState, Loss, Metrics, MulticlassMetrics, ServerState, String,
  aggregate_metrics, weighted_fedavg,
)


def _repo_root() -> Path:
  for parent in Path(__file__).resolve().parents:
    if (parent / ".git").exists():
      return parent
  raise RuntimeError("could not locate repo root above " + __file__)


IRIS_PATH = str(_repo_root() / "examples" / "pytorch-script" / "iris.parquet")
STORE = ifed.LocalDatastore(datasets=[
  ifed.ParquetDataset("Iris", path=IRIS_PATH), ifed.ParquetDataset("Iris", path=IRIS_PATH),
])
ROWS = 300.0  # two agents over the same 150-row file
_EMPTY = ifed.MetricsBundle(scalars={}, histograms={})


class Iris(Dataset):
  sepal_length = Float(); sepal_width = Float()
  petal_length = Float(); petal_width = Float(); species = Integer()


class MyNet(nn.Module):
  def __init__(self):
    super().__init__()
    torch.manual_seed(42)
    self.fc1 = nn.Linear(4, 16)
    self.fc2 = nn.Linear(16, 3)

  def forward(self, x: torch.Tensor) -> torch.Tensor:
    return self.fc2(torch.relu(self.fc1(x)))


class OneLogit(nn.Module):
  def __init__(self):
    super().__init__()
    torch.manual_seed(42)
    self.fc = nn.Linear(4, 1)

  def forward(self, x: torch.Tensor) -> torch.Tensor:
    return self.fc(x)


def source(data: Iris) -> Dict[str, torch.Tensor]:
  return data.tensors()


def _floor(**kwargs):
  kwargs.setdefault("loss", Loss.cross_entropy)
  return ifed.build_train(net=MyNet(), source=source, target="species", **kwargs)


def _run(plan, iterations=2, store=STORE):
  with ifed.submit(plan, store, iterations=iterations) as task:
    task.wait()
    return task.result()


def _total_abs(params) -> float:
  return sum(float(v.abs().sum()) for v in params.values())


# --- the floor ---

@pytest.fixture(scope="module")
def floor_state():
  return _run(_floor(), iterations=2)


def test_floor_trains(floor_state):
  assert floor_state.round == 2
  assert _total_abs(floor_state.params) > 0.0
  assert floor_state.metrics.scalars["loss"] > 0.0


def test_the_floor_reports_exactly_n_and_loss(floor_state):
  assert set(floor_state.metrics.scalars) == {"n", "loss"}
  assert floor_state.metrics.scalars["n"] == pytest.approx(ROWS)


def test_floor_trains_for_four_rounds_from_a_fresh_plan():
  state = _run(_floor(), iterations=4)
  assert state.round == 4
  assert _total_abs(state.params) > 0.0


def test_n_is_a_real_row_count_not_inflated_by_local_epochs():
  state = _run(_floor(strategy=FedAvg(local_epochs=3)), iterations=1)
  assert state.metrics.scalars["n"] == pytest.approx(ROWS)


def test_loss_decreases_across_rounds_with_a_fixed_seed():
  early = _run(_floor(), iterations=1).metrics.scalars["loss"]
  late = _run(_floor(), iterations=8).metrics.scalars["loss"]
  assert late < early


def test_param_keys_round_trip_both_directions(floor_state):
  net = MyNet()
  net.load_state_dict(floor_state.params)
  assert set(floor_state.params) == set(net.state_dict())


# --- loss= of your own ---

def test_a_loss_of_your_own_taking_output_and_target_trains():
  def my_loss(output: torch.Tensor, target: torch.Tensor) -> torch.Tensor:
    return F.cross_entropy(output, target.long())

  state = _run(_floor(loss=my_loss), iterations=2)
  assert state.metrics.scalars["loss"] > 0.0
  assert state.metrics.scalars["n"] == pytest.approx(ROWS)


def test_a_loss_of_your_own_may_read_the_rest_of_the_columns():
  def weighted(output: torch.Tensor, target: torch.Tensor,
               data: Dict[str, torch.Tensor]) -> torch.Tensor:
    per_row = F.cross_entropy(output, target.long(), reduction="none")
    return (per_row * data["petal_width"]).mean()

  state = _run(_floor(loss=weighted), iterations=2)
  assert state.metrics.scalars["loss"] > 0.0


def test_a_loss_of_your_own_may_call_a_shipped_one():
  def doubled(output: torch.Tensor, target: torch.Tensor) -> torch.Tensor:
    return Loss.cross_entropy(output, target) * 2.0

  # one full batch, so the reported loss is read before the doubled gradient moves anything
  plain = _run(_floor(batch_size=None), iterations=1).metrics.scalars["loss"]
  state = _run(_floor(batch_size=None, loss=doubled), iterations=1)
  assert state.metrics.scalars["loss"] == pytest.approx(2.0 * plain, rel=1e-3)


# --- evaluate= ---

def accuracy(output: torch.Tensor, target: torch.Tensor) -> Dict[str, float]:
  hits = float((output.argmax(dim=1) == target.long()).sum().item())
  out: Dict[str, float] = {"acc": hits / float(target.size(0))}
  return out


def _avg(*names: str) -> Metrics:
  return Metrics().register_avg(*names)


def test_a_source_whose_columns_disagree_on_row_count_is_rejected():
  """_permute leaves a short column in source order, so the run must not reach training."""
  def ragged(data: Iris) -> Dict[str, torch.Tensor]:
    out = data.tensors()
    out["species"] = out["species"][:-1]
    return out

  plan = ifed.build_train(net=MyNet(), source=ragged, target="species",
                          loss=Loss.cross_entropy, evaluate=accuracy, metrics=_avg("acc"))
  with pytest.raises(Exception, match="inconsistent row counts"):
    _run(plan, iterations=1)


def test_a_bare_callable_evaluate_reports_its_metric_after_training():
  state = _run(_floor(evaluate=accuracy, metrics=_avg("acc")), iterations=3)
  assert state.metrics.scalars["after_train_acc"] > 0.0


def test_the_holdout_is_kept_out_of_training():
  state = _run(_floor(evaluate=Evaluate(accuracy, holdout=0.4), metrics=_avg("acc")), iterations=1)
  assert state.metrics.scalars["n"] == pytest.approx(ROWS * 0.6)


def test_the_holdout_slice_is_mixed_on_a_label_ordered_file():
  # iris.parquet is sorted by species: without the permutation the tail holdout is one class
  def class_mix(output: torch.Tensor, target: torch.Tensor) -> Dict[str, float]:
    labels = target.long()
    rows = float(labels.size(0))
    out: Dict[str, float] = {
      "c0": float((labels == 0).sum().item()) / rows,
      "c2": float((labels == 2).sum().item()) / rows,
    }
    return out

  state = _run(_floor(evaluate=Evaluate(class_mix, holdout=0.3), metrics=_avg("c0", "c2")),
              iterations=2)
  for key in ("after_train_c0", "after_train_c2"):
    assert 0.0 < state.metrics.scalars[key] < 1.0


def test_an_evaluate_of_your_own_may_read_the_rest_of_the_columns():
  def with_data(output: torch.Tensor, target: torch.Tensor,
                data: Dict[str, torch.Tensor]) -> Dict[str, float]:
    out: Dict[str, float] = {"petal": float(data["petal_width"].mean().item())}
    return out

  state = _run(_floor(evaluate=with_data, metrics=_avg("petal")), iterations=1)
  assert state.metrics.scalars["after_train_petal"] > 0.0


def test_a_registered_score_reduces_the_way_it_was_registered():
  def counts(output: torch.Tensor, target: torch.Tensor) -> Dict[str, float]:
    hits = float((output.argmax(dim=1) == target.long()).sum().item())
    out: Dict[str, float] = {"hits": hits, "best": hits / float(target.size(0))}
    return out

  metrics = ifed.Metrics().register_sum("hits").register_max("best")
  state = _run(_floor(evaluate=counts, metrics=metrics), iterations=1)
  scalars = state.metrics.scalars
  # the holdout is 20% of each agent's 150 rows, and a sum counts both agents' hits
  assert 0.0 < scalars["after_train_hits"] <= ROWS * 0.2
  assert 0.0 < scalars["after_train_best"] <= 1.0


def test_an_evaluate_may_return_a_histogram_in_the_dict():
  def spread(output: torch.Tensor, target: torch.Tensor) -> ifed.Scores:
    labels = target.long()
    bins = [float((labels == c).sum().item()) for c in range(3)]
    hits = float((output.argmax(dim=1) == labels).sum().item())
    out: ifed.Scores = {"acc": hits / float(labels.size(0)), "classes": bins}
    return out

  metrics = Metrics().register_avg("acc").register_histogram("classes", edges=[0.0, 1.0, 2.0, 3.0])
  state = _run(_floor(evaluate=spread, metrics=metrics), iterations=1)
  counts = state.metrics.histograms["after_train_classes"]
  # both agents hold out 20% of their rows, and the bins carry every held-out label
  assert sum(counts) == pytest.approx(ROWS * 0.2)
  assert state.metrics.histogram_edges["after_train_classes"] == [0.0, 1.0, 2.0, 3.0]


def test_evaluate_after_every_epoch_reports_that_stage_instead():
  state = _run(
    _floor(evaluate=Evaluate(accuracy, at=EvalStage.AFTER_EPOCH), metrics=_avg("acc"),
           strategy=FedAvg(local_epochs=2)),
    iterations=2,
  )
  # each epoch reports under its own index
  assert "after_epoch_0_acc" in state.metrics.scalars
  assert "after_epoch_1_acc" in state.metrics.scalars
  assert "after_train_acc" not in state.metrics.scalars


def test_a_metrics_accumulator_reports_its_own_columns_for_free():
  state = _run(_floor(evaluate=accuracy, metrics=MulticlassMetrics(3).register_avg("acc")),
               iterations=3)
  scalars = state.metrics.scalars
  assert scalars["after_train_acc"] > 0.0
  # update() adds its own confusion counts alongside, under the same stage prefix
  held_out = scalars["after_train_n"]
  assert held_out == pytest.approx(ROWS * 0.2)
  assert 0.0 < scalars["after_train_correct"] <= held_out
  assert scalars["after_train_correct"] / held_out == pytest.approx(scalars["after_train_acc"])
  for c in range(3):
    assert f"after_train_tp_{c}" in scalars
  # the framework's own row count is the training split and is not overwritten by update()
  assert scalars["n"] == pytest.approx(ROWS * 0.8)


# --- source= as a Dataset class ---

def test_a_dataset_class_as_source_trains_like_a_written_source():
  state = _run(ifed.build_train(net=MyNet(), source=Iris, loss=Loss.cross_entropy), iterations=2)
  assert state.round == 2
  assert set(state.metrics.scalars) == {"n", "loss"}
  MyNet().load_state_dict(state.params)


def test_a_dataset_class_and_a_written_source_reach_the_same_loss():
  # same seed, same data, same features: the synthesized source has to be the written one
  written = _run(_floor(), iterations=2)
  klass = _run(ifed.build_train(net=MyNet(), source=Iris, loss=Loss.cross_entropy), iterations=2)
  assert klass.metrics.scalars["loss"] == pytest.approx(written.metrics.scalars["loss"])


def test_a_written_source_may_compute_a_feature_the_file_does_not_carry():
  def widened(data: Iris) -> Dict[str, torch.Tensor]:
    out = data.tensors()
    out["ratio"] = out["petal_length"] / out["sepal_length"].clamp_min(1e-6)
    return out

  plan = ifed.build_train(
    net=MyNet(), source=widened, loss=Loss.cross_entropy, target="species",
    features=["ratio", "sepal_width", "petal_width", "petal_length"],
  )
  state = _run(plan, iterations=2)
  assert state.metrics.scalars["loss"] > 0.0


# --- the shipped losses, each scripted on its own ---

def test_mse_trains_through_the_agent():
  state = _run(ifed.build_train(net=OneLogit(), source=source, target="species",
                                loss=Loss.mse), iterations=3)
  assert state.round == 3
  assert state.metrics.scalars["loss"] > 0.0


def test_cross_entropy_on_a_one_logit_head_raises_instead_of_reporting_zero_loss():
  plan = ifed.build_train(net=OneLogit(), source=source, target="species",
                          loss=Loss.cross_entropy)
  with pytest.raises(Exception, match="one column"):
    _run(plan, iterations=1)


@pytest.fixture(scope="module")
def binary_store(tmp_path_factory):
  import pyarrow as pa
  import pyarrow.parquet as pq

  table = pq.read_table(IRIS_PATH)
  labels = [value % 2 for value in table["species"].to_pylist()]
  path = str(tmp_path_factory.mktemp("binary") / "iris_binary.parquet")
  pq.write_table(table.drop(["species"]).append_column("species", pa.array(labels, pa.int64())),
                 path)
  dataset = ifed.ParquetDataset("Iris", path=path)
  return ifed.LocalDatastore(datasets=[dataset, dataset])


def test_bce_on_a_multi_class_target_raises_instead_of_training_the_loss_below_zero():
  # at logit 0 every label gives 0.6931, so the first batch looks normal and then label 2 runs to -inf
  plan = ifed.build_train(net=OneLogit(), source=source, target="species", loss=Loss.bce)
  with pytest.raises(Exception, match="unbounded below"):
    _run(plan, iterations=1)


def test_bce_on_a_real_binary_target_trains_with_a_loss_above_zero(binary_store):
  plan = ifed.build_train(net=OneLogit(), source=source, target="species", loss=Loss.bce)
  state = _run(plan, iterations=6, store=binary_store)
  assert state.round == 6
  assert state.metrics.scalars["loss"] > 0.0


def _binarize(table):
  import pyarrow as pa

  labels = [value % 2 for value in table["species"].to_pylist()]
  return table.drop(["species"]).append_column("species", pa.array(labels, pa.int64()))


def test_a_transform_makes_the_target_binary_without_rewriting_the_file():
  dataset = ifed.ParquetDataset("Iris", path=IRIS_PATH, transform=_binarize)
  plan = ifed.build_train(net=OneLogit(), source=source, target="species", loss=Loss.bce)
  state = _run(plan, iterations=6, store=ifed.LocalDatastore(datasets=[dataset, dataset]))
  assert state.round == 6
  assert state.metrics.scalars["loss"] > 0.0


def test_a_transform_that_drops_rows_trains_on_what_it_left():
  keep = lambda table: table.filter([value != 2 for value in table["species"].to_pylist()])
  dataset = ifed.ParquetDataset("Iris", path=IRIS_PATH, transform=keep)
  plan = ifed.build_train(net=OneLogit(), source=source, target="species", loss=Loss.bce)
  # 50 of the 150 rows carry the class BCE cannot represent, so dropping them is what lets it run.
  state = _run(plan, iterations=1, store=ifed.LocalDatastore(datasets=[dataset, dataset]))
  assert state.metrics.scalars["loss"] > 0.0


def test_a_transform_that_returns_nothing_says_so():
  dataset = ifed.ParquetDataset("Iris", path=IRIS_PATH, transform=lambda table: None)
  with pytest.raises(TypeError, match="returned None"):
    _run(_floor(), iterations=1, store=ifed.LocalDatastore(datasets=[dataset, dataset]))


def test_a_transform_that_returns_the_wrong_type_says_so():
  dataset = ifed.ParquetDataset("Iris", path=IRIS_PATH, transform=lambda table: "a table")
  with pytest.raises(TypeError, match="not a pyarrow.Table"):
    _run(_floor(), iterations=1, store=ifed.LocalDatastore(datasets=[dataset, dataset]))


# --- strategy= ---

def test_fedsgd_with_no_seed_trains_from_the_weights_the_net_baked_in():
  net = MyNet()
  before = _total_abs({name: v.detach() for name, v in net.named_parameters()})
  plan = ifed.build_train(net=net, source=source, target="species",
                          loss=Loss.cross_entropy, strategy=FedSgd(lr=0.5))
  state = _run(plan, iterations=3)
  assert state.round == 3
  assert abs(_total_abs(state.params) - before) > 1e-6


def test_fedsgd_moves_weights_from_the_seed():
  seed = MyNet().state_dict()
  before = _total_abs(seed)
  state = _run(_floor(strategy=FedSgd(dict(seed), lr=0.5)), iterations=3)
  assert state.round == 3
  assert abs(_total_abs(state.params) - before) > 1e-6
  MyNet().load_state_dict(state.params)


def test_a_fedavg_subclass_overriding_aggregate_trains_and_can_export(tmp_path):
  written: List[str] = []

  def write(state, out_dir: str) -> None:
    target = Path(out_dir) / "model.pt"
    torch.save(state.params, target)
    written.append(str(target))

  class Clipped(FedAvg):
    def __init__(self):
      super().__init__()
      self.export = write

    def aggregate(self, agent_states: list[AgentState]) -> AggrState:
      out = super().aggregate(agent_states)
      clipped = {key: value.clamp(-0.5, 0.5) for key, value in out.params.items()}
      return AggrState(params=clipped, metrics=out.metrics)

  plan = _floor(strategy=Clipped())
  with ifed.submit(plan, STORE, iterations=2) as task:
    task.wait()
    state = task.result()
    task.export(str(tmp_path))
  assert state.round == 2
  assert max(float(v.abs().max()) for v in state.params.values()) <= 0.5 + 1e-6
  assert written and Path(written[0]).exists()


def test_a_strategy_overriding_finalize_lands_its_own_round_arithmetic():
  class Shifted(FedAvg):
    def finalize(self, aggr_state: AggrState, inter_state: InterState) -> ServerState:
      return ServerState(params=aggr_state.params, round=inter_state.round + 10,
                         metrics=aggr_state.metrics)

  state = _run(_floor(strategy=Shifted()), iterations=2)
  assert state.round == 20


def test_input_dir_is_where_init_and_the_build_stand(tmp_path):
  (tmp_path / "seed.txt").write_text("42")
  seen = {}

  class Seeded(FedAvg):
    def init(self) -> ServerState:
      seen["dir"] = os.path.realpath(os.getcwd())
      seen["relative"] = Path("seed.txt").read_text()
      return super().init()

  _run(_floor(strategy=Seeded(), input_dir=str(tmp_path)), iterations=1)
  assert seen["dir"] == os.path.realpath(str(tmp_path))
  assert seen["relative"] == "42"


def test_a_strategy_of_your_own_that_is_not_a_fedavg_at_all():
  class Halving:
    def init(self) -> ServerState:
      return ServerState(params=None, round=0, metrics=_EMPTY)

    def prepare(self, server_state: ServerState):
      return (AgentState(params=server_state.params, metrics=_EMPTY),
              InterState(round=server_state.round))

    def aggregate(self, agent_states: list[AgentState]) -> AggrState:
      bundle, _ = aggregate_metrics([state.metrics for state in agent_states])
      merged = weighted_fedavg([state.params for state in agent_states],
                               [1.0] * len(agent_states))
      return AggrState(params={k: v * 0.5 for k, v in merged.items()}, metrics=bundle)

    def finalize(self, aggr_state: AggrState, inter_state: InterState) -> ServerState:
      return ServerState(params=aggr_state.params, round=inter_state.round + 1,
                         metrics=aggr_state.metrics)

  state = _run(_floor(strategy=Halving()), iterations=2)
  assert state.round == 2
  assert _total_abs(state.params) > 0.0


# --- two builds in one process ---

def test_two_plans_built_in_one_process_both_compile_and_run():
  first = _run(_floor(), iterations=1)
  second = _run(_floor(batch_size=8), iterations=1)
  assert first.metrics.scalars["n"] == pytest.approx(ROWS)
  assert second.metrics.scalars["n"] == pytest.approx(ROWS)
  assert first.metrics.scalars["loss"] != second.metrics.scalars["loss"]


# --- tokenizer= ---

TOK_JSON = str(_repo_root() / "examples" / "pytorch-text-classification" / "tokenizer.json")
# a module-level store needs the file before any fixture runs, so the dir outlives no test
_TEXT_DIR = tempfile.mkdtemp(prefix="ifed-builder-text-")
atexit.register(shutil.rmtree, _TEXT_DIR, True)
TEXT_PARQUET = os.path.join(_TEXT_DIR, "reviews.parquet")
TEXT_ROWS = 64.0  # 32 rows per file, two agents
_SAMPLES = [
  ("this movie was great and i loved it", 1),
  ("an absolute masterpiece of cinema", 1),
  ("a terrible boring waste of time", 0),
  ("i hated every minute of this film", 0),
] * 8


def _write_reviews() -> None:
  import pyarrow as pa
  import pyarrow.parquet as pq

  pq.write_table(pa.table({
    "text": pa.array([text for text, _ in _SAMPLES], pa.string()),
    # a second String() field, so features_emb= has something to leave out
    "note": pa.array(["ignore me" for _ in _SAMPLES], pa.string()),
    "label": pa.array([label for _, label in _SAMPLES], pa.int64()),
  }), TEXT_PARQUET)


_write_reviews()
TEXT_STORE = ifed.LocalDatastore(datasets=[
  ifed.ParquetDataset("Reviews", path=TEXT_PARQUET),
  ifed.ParquetDataset("Reviews", path=TEXT_PARQUET),
])
# the same file under the name the two-String() class carries
NOTED_STORE = ifed.LocalDatastore(datasets=[
  ifed.ParquetDataset("Noted", path=TEXT_PARQUET),
  ifed.ParquetDataset("Noted", path=TEXT_PARQUET),
])


class Reviews(Dataset):
  text = String()
  label = Integer()


class TextNet(nn.Module):
  def __init__(self, vocab: int, pad: int):
    super().__init__()
    torch.manual_seed(42)
    self.emb = nn.Embedding(vocab, 16, padding_idx=pad)
    self.fc = nn.Linear(16, 2)

  def forward(self, input_ids: torch.Tensor, attention_mask: torch.Tensor) -> torch.Tensor:
    mask = attention_mask.unsqueeze(-1).float()
    pooled = (self.emb(input_ids) * mask).sum(dim=1) / mask.sum(dim=1).clamp_min(1.0)
    return self.fc(pooled)


def text_source(data: Reviews, tok: ifed.Tokenizer) -> Dict[str, torch.Tensor]:
  input_ids, attention_mask = data.text.tokenize(tok)
  return {
    "input_ids": input_ids, "attention_mask": attention_mask, "label": data.label.tensor(),
  }


def accuracy(output: torch.Tensor, target: torch.Tensor) -> Dict[str, float]:
  hits = float((output.argmax(dim=1) == target.long()).sum())
  out: Dict[str, float] = {"acc": hits / float(target.size(0))}
  return out


def _text_plan(tok=None, **kwargs):
  # 'tok or ...' would ask the native object for a truth value, which it does not answer
  tok = ifed.Tokenizer.from_file(TOK_JSON, max_len=16) if tok is None else tok
  kwargs.setdefault("source", text_source)
  return ifed.build_train(
    net=TextNet(tok.vocab_size(), tok.pad_id()), tokenizer=tok, target="label",
    loss=Loss.cross_entropy, batch_size=8, **kwargs,
  )


@pytest.fixture(scope="module")
def text_state():
  return _run(_text_plan(), iterations=3, store=TEXT_STORE)


def test_a_tokenized_text_plan_trains(text_state):
  assert text_state.round == 3
  assert set(text_state.params) == {"emb.weight", "fc.bias", "fc.weight"}
  assert _total_abs(text_state.params) > 0.0


def test_the_embedding_is_averaged_like_any_other_parameter(text_state):
  fresh = TextNet(text_state.params["emb.weight"].size(0), 0)
  fresh.load_state_dict(text_state.params)
  assert set(text_state.params) == set(fresh.state_dict())


def test_a_tokenized_plan_reports_the_rows_it_read(text_state):
  assert text_state.metrics.scalars["n"] == pytest.approx(TEXT_ROWS)


def test_the_tokenizer_travels_inside_the_model_not_as_a_file():
  # the blob is read at from_file() time, so the agents never look for a tokenizer.json
  copied = os.path.join(_TEXT_DIR, "copy.json")
  shutil.copyfile(TOK_JSON, copied)
  plan = _text_plan(tok=ifed.Tokenizer.from_file(copied, max_len=16))
  os.remove(copied)
  state = _run(plan, iterations=1, store=TEXT_STORE)
  assert state.metrics.scalars["n"] == pytest.approx(TEXT_ROWS)


def test_a_tokenized_plan_evaluates_a_holdout():
  plan = _text_plan(
    evaluate=Evaluate(accuracy, holdout=0.25), metrics=Metrics().register_avg("acc"),
  )
  state = _run(plan, iterations=2, store=TEXT_STORE)
  assert 0.0 <= state.metrics.after_train("acc") <= 1.0
  assert state.metrics.scalars["n"] == pytest.approx(48.0)


def test_max_len_is_the_sequence_length_the_agent_pads_to():
  short = _run(_text_plan(tok=ifed.Tokenizer.from_file(TOK_JSON, max_len=4)),
               iterations=1, store=TEXT_STORE)
  assert short.metrics.scalars["loss"] > 0.0


class PrefixedTextNet(TextNet):
  """Reads the columns the free source() names after the String() field it tokenized."""

  def forward(self, text_input_ids: torch.Tensor,
              text_attention_mask: torch.Tensor) -> torch.Tensor:
    mask = text_attention_mask.unsqueeze(-1).float()
    pooled = (self.emb(text_input_ids) * mask).sum(dim=1) / mask.sum(dim=1).clamp_min(1.0)
    return self.fc(pooled)


def test_a_dataset_class_source_tokenizes_its_string_fields():
  tok = ifed.Tokenizer.from_file(TOK_JSON, max_len=16)
  plan = ifed.build_train(
    net=PrefixedTextNet(tok.vocab_size(), tok.pad_id()), source=Reviews, tokenizer=tok,
    target="label", loss=Loss.cross_entropy, batch_size=8,
  )
  state = _run(plan, iterations=2, store=TEXT_STORE)
  assert state.metrics.overall("n") == TEXT_ROWS
  assert state.metrics.overall("loss") > 0.0
  assert _total_abs(state.params) > 0.0


# --- a net that names its columns ---

class TwoColumnNet(nn.Module):
  def __init__(self):
    super().__init__()
    torch.manual_seed(42)
    self.fc = nn.Linear(2, 3)

  def forward(self, petal_length: torch.Tensor, petal_width: torch.Tensor) -> torch.Tensor:
    columns = [petal_length.reshape([-1, 1]), petal_width.reshape([-1, 1])]
    return self.fc(torch.cat(columns, dim=1))


def test_a_standard_net_finds_the_tokenized_columns_by_suffix():
  tok = ifed.Tokenizer.from_file(TOK_JSON, max_len=16)
  plan = ifed.build_train(
    net=TextNet(tok.vocab_size(), tok.pad_id()), source=Reviews, tokenizer=tok,
    target="label", loss=Loss.cross_entropy, batch_size=8,
  )
  state = _run(plan, iterations=2, store=TEXT_STORE)
  assert state.metrics.overall("n") == TEXT_ROWS
  assert state.metrics.overall("loss") > 0.0
  assert _total_abs(state.params) > 0.0


class FiveColumnNet(nn.Module):
  """Five parameters, so the installed forward is the wrapped multi-line call."""

  def __init__(self):
    super().__init__()
    torch.manual_seed(42)
    self.fc = nn.Linear(5, 3)

  def forward(self, a: torch.Tensor, b: torch.Tensor, c: torch.Tensor, d: torch.Tensor,
              e: torch.Tensor) -> torch.Tensor:
    columns = [a.reshape([-1, 1]), b.reshape([-1, 1]), c.reshape([-1, 1]),
               d.reshape([-1, 1]), e.reshape([-1, 1])]
    return self.fc(torch.cat(columns, dim=1))


def five_source(data: Iris) -> Dict[str, torch.Tensor]:
  cols = data.tensors()
  return {
    "a": cols["sepal_length"], "b": cols["sepal_width"], "c": cols["petal_length"],
    "d": cols["petal_width"], "e": cols["sepal_length"] * 2.0, "species": cols["species"],
  }


def test_a_net_naming_numeric_columns_is_handed_them_apart():
  plan = ifed.build_train(
    net=TwoColumnNet(), source=Iris, target="species", loss=Loss.cross_entropy,
  )
  state = _run(plan, iterations=2)
  assert set(state.params) == {"fc.bias", "fc.weight"}
  assert state.metrics.overall("n") == ROWS
  assert _total_abs(state.params) > 0.0


# --- a net that arrives already traced ---

class OffTheShelfTextNet(nn.Module):
  """The shape a model off the shelf has: **kwargs, an optional mask, tuple output."""

  def __init__(self, vocab: int, pad: int):
    super().__init__()
    torch.manual_seed(42)
    self.emb = nn.Embedding(vocab, 16, padding_idx=pad)
    self.fc = nn.Linear(16, 2)

  def forward(self, input_ids, attention_mask=None, **kwargs):
    hidden = self.emb(input_ids)
    if attention_mask is not None:
      mask = attention_mask.unsqueeze(-1).float()
      hidden = (hidden * mask).sum(dim=1) / mask.sum(dim=1).clamp_min(1.0)
    else:
      hidden = hidden.mean(dim=1)
    return (self.fc(hidden),)


def test_a_traced_off_the_shelf_net_trains_with_no_wrapper():
  tok = ifed.Tokenizer.from_file(TOK_JSON, max_len=16)
  net = OffTheShelfTextNet(tok.vocab_size(), tok.pad_id()).train()
  example = (torch.zeros(2, 16, dtype=torch.long), torch.ones(2, 16, dtype=torch.long))
  plan = ifed.build_train(
    net=torch.jit.trace(net, example), source=Reviews, tokenizer=tok, target="label",
    loss=Loss.cross_entropy, batch_size=8,
  )
  assert plan.model.__name__ == "OffTheShelfTextNet"
  state = _run(plan, iterations=2, store=TEXT_STORE)
  assert state.metrics.overall("n") == TEXT_ROWS
  assert set(state.params) == {"emb.weight", "fc.bias", "fc.weight"}
  assert _total_abs(state.params) > 0.0


def test_five_named_columns_compile_and_train():
  plan = ifed.build_train(
    net=FiveColumnNet(), source=five_source, target="species", loss=Loss.cross_entropy,
  )
  state = _run(plan, iterations=2)
  assert set(state.params) == {"fc.bias", "fc.weight"}
  assert state.metrics.overall("n") == ROWS
  assert _total_abs(state.params) > 0.0


# --- features_emb= ---

class Noted(Dataset):
  text = String()
  note = String()
  label = Integer()


class TextIdsNet(TextNet):
  """Names one field's columns in full, so the other tokenized field cannot be confused."""

  def forward(self, text_input_ids: torch.Tensor,
              text_attention_mask: torch.Tensor) -> torch.Tensor:
    mask = text_attention_mask.unsqueeze(-1).float()
    pooled = (self.emb(text_input_ids) * mask).sum(dim=1) / mask.sum(dim=1).clamp_min(1.0)
    return self.fc(pooled)


def test_features_emb_tokenizes_only_the_field_it_names():
  tok = ifed.Tokenizer.from_file(TOK_JSON, max_len=16)
  plan = ifed.build_train(
    net=TextIdsNet(tok.vocab_size(), tok.pad_id()), source=Noted, tokenizer=tok,
    features_emb=["text"], target="label", loss=Loss.cross_entropy, batch_size=8,
  )
  state = _run(plan, iterations=2, store=NOTED_STORE)
  assert state.metrics.overall("n") == TEXT_ROWS
  assert state.metrics.overall("loss") > 0.0
  assert _total_abs(state.params) > 0.0


def test_a_column_features_emb_left_out_is_not_in_the_rows():
  tok = ifed.Tokenizer.from_file(TOK_JSON, max_len=16)

  class NoteIdsNet(TextIdsNet):
    def forward(self, note_input_ids: torch.Tensor,
                note_attention_mask: torch.Tensor) -> torch.Tensor:
      mask = note_attention_mask.unsqueeze(-1).float()
      pooled = (self.emb(note_input_ids) * mask).sum(dim=1) / mask.sum(dim=1).clamp_min(1.0)
      return self.fc(pooled)

  with pytest.raises(ValueError, match="note_input_ids"):
    ifed.build_train(
      net=NoteIdsNet(tok.vocab_size(), tok.pad_id()), source=Noted, tokenizer=tok,
      features_emb=["text"], target="label", loss=Loss.cross_entropy,
    )


def test_a_dict_features_emb_names_the_columns_a_stock_net_reads():
  """No prefix to match: 'input_ids' is what the column is called, so the net binds exactly."""
  tok = ifed.Tokenizer.from_file(TOK_JSON, max_len=16)
  plan = ifed.build_train(
    net=TextNet(tok.vocab_size(), tok.pad_id()), source=Noted, tokenizer=tok,
    features_emb={"text": ("input_ids", "attention_mask")},
    target="label", loss=Loss.cross_entropy, batch_size=8,
  )
  state = _run(plan, iterations=2, store=NOTED_STORE)
  assert state.metrics.overall("n") == TEXT_ROWS
  assert state.metrics.overall("loss") > 0.0
  assert _total_abs(state.params) > 0.0


def test_both_fields_tokenized_and_one_named_for_the_stock_net():
  """Two tokenized fields would make a plain 'input_ids' ambiguous; the dict names it instead."""
  tok = ifed.Tokenizer.from_file(TOK_JSON, max_len=16)
  plan = ifed.build_train(
    net=TextNet(tok.vocab_size(), tok.pad_id()), source=Noted, tokenizer=tok,
    features_emb={"text": ("input_ids", "attention_mask"),
                  "note": ("note_ids", "note_mask")},
    target="label", loss=Loss.cross_entropy, batch_size=8,
  )
  assert plan.model().emb_ids == ["input_ids", "note_ids"]
  state = _run(plan, iterations=2, store=NOTED_STORE)
  assert state.metrics.overall("n") == TEXT_ROWS
  assert _total_abs(state.params) > 0.0


def test_a_net_that_reads_ids_and_ignores_the_mask_trains():
  """A GPT-style net takes input_ids alone; the mask column exists and nothing reads it."""
  tok = ifed.Tokenizer.from_file(TOK_JSON, max_len=16)

  class IdsOnly(TextNet):
    def forward(self, text_input_ids: torch.Tensor) -> torch.Tensor:
      return self.fc(self.emb(text_input_ids).mean(dim=1))

  plan = ifed.build_train(
    net=IdsOnly(tok.vocab_size(), tok.pad_id()), source=Noted, tokenizer=tok,
    features_emb=["text"], target="label", loss=Loss.cross_entropy, batch_size=8,
  )
  state = _run(plan, iterations=2, store=NOTED_STORE)
  assert state.metrics.overall("n") == TEXT_ROWS
  assert _total_abs(state.params) > 0.0


# --- BuiltInDataset: the rows written in the script, no parquet on disk ---

SCRIPT_ROWS = [{"text": text, "note": "ignore me", "label": label} for text, label in _SAMPLES]
SCRIPT_STORE = ifed.LocalDatastore(datasets=[
  ifed.BuiltInDataset("Reviews", SCRIPT_ROWS), ifed.BuiltInDataset("Reviews", SCRIPT_ROWS),
])


def test_text_rows_written_in_the_script_train_like_a_parquet(text_state):
  state = _run(_text_plan(), iterations=3, store=SCRIPT_STORE)
  assert state.metrics.overall("n") == TEXT_ROWS
  assert set(state.params) == set(text_state.params)
  assert _total_abs(state.params) > 0.0


def test_numeric_rows_written_in_the_script_train():
  rows = [
    {"sepal_length": 5.1 + i * 0.02, "sepal_width": 3.5, "petal_length": 1.4,
     "petal_width": 0.2, "species": i % 3}
    for i in range(60)
  ]
  store = ifed.LocalDatastore(datasets=[
    ifed.BuiltInDataset("Iris", rows), ifed.BuiltInDataset("Iris", rows),
  ])
  state = _run(_floor(), iterations=2, store=store)
  assert state.metrics.overall("n") == 120.0
  assert _total_abs(state.params) > 0.0

class StatefulSource(nn.Module):
  """A source transformation whose prepared configuration belongs on the agent."""
  def __init__(self):
    super().__init__()
    self.register_buffer("offset", torch.tensor(0.0))

  def forward(self, data: Iris) -> Dict[str, torch.Tensor]:
    return {
      "features": torch.stack([
        data.sepal_length.tensor(), data.sepal_width.tensor(),
        data.petal_length.tensor(), data.petal_width.tensor(),
      ], dim=1) + self.offset,
      "species": data.species.tensor(),
    }


def test_stateful_source_module_compiles():
  plan = ifed.build_train(
    net=MyNet(), source=StatefulSource(), target="species", features=["features"],
    loss=Loss.cross_entropy,
  )
  torch.jit.script(plan.model())
