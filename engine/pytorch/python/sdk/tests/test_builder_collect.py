"""build_collect: what a map-reduce plan assembles, what it refuses, and real collected rounds."""

from pathlib import Path
from typing import Dict, List, NamedTuple, Optional, Tuple

import pytest
import torch
import torch.nn as nn

import ifed
from ifed import Dataset, Float, Flow, Integer, build_collect
from ifed.config import _federated_configs


def _repo_root() -> Path:
  for parent in Path(__file__).resolve().parents:
    if (parent / ".git").exists():
      return parent
  raise RuntimeError("could not locate repo root above " + __file__)


IRIS_PATH = str(_repo_root() / "examples" / "pytorch-builder" / "iris.parquet")
IRIS = ifed.ParquetDataset("Iris", path=IRIS_PATH)
STORE = ifed.LocalDatastore(datasets=[IRIS, IRIS])
AGENTS = 2  # two agents over the same 150-row file


class Iris(Dataset):
  sepal_length = Float(); sepal_width = Float()
  petal_length = Float(); petal_width = Float(); species = Integer()


def _column(name: str) -> list:
  import pyarrow.parquet as pq

  return pq.ParquetFile(IRIS_PATH).read().column(name).to_pylist()


def _run(plan, iterations=1, store=STORE):
  with ifed.submit(plan, store, iterations=iterations) as task:
    task.wait()
    return task.result()


# --- the free-function shape, straight off the docstring ---

class Counts(NamedTuple):
  rows: int
  sums: Dict[str, torch.Tensor]


def count(raw: Iris) -> Counts:
  width = raw.get_float("sepal_width").tensor()
  return Counts(rows=raw.len(), sums={"sepal_width": width.sum()})


def total(states: List[Counts]) -> Counts:
  rows = 0
  width = torch.zeros(())
  for state in states:
    rows += state.rows
    width = width + state.sums["sepal_width"]
  return Counts(rows=rows, sums={"sepal_width": width})


def _floor(**kwargs):
  kwargs.setdefault("map", count)
  kwargs.setdefault("reduce", total)
  return build_collect(**kwargs)


# --- the Mapper shape: schema-derived state, one entry per column ---

class ColumnStats(NamedTuple):
  rows: int
  sums: Dict[str, torch.Tensor]
  mins: Dict[str, torch.Tensor]


class PerColumn(ifed.Mapper):
  """The float columns come off the schema in __init__, which a free map cannot iterate."""

  names: List[str]

  def __init__(self):
    super().__init__()
    self.names = [field.name for field in Iris.schema if "float" in field.dtype]

  def forward(self, raw: Iris) -> ColumnStats:
    sums: Dict[str, torch.Tensor] = {}
    mins: Dict[str, torch.Tensor] = {}
    for name in self.names:
      column = raw.get_float(name).tensor()
      sums[name] = column.sum()
      mins[name] = column.min()
    return ColumnStats(rows=raw.len(), sums=sums, mins=mins)


class Summary(NamedTuple):
  rows: int
  means: Dict[str, float]
  lowest: Dict[str, float]


class Summarise(ifed.Reducer):
  def reduce(self, states: List[ColumnStats]) -> Summary:
    rows = 0
    totals: Dict[str, float] = {}
    lowest: Dict[str, float] = {}
    for state in states:
      rows += state.rows
      for name, value in state.sums.items():
        totals[name] = totals.get(name, 0.0) + float(value)
      for name, value in state.mins.items():
        lowest[name] = min(lowest.get(name, float("inf")), float(value))
    return Summary(rows=rows, means={k: v / rows for k, v in totals.items()}, lowest=lowest)


# --- a stats class carrying a bare tensor ---

class Moments(NamedTuple):
  rows: int
  totals: torch.Tensor


class Totals(ifed.Mapper):
  def forward(self, raw: Iris) -> Moments:
    width = raw.get_float("sepal_width").tensor()
    return Moments(rows=raw.len(), totals=torch.stack([width.sum(), width.min()]))


class Spread(NamedTuple):
  rows: int
  mean: float
  lowest: float


def pool_moments(states: List[Moments]) -> Spread:
  rows = sum(state.rows for state in states)
  return Spread(
    rows=rows,
    mean=sum(float(state.totals[0]) for state in states) / rows,
    lowest=min(float(state.totals[1]) for state in states),
  )


class Trainable(ifed.Mapper):
  def __init__(self):
    super().__init__()
    self.w = nn.Parameter(torch.zeros(1))

  def forward(self, raw: Iris) -> Counts:
    return Counts(rows=raw.len(), sums={"w": self.w.sum()})


# --- Assembly ---

@pytest.mark.parametrize("run", [ifed.submit, ifed.session])
def test_collect_checks_dataset_names_before_compiling(run):
  store = ifed.LocalDatastore(datasets=[ifed.BuiltInDataset("Wrong", [{"value": 1.0}])])
  with pytest.raises(ValueError, match="datastore holding.*Wrong.*source.*Iris"):
    run(_floor(), store)


def test_collect_carries_only_its_map_state():
  plan = _floor()
  instance = plan.model()
  assert not dict(instance.named_buffers())
  assert plan.model.__annotations__ == {"stash": Counts}
  assert not hasattr(instance, "metrics")
  assert not hasattr(plan.model, "_ifed_local")


def test_the_stash_is_annotated_with_the_stats_class_and_not_final():
  # source() assigns it, and a TorchScript constant cannot be assigned
  assert _floor().model.__annotations__["stash"] is Counts


def test_the_class_carries_no_forward_no_loss_and_no_evaluate():
  model = _floor().model
  for absent in ("forward", "loss", "evaluate", "_track"):
    assert absent not in vars(model)


def test_the_installed_methods_are_source_load_and_dump():
  model = _floor().model
  for name in ("source", "load", "dump"):
    assert name in vars(model)


def test_the_plan_is_named_after_the_map_function():
  plan = _floor()
  assert plan.model.__name__ == "count"
  assert plan.name == "count"


def test_the_plan_is_named_after_the_mapper_class():
  assert build_collect(map=PerColumn(), reduce=Summarise()).name == "PerColumn"


def test_federate_config_registers_a_collect_flow():
  cfg = _federated_configs[type(_floor().model())]
  assert isinstance(cfg.flow, Flow.Collect)
  assert cfg.batch_size is None


def test_the_round_one_state_is_an_empty_server_state():
  assert _floor().init() == Counts(rows=0, sums={})


@pytest.mark.parametrize("entry", ["init", "init_state"])
def test_default_initial_state_mutations_do_not_affect_later_init_calls(entry):
  plan = _floor()
  first = plan.init() if entry == "init" else plan.init_state
  first.sums["sepal_width"] = torch.tensor(7.0)
  assert plan.init() == Counts(rows=0, sums={})
  assert first.sums["sepal_width"].item() == 7.0


def test_default_initial_state_is_independent_through_nested_containers():
  class Summary(NamedTuple):
    counts: Counts
    batches: List[int]

  def summarize(states: List[Counts]) -> Summary:
    return Summary(counts=total(states), batches=[state.rows for state in states])

  plan = _floor(reduce=summarize)
  first = plan.init()
  first.counts.sums["sepal_width"] = torch.tensor(7.0)
  first.batches.append(3)
  assert plan.init() == Summary(counts=Counts(rows=0, sums={}), batches=[])


def test_a_reducers_own_init_names_the_state_round_one_starts_from():
  class Seeded(ifed.Reducer):
    def init(self) -> Counts:
      return Counts(rows=7, sums={})

    def reduce(self, states: List[Counts]) -> Counts:
      return total(states)

  assert _floor(reduce=Seeded()).init().rows == 7


def test_a_reducer_requiring_a_keyword_argument_is_refused_at_build_time():
  def reduce(states: List[Counts], *, scale: float) -> Counts:
    return total(states)

  with pytest.raises(ValueError, match="build_collect.*reduce=.*scale"):
    _floor(reduce=reduce)


def test_a_reducer_init_requiring_a_keyword_argument_is_refused_at_build_time():
  class Seeded(ifed.Reducer):
    def init(self, *, rows: int) -> Counts:
      return Counts(rows=rows, sums={})

    def reduce(self, states: List[Counts]) -> Counts:
      return total(states)

  with pytest.raises(ValueError, match="the init phase.*rows"):
    _floor(reduce=Seeded())


def test_prepare_sends_an_empty_stats_and_carries_the_server_state_past_the_agents():
  plan = _floor()
  server = Counts(rows=5, sums={})
  agent, inter = plan.prepare(server)
  assert agent == Counts(rows=0, sums={})
  assert inter is server


def test_aggregate_calls_the_reduce_that_was_passed():
  plan = _floor()
  states = [Counts(rows=2, sums={"sepal_width": torch.tensor(4.0)}),
            Counts(rows=3, sums={"sepal_width": torch.tensor(6.0)})]
  assert plan.aggregate(states) == total(states)
  assert plan.agent_schema.state_type is Counts


def test_finalize_hands_back_what_reduce_produced():
  reduced = Counts(rows=3, sums={})
  assert _floor().finalize(reduced, Counts(rows=0, sums={})) is reduced


def test_the_mapper_is_installed_as_a_submodule():
  instance = build_collect(map=PerColumn(), reduce=Summarise()).model()
  assert isinstance(instance.src, PerColumn)


def test_a_free_map_installs_no_source_submodule():
  assert not hasattr(_floor().model(), "src")


# --- the state round one starts from ---

def test_a_bare_tensor_field_on_the_stats_class_starts_empty():
  stash = build_collect(map=Totals(), reduce=pool_moments).model().stash
  assert torch.equal(stash.totals, torch.zeros(0))


def test_a_tensor_field_on_a_nested_stats_class_starts_empty_too():
  class Inner(NamedTuple):
    totals: torch.Tensor

  class Outer(NamedTuple):
    rows: int
    inner: Inner

  class Nested(ifed.Mapper):
    def forward(self, raw: Iris) -> Outer:
      width = raw.get_float("sepal_width").tensor()
      return Outer(rows=raw.len(), inner=Inner(totals=width))

  def to_spread(states: List[Outer]) -> Spread:
    return Spread(rows=0, mean=0.0, lowest=0.0)

  stash = build_collect(map=Nested(), reduce=to_spread).model().stash
  assert torch.equal(stash.inner.totals, torch.zeros(0))


def test_a_bare_tensor_on_the_server_state_is_refused_and_offers_reducer_init():
  class Kept(NamedTuple):
    rows: int
    totals: torch.Tensor

  def keep_tensors(states: List[Moments]) -> Kept:
    return Kept(rows=0, totals=states[0].totals)

  with pytest.raises(ValueError) as caught:
    build_collect(map=Totals(), reduce=keep_tensors)
  message = str(caught.value)
  assert "an empty tensor is a shape" in message
  assert "def init(self) -> Kept" in message


def test_a_stats_field_nothing_can_derive_is_refused_without_offering_reducer_init():
  # init names the server state, so prescribing it for an agent-side field is a dead end
  class OddStats(NamedTuple):
    rows: int
    span: Tuple[int, int]

  class OddMap(ifed.Mapper):
    def forward(self, raw: Iris) -> OddStats:
      return OddStats(rows=raw.len(), span=(0, 1))

  def odd_reduce(states: List[OddStats]) -> Spread:
    return Spread(rows=0, mean=0.0, lowest=0.0)

  with pytest.raises(ValueError) as caught:
    build_collect(map=OddMap(), reduce=odd_reduce)
  message = str(caught.value)
  assert "nothing here can say what an empty one is" in message
  assert "init" not in message


def test_an_optional_field_is_the_way_out_of_a_field_nothing_can_derive():
  class OkStats(NamedTuple):
    rows: int
    span: Optional[Tuple[int, int]]

  class OkMap(ifed.Mapper):
    def forward(self, raw: Iris) -> OkStats:
      return OkStats(rows=raw.len(), span=(0, 1))

  def ok_reduce(states: List[OkStats]) -> Spread:
    return Spread(rows=0, mean=0.0, lowest=0.0)

  assert build_collect(map=OkMap(), reduce=ok_reduce).model().stash.span is None


# --- plan.loss ---

def test_plan_loss_on_a_collect_plan_raises_value_error_not_attribute_error():
  with pytest.raises(ValueError, match="build_collect, which has no loss at all"):
    _floor().loss({}, IRIS)


def test_the_collect_plan_loss_refusal_prescribes_nothing_a_collect_model_lacks():
  with pytest.raises(ValueError) as caught:
    _floor().loss({}, IRIS)
  message = str(caught.value)
  assert "there is nothing here to score" in message
  assert "model.loss(" not in message


def test_the_collect_model_carries_no_local_loss_hook():
  assert not hasattr(_floor().model, "_ifed_loss")


# --- what map= refuses ---

def test_a_trainable_parameter_on_the_map_is_refused():
  with pytest.raises(ValueError) as caught:
    _floor(map=Trainable())
  message = str(caught.value)
  assert "build_collect(map=Trainable) holds the trainable parameter 'w'" in message
  assert "takes no gradient and carries no parameters either way" in message


@pytest.mark.parametrize("absent", ["source=", "net=", "net.*", "round 2"])
def test_the_trainable_map_message_says_nothing_about_source_or_net(absent):
  with pytest.raises(ValueError) as caught:
    _floor(map=Trainable())
  assert absent not in str(caught.value)


def test_the_trainable_map_is_refused_again_when_the_model_is_instantiated():
  frozen = Trainable()
  frozen.requires_grad_(False)
  plan = _floor(map=frozen)
  frozen.requires_grad_(True)
  with pytest.raises(ValueError, match="holds the trainable parameter"):
    plan.model()


def test_a_frozen_parameter_on_the_map_is_allowed():
  frozen = Trainable()
  frozen.requires_grad_(False)
  assert _floor(map=frozen).name == "Trainable"


def test_a_plain_nn_module_map_is_refused_by_name():
  class NotAMapper(nn.Module):
    def forward(self, raw: Iris) -> Counts:
      return Counts(rows=raw.len(), sums={})

  with pytest.raises(TypeError, match=r"class NotAMapper\(ifed.Mapper\)"):
    _floor(map=NotAMapper())


def test_a_mapper_without_a_forward_is_refused():
  class NoForward(ifed.Mapper):
    pass

  with pytest.raises(ValueError, match="the name on the class is forward, not map"):
    _floor(map=NoForward())


def test_a_traced_map_is_refused():
  class Tiny(nn.Module):
    def forward(self, x: torch.Tensor) -> torch.Tensor:
      return x

  with pytest.raises(TypeError, match="scripted or traced"):
    _floor(map=torch.jit.trace(Tiny(), (torch.ones(4),)))


def test_a_map_that_is_neither_a_function_nor_a_mapper_is_refused():
  with pytest.raises(TypeError, match=r"build_collect\(map=\.\.\.\) takes a plain function"):
    _floor(map=42)


def test_a_map_annotating_no_dataset_is_refused():
  def no_dataset(raw: torch.Tensor) -> Counts:
    return Counts(rows=0, sums={})

  with pytest.raises(ValueError, match="annotates none"):
    _floor(map=no_dataset)


def test_a_map_not_returning_a_named_tuple_is_refused():
  def plain_rows(raw: Iris) -> Dict[str, torch.Tensor]:
    return {"width": raw.get_float("sepal_width").tensor()}

  with pytest.raises(ValueError, match="the class it returns is the one the round carries"):
    _floor(map=plain_rows)


def test_a_map_taking_self_is_refused():
  def with_self(self, raw: Iris) -> Counts:
    return Counts(rows=0, sums={})

  with pytest.raises(ValueError, match="takes no self"):
    _floor(map=with_self)


# --- what reduce= refuses ---

def test_a_reduce_that_is_not_a_function_is_refused():
  with pytest.raises(TypeError, match=r"build_collect\(reduce=\.\.\.\) takes a plain function"):
    _floor(reduce="total")


def test_a_reducer_without_a_reduce_is_refused():
  class NoReduce(ifed.Reducer):
    pass

  with pytest.raises(ValueError, match="defines no reduce"):
    _floor(reduce=NoReduce())


def test_a_reduce_whose_parameter_is_not_a_list_is_refused():
  def one_state(states: Counts) -> Counts:
    return states

  with pytest.raises(ValueError, match=r"takes 'List\[Counts\]'"):
    _floor(reduce=one_state)


def test_a_reduce_reading_a_different_class_than_map_returns_is_refused():
  def wrong_class(states: List[ColumnStats]) -> Counts:
    return Counts(rows=0, sums={})

  with pytest.raises(ValueError, match="one class and the server decode another"):
    _floor(reduce=wrong_class)


def test_a_reduce_not_returning_a_named_tuple_is_refused():
  def to_dict(states: List[Counts]) -> Dict[str, float]:
    return {}

  with pytest.raises(ValueError, match="the class it returns is the one the round carries"):
    _floor(reduce=to_dict)


def test_a_reducer_whose_init_is_not_callable_is_refused():
  class BadInit(ifed.Reducer):
    init = 7

    def reduce(self, states: List[Counts]) -> Counts:
      return total(states)

  with pytest.raises(TypeError, match=r"def init\(self\) -> Counts"):
    _floor(reduce=BadInit())


# --- real collected rounds ---

@pytest.fixture(scope="module")
def column_summary():
  return _run(build_collect(map=PerColumn(), reduce=Summarise()))


def test_a_mapper_carrying_schema_state_collects_one_entry_per_float_column(column_summary):
  assert set(column_summary.means) == {
    "sepal_length", "sepal_width", "petal_length", "petal_width",
  }


def test_the_collected_round_counts_every_agents_rows(column_summary):
  assert column_summary.rows == len(_column("sepal_width")) * AGENTS


def test_the_reduced_mean_is_the_mean_of_the_column(column_summary):
  width = _column("sepal_width")
  assert column_summary.means["sepal_width"] == pytest.approx(sum(width) / len(width), rel=1e-5)


def test_the_reduced_minimum_is_the_minimum_of_the_column(column_summary):
  width = _column("sepal_width")
  assert column_summary.lowest["sepal_width"] == pytest.approx(min(width), rel=1e-5)


def test_a_free_function_map_collects_every_agents_rows():
  state = _run(_floor())
  width = _column("sepal_width")
  assert state.rows == len(width) * AGENTS
  assert float(state.sums["sepal_width"]) == pytest.approx(sum(width) * AGENTS, rel=1e-5)


def test_a_bare_tensor_field_travels_from_the_map_to_the_reduce():
  state = _run(build_collect(map=Totals(), reduce=pool_moments))
  width = _column("sepal_width")
  assert state.rows == len(width) * AGENTS
  assert state.mean == pytest.approx(sum(width) / len(width), rel=1e-5)
  assert state.lowest == pytest.approx(min(width), rel=1e-5)
