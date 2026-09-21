"""build_evaluate: what a measuring plan assembles, what it refuses, and real compiled rounds."""

from pathlib import Path
from typing import Dict, Final, List

import pytest
import torch
import torch.nn as nn

import ifed
from ifed import (
  Dataset, Evaluate, FedAvg, Float, Flow, Integer, Loss, Metrics, MulticlassMetrics, MetricAgg,
  build_evaluate, multiclass_metrics,
)
from ifed.config import _federated_configs


def _repo_root() -> Path:
  for parent in Path(__file__).resolve().parents:
    if (parent / ".git").exists():
      return parent
  raise RuntimeError("could not locate repo root above " + __file__)


IRIS_PATH = str(_repo_root() / "examples" / "pytorch-builder" / "iris.parquet")
IRIS = ifed.ParquetDataset("Iris", path=IRIS_PATH)
STORE = ifed.LocalDatastore(datasets=[IRIS, IRIS])
ROWS = 300.0  # two agents over the same 150-row file
HITS = 200.0  # the pinned net reads petal_length: setosa and versicolor land, virginica does not


class Iris(Dataset):
  sepal_length = Float(); sepal_width = Float()
  petal_length = Float(); petal_width = Float(); species = Integer()


class MyNet(nn.Module):
  def __init__(self):
    super().__init__()
    torch.manual_seed(42)
    self.fc1 = nn.Linear(4, 16)
    self.fc2 = nn.Linear(16, 3)
    # logits [2.5, petal_length, 0]: setosa and versicolor land, virginica does not
    with torch.no_grad():
      self.fc1.weight.zero_()
      self.fc1.bias.zero_()
      self.fc1.weight[0, 2] = 1.0
      self.fc2.weight.zero_()
      self.fc2.weight[1, 0] = 1.0
      self.fc2.bias.copy_(torch.tensor([2.5, 0.0, 0.0]))

  def forward(self, x: torch.Tensor) -> torch.Tensor:
    return self.fc2(torch.relu(self.fc1(x)))


def source(data: Iris) -> Dict[str, torch.Tensor]:
  out = data.tensors()
  out["x"] = torch.stack([
    out["sepal_length"], out["sepal_width"], out["petal_length"], out["petal_width"],
  ], dim=1)
  return out


def accuracy(output: torch.Tensor, target: torch.Tensor) -> Dict[str, float]:
  hits = float((output.argmax(dim=1) == target.long()).sum().item())
  out: Dict[str, float] = {"acc": hits / float(target.size(0))}
  return out


def _floor(**kwargs):
  kwargs.setdefault("evaluate", accuracy)
  kwargs.setdefault("metrics", Metrics().register(avg=["acc"]))
  return build_evaluate(net=MyNet(), source=source, target="species", **kwargs)


def _run(plan, iterations=1, store=STORE):
  with ifed.submit(plan, store, iterations=iterations) as task:
    task.wait()
    return task.result()


# --- Assembly ---

@pytest.mark.parametrize("run", [ifed.submit, ifed.session])
def test_evaluation_checks_dataset_names_before_compiling(run):
  store = ifed.LocalDatastore(datasets=[ifed.BuiltInDataset("Wrong", [{"value": 1.0}])])
  with pytest.raises(ValueError, match="datastore holding.*Wrong.*source.*Iris"):
    run(_floor(), store)


def test_the_model_class_and_the_plan_are_named_after_the_net():
  plan = _floor()
  assert plan.model.__name__ == "MyNet"
  assert plan.name == "MyNet"


def test_the_folded_flags_are_final_bools_on_the_model_class():
  annotations = _floor().model.__annotations__
  assert annotations["trains"] == Final[bool]


def test_the_trains_flag_is_off_for_a_measuring_round():
  instance = _floor().model()
  assert instance.trains is False


def test_the_other_folded_flags_are_final_bools_too():
  annotations = _floor().model.__annotations__
  assert annotations["eval_data"] == Final[bool]
  assert annotations["from_obj"] == Final[bool]


def test_source_constructs_the_network_input():
  assert not hasattr(_floor().model(), "features")


def test_final_annotations_are_present_on_the_model_class():
  annotations = _floor().model.__annotations__
  assert annotations["target"] == Final[str]
  assert annotations["prefix"] == Final[str]


def test_evaluation_carries_no_training_accumulators_or_local_loss_cache():
  plan = _floor()
  assert not dict(plan.model().named_buffers())
  assert "loss_data" not in plan.model.__annotations__
  assert not hasattr(plan.model, "_ifed_local")


def test_federate_config_registers_an_evaluate_flow():
  cfg = _federated_configs[type(_floor().model())]
  assert isinstance(cfg.flow, Flow.Evaluate)
  assert cfg.batch_size == 1024


def test_batch_size_none_reaches_the_config_as_one_full_batch():
  cfg = _federated_configs[type(_floor(batch_size=None).model())]
  assert cfg.batch_size is None


def test_every_method_the_flow_runs_is_installed():
  model = _floor().model
  for name in ("source", "forward", "loss", "_track", "evaluate", "load", "dump"):
    assert name in vars(model)


def test_the_model_scripts():
  torch.jit.script(_floor().model())


def test_the_strategy_defaults_to_pool():
  assert _floor().prepare.__func__ is MetricAgg.prepare


def test_a_strategy_of_your_own_replaces_pool():
  plan = _floor(strategy=FedAvg())
  assert plan.prepare.__func__ is FedAvg.prepare


def test_default_evaluation_builds_have_independent_strategies():
  first = _floor().prepare.__self__
  second = _floor().prepare.__self__
  assert first is not second
  first.max_skipped = 0.0
  assert second.max_skipped == 0.5


@pytest.mark.parametrize("attribute", ["optimizer", "local_epochs", "seed"])
def test_evaluation_does_not_read_training_strategy_options(attribute):
  def unexpected(self):
    raise AssertionError(f"evaluation read {attribute}")

  strategy = type("MeasuringStrategy", (MetricAgg,), {attribute: property(unexpected)})()
  plan = _floor(strategy=strategy)
  assert plan.prepare.__self__ is strategy


def test_evaluation_cannot_bind_keyword_only_data_positionally():
  def score(output: torch.Tensor, target: torch.Tensor, *, data: ifed.Rows) -> Dict[str, float]:
    return {"acc": float(data["species"].sum())}

  with pytest.raises(ValueError, match="build_evaluate.*evaluate=.*data"):
    _floor(evaluate=score)


class LengthRows(Dataset):
  len = Float()
  target = Float()


def mean_output(output: torch.Tensor, target: torch.Tensor) -> Dict[str, float]:
  return {"mean": float(output.mean().item())}


def test_evaluation_can_read_a_dataset_field_named_len():
  net = nn.Linear(1, 1)
  with torch.no_grad():
    net.weight.fill_(1.0)
    net.bias.zero_()
  plan = build_evaluate(
    net=net, source=LengthRows, target="target", evaluate=mean_output,
    metrics=Metrics().register(avg=["mean"]),
  )
  data = LengthRows.from_rows([{"len": 1.0, "target": 0.0}, {"len": 5.0, "target": 0.0}])
  result = _run(plan, store=ifed.LocalDatastore(datasets=[data]))
  assert result.metrics.scalars["mean"] == pytest.approx(3.0)


def test_init_carries_no_parameters():
  assert _floor().init().params is None


def test_the_metrics_accumulator_is_the_one_that_was_passed():
  accumulator = MulticlassMetrics(3)
  assert _floor(metrics=accumulator).model().metrics is accumulator


# --- what it refuses ---

def test_an_evaluate_wrapper_is_refused_and_points_at_build_train():
  with pytest.raises(TypeError) as caught:
    _floor(evaluate=Evaluate(accuracy))
  message = str(caught.value)
  assert "takes the measuring function itself" in message
  assert "build_train(evaluate=Evaluate(...))" in message


def test_an_evaluate_wrapper_carrying_a_holdout_is_refused_too():
  with pytest.raises(TypeError, match="every row is scored, once"):
    _floor(evaluate=Evaluate(accuracy, holdout=0.3))


def test_evaluate_is_required():
  with pytest.raises(TypeError, match="required keyword-only argument: 'evaluate'"):
    build_evaluate(net=MyNet(), source=source, target="species",
                   metrics=Metrics().register(avg=["acc"]))


def test_a_loss_is_not_taken_because_nothing_would_call_it():
  with pytest.raises(TypeError, match="unexpected keyword argument 'loss'"):
    _floor(loss=Loss.cross_entropy)


def test_the_generated_class_still_declares_the_loss_every_plan_declares():
  model = _floor().model()
  assert callable(model.loss)
  output = torch.zeros((4, 3))
  assert float(model.loss(output, {"species": torch.zeros(4)})) == 0.0


def test_plan_loss_says_a_measuring_plan_carries_none():
  with pytest.raises(ValueError, match="build_evaluate, which takes no loss at all"):
    _floor().loss({}, IRIS)


def test_build_evaluate_takes_no_shuffle():
  with pytest.raises(TypeError, match="unexpected keyword argument 'shuffle'"):
    _floor(shuffle=False)


def test_a_net_that_is_not_an_nn_module_is_refused():
  with pytest.raises(TypeError, match=r"build_evaluate\(net=\.\.\.\) takes an nn.Module"):
    build_evaluate(net="MyNet", source=source, target="species", evaluate=accuracy,
                   metrics=Metrics().register(avg=["acc"]))


def test_an_accumulator_with_nothing_registered_is_refused():
  with pytest.raises(ValueError, match=r"build_evaluate\(evaluate=\.\.\.\) records names"):
    _floor(metrics=Metrics())


@pytest.mark.parametrize("bad", [0, -1, 1.5, True, "32"])
def test_a_batch_size_that_is_not_a_positive_int_is_refused(bad):
  with pytest.raises(TypeError, match=r"build_evaluate\(batch_size=\.\.\.\)"):
    _floor(batch_size=bad)


def test_a_metrics_that_is_not_an_ifed_metrics_is_refused():
  with pytest.raises(TypeError, match=r"build_evaluate\(metrics=\.\.\.\)"):
    _floor(metrics={"acc": "avg"})


class TrainableSource(ifed.Source):
  def __init__(self):
    super().__init__()
    self.w = nn.Parameter(torch.zeros(1))

  def forward(self, data: Iris) -> Dict[str, torch.Tensor]:
    out = data.tensors()
    out["species"] = out["species"] + self.w.sum()
    return out


def test_a_trainable_parameter_on_the_source_is_refused():
  with pytest.raises(ValueError) as caught:
    build_evaluate(net=MyNet(), source=TrainableSource(), target="species",
                   evaluate=accuracy, metrics=Metrics().register(avg=["acc"]))
  message = str(caught.value)
  assert "build_evaluate(source=TrainableSource) holds the trainable parameter 'w'" in message
  assert "takes no gradient and sends no parameters" in message
  assert "baked into model.pt" in message


@pytest.mark.parametrize("absent", ["net.*", "round 2", "carries no parameters either way"])
def test_the_trainable_source_message_does_not_borrow_another_builders_words(absent):
  with pytest.raises(ValueError) as caught:
    build_evaluate(net=MyNet(), source=TrainableSource(), target="species",
                   evaluate=accuracy, metrics=Metrics().register(avg=["acc"]))
  assert absent not in str(caught.value)


def test_a_source_that_is_none_of_the_three_shapes_is_refused():
  with pytest.raises(TypeError, match=r"build_evaluate\(source=\.\.\.\)"):
    build_evaluate(net=MyNet(), source=42, target="species", evaluate=accuracy,
                   metrics=Metrics().register(avg=["acc"]))


# --- a real compiled round ---

@pytest.fixture(scope="module")
def multiclass_state():
  return _run(_floor(metrics=MulticlassMetrics(3).register(avg=["acc"])))


def test_the_round_counts_every_row_the_agents_hold_exactly_once(multiclass_state):
  assert multiclass_state.metrics.scalars["n"] == pytest.approx(ROWS)


def test_the_derived_accuracy_matches_the_rate_evaluate_measured(multiclass_state):
  # correct/n against the row-weighted mean of the same hits: they part company if n over-counts
  derived = multiclass_metrics(multiclass_state.metrics, 3)
  assert derived.scalars["accuracy"] == pytest.approx(multiclass_state.metrics.scalars["acc"])


def test_the_derived_accuracy_is_a_rate(multiclass_state):
  derived = multiclass_metrics(multiclass_state.metrics, 3)
  assert derived.scalars["accuracy"] == pytest.approx(HITS / ROWS)
  assert 0.0 < derived.scalars["accuracy"] <= 1.0


def test_the_round_reports_no_loss(multiclass_state):
  assert "loss" not in multiclass_state.metrics.scalars


def test_the_score_lands_under_the_name_evaluate_returned(multiclass_state):
  assert "acc" in multiclass_state.metrics.scalars
  assert "after_train_acc" not in multiclass_state.metrics.scalars


def test_the_round_hands_back_no_parameters(multiclass_state):
  assert multiclass_state.params is None


def test_a_plain_metrics_reports_the_score_and_nothing_else():
  state = _run(_floor())
  assert set(state.metrics.scalars) == {"acc"}


def test_build_train_over_the_same_rows_still_reports_n_and_loss():
  # the suppression belongs to this flow: a training round keeps both of its own scalars
  plan = ifed.build_train(net=MyNet(), source=source, target="species",
                          loss=Loss.cross_entropy)
  state = _run(plan)
  assert state.metrics.scalars["n"] == pytest.approx(ROWS)
  assert state.metrics.scalars["loss"] > 0.0
