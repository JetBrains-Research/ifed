"""Builder-written plan.py files through the real plan pipeline: off disk, in a subprocess."""

import json
import os
import shutil
import subprocess
import sys
import tempfile
import textwrap
from pathlib import Path
from typing import Dict, NamedTuple

import pytest
import torch

from ifed_agent_abi import get_library
get_library()

from ifed.compiler.codec import CODEC_NAME
from ifed.phases import load_state
from ifed.states import AgentState


def _repo_root() -> Path:
  for parent in Path(__file__).resolve().parents:
    if (parent / ".git").exists():
      return parent
  raise RuntimeError("could not locate repo root above " + __file__)


IRIS_PATH = str(_repo_root() / "examples" / "pytorch-builder" / "iris.parquet")
IRIS_AGENTS = '[{"Iris": "%s"}, {"Iris": "%s"}]' % (IRIS_PATH, IRIS_PATH)
AGENTS = 2
ROWS = 300  # two agents over the same 150-row file

_MARK = "IFED-STATE "
_TIMEOUT = 60  # the same hang ceiling test_plans.py uses; a compile here measures ~1.7s

# the dtypes FieldJson.toFieldDescriptor() maps; anything else is error("Unsupported dtype")
KOTLIN_DTYPES = frozenset({
  "float16", "bfloat16", "float32", "float64", "int8", "int16", "int32", "int64",
  "uint8", "bool", "categorical", "string",
})


# --- the harness ---

class _Played(NamedTuple):
  payload: dict
  stdout: str
  stderr: str
  build: str
  work: str


def _write(files: dict[str, str], base: str) -> tuple[str, str]:
  task = os.path.join(base, "task")
  os.makedirs(task, exist_ok=True)
  for name, content in files.items():
    with open(os.path.join(task, name), "w") as f:
      f.write(textwrap.dedent(content))
  return task, os.path.join(base, "work")


def _run(files: dict[str, str], main: str, data: str, base: str, iterations: int, progress="auto"):
  task, work = _write(files, base)
  main_path = os.path.join(task, main)
  with open(main_path, "a") as f:
    f.write(
      f"\nif __name__ == '__main__':\n"
      f"  import json\n"
      f"  from ifed.player import play\n"
      f"  _state = play('{task}', agents={data}, iterations={iterations}, work_dir='{work}', progress={progress!r})\n"
      f"  print('{_MARK}' + json.dumps(report(_state)))\n"
    )
  return subprocess.run(
    [sys.executable, main_path], capture_output=True, text=True,
    timeout=_TIMEOUT, env={**os.environ},
  )


def _played(files: dict[str, str], main: str, data: str, base: str,
            iterations: int = 1, progress="auto") -> _Played:
  r = _run(files, main, data, base, iterations, progress=progress)
  assert r.returncode == 0, r.stderr
  work = os.path.join(base, "work")
  return _Played(_payload(r.stdout), r.stdout, r.stderr, os.path.join(work, "build"), work)


def _refused(files: dict[str, str], main: str, data: str, base: str, iterations: int = 1):
  r = _run(files, main, data, base, iterations)
  assert r.returncode != 0, "expected the round to fail\n" + r.stdout
  return r


def _payload(stdout: str) -> dict:
  for line in stdout.splitlines():
    if line.startswith(_MARK):
      return json.loads(line[len(_MARK):])
  raise AssertionError("no " + _MARK + " line in:\n" + stdout)


def _config(played: _Played) -> dict:
  with open(os.path.join(played.build, "agent", "config.json")) as f:
    return json.load(f)


def _column(name: str) -> list:
  import pyarrow.parquet as pq

  return pq.read_table(IRIS_PATH).column(name).to_pylist()


def _kotlin_reads(config: dict) -> None:
  """The slice FederateConfigJson.kt types; the rest reaches the C++ bridge as raw bytes."""
  assert isinstance(config["model_class"], str) and config["model_class"]
  assert isinstance(config["datasets"], dict) and config["datasets"]
  for name, dataset in config["datasets"].items():
    assert isinstance(name, str) and name
    assert isinstance(dataset["fields"], list) and dataset["fields"]
    for field in dataset["fields"]:
      assert isinstance(field["name"], str) and field["name"]
      assert field["type"] in KOTLIN_DTYPES, field
      assert all(isinstance(dim, int) for dim in field.get("shape", []))


class _Sent(NamedTuple):
  """The agents' stats class declared here, to decode what a foreign process wrote."""

  rows: int
  sums: Dict[str, torch.Tensor]
  over: Dict[str, torch.Tensor]


# --- a collecting plan off disk ---

COLLECT_FILES = {
  "columns.py": '''\
    from typing import Dict, Final, List, NamedTuple

    import torch

    import ifed
    from ifed import Dataset, Float, Integer


    class Iris(Dataset):
      sepal_length = Float()
      sepal_width = Float()
      petal_length = Float()
      petal_width = Float()
      species = Integer()


    class ColumnStats(NamedTuple):
      rows: int
      sums: Dict[str, torch.Tensor]
      over: Dict[str, torch.Tensor]


    class Summary(NamedTuple):
      rows: int
      means: Dict[str, float]
      over: Dict[str, float]


    class PerColumn(ifed.Mapper):
      """`limit` is held, never read: a source's tensor state is CPU-only per #321."""

      names: List[str]
      threshold: Final[float]

      def __init__(self):
        super().__init__()
        self.names = [f.name for f in Iris.schema if "float" in f.dtype]
        self.threshold = 3.0
        self.register_buffer("limit", torch.tensor(3.0))

      def forward(self, raw: Iris) -> ColumnStats:
        cols = raw.tensors()
        sums: Dict[str, torch.Tensor] = {}
        over: Dict[str, torch.Tensor] = {}
        for name in self.names:
          column = cols[name]
          sums[name] = column.sum()
          over[name] = (column > self.threshold).sum()
        return ColumnStats(rows=raw.len(), sums=sums, over=over)
  ''',
  "plan.py": '''\
    from typing import Dict, List

    import ifed
    from columns import ColumnStats, PerColumn, Summary


    def summarise(states: List[ColumnStats]) -> Summary:
      rows = 0
      sums: Dict[str, float] = {}
      over: Dict[str, float] = {}
      for state in states:
        rows += state.rows
        for name, value in state.sums.items():
          sums[name] = sums.get(name, 0.0) + float(value)
        for name, value in state.over.items():
          over[name] = over.get(name, 0.0) + float(value)
      divisor = float(max(rows, 1))
      return Summary(
        rows=rows, means={n: total / divisor for n, total in sums.items()}, over=over,
      )


    plan = ifed.build_collect(map=PerColumn(), reduce=summarise)
    Model, init, prepare, aggregate, finalize = (
      plan.model, plan.init, plan.prepare, plan.aggregate, plan.finalize,
    )


    def report(state) -> dict:
      return {"rows": state.rows, "means": state.means, "over": state.over}
  ''',
}


@pytest.fixture(scope="module")
def collected():
  base = tempfile.mkdtemp(prefix="ifed-test-plans-collect-")
  try:
    yield _played(COLLECT_FILES, "plan.py", IRIS_AGENTS, base)
  finally:
    shutil.rmtree(base, ignore_errors=True)


@pytest.fixture(scope="module")
def collect_model(collected):
  return torch.jit.load(os.path.join(collected.build, "agent", "model.pt"))


def test_a_built_collect_plan_compiles_off_disk_into_the_artifacts_a_task_uploads(collected):
  for relative in ("agent/model.pt", "agent/config.json", "init_state.pt"):
    assert os.path.exists(os.path.join(collected.build, *relative.split("/"))), relative


def test_the_wire_codec_is_emitted_for_a_state_class_a_plan_file_owns(collected):
  # ColumnStats lives in columns.py, so the codec's 'import <module> as _plan' names that file
  assert os.path.exists(os.path.join(collected.build, "server", CODEC_NAME))


def test_the_compiled_model_is_named_after_the_mapper_the_plan_built(collected):
  assert _config(collected)["model_class"] == "PerColumn"


def test_the_column_list_the_mapper_read_off_the_schema_is_baked_into_the_model(collect_model):
  assert collect_model.src.names == [
    "sepal_length", "sepal_width", "petal_length", "petal_width",
  ]


def test_the_threshold_the_mapper_registered_is_baked_into_the_model(collect_model):
  buffers = dict(collect_model.named_buffers())
  assert "src.limit" in buffers
  assert float(buffers["src.limit"]) == 3.0


def test_the_agents_measured_exactly_the_columns_the_mapper_baked(collected):
  assert set(collected.payload["means"]) == {
    "sepal_length", "sepal_width", "petal_length", "petal_width",
  }


def test_the_round_read_every_row_every_agent_holds(collected):
  assert collected.payload["rows"] == ROWS


@pytest.mark.parametrize("name", [
  "sepal_length", "sepal_width", "petal_length", "petal_width",
])
def test_each_collected_mean_is_the_columns_own_mean(collected, name):
  column = _column(name)
  assert collected.payload["means"][name] == pytest.approx(sum(column) / len(column), rel=1e-5)


@pytest.mark.parametrize("name", [
  "sepal_length", "sepal_width", "petal_length", "petal_width",
])
def test_each_collected_count_uses_the_threshold_the_mapper_baked(collected, name):
  over = sum(1 for value in _column(name) if value > 3.0)
  assert collected.payload["over"][name] == pytest.approx(float(over * AGENTS))


def test_the_stats_class_the_mapper_returned_is_what_the_agent_sent(collected):
  sent = load_state(os.path.join(collected.work, "agent_result_0.pt"), _Sent)
  assert sent.rows == 150
  assert set(sent.sums) == {"sepal_length", "sepal_width", "petal_length", "petal_width"}
  assert float(sent.sums["sepal_width"]) == pytest.approx(sum(_column("sepal_width")), rel=1e-5)


# --- a measuring plan off disk, over agents that disagree ---

EVALUATE_PLAN = '''\
  from typing import Dict

  import torch
  import torch.nn as nn

  import ifed
  from ifed import Dataset, Float, Integer, Metrics, MetricAgg


  class Held(Dataset):
    feat = Float()
    label = Integer()


  class Tiny(nn.Module):
    def __init__(self):
      super().__init__()
      self.fc = nn.Linear(1, 2)

    def forward(self, x: torch.Tensor) -> torch.Tensor:
      return self.fc(x)


  def source(data: Held) -> Dict[str, torch.Tensor]:
    out = data.tensors()
    out["x"] = out["feat"].unsqueeze(1)
    return out


  def score(output: torch.Tensor, target: torch.Tensor) -> Dict[str, float]:
    seen = float(target.size(0))
    hot = float((target == 1).sum().item())
    out: Dict[str, float] = {"acc": hot / seen}
    # the key set an agent reports follows its own rows, which is what MetricAgg has to settle
    if hot > 0.0:
      out["rare"] = hot
    return out


  plan = ifed.build_evaluate(
    net=Tiny(), source=source, target="label", evaluate=score,
    metrics=Metrics().register(avg=["acc", "rare"]),
    strategy=MetricAgg(__METRIC_AGG__),
  )
  Model, init, prepare, aggregate, finalize = (
    plan.model, plan.init, plan.prepare, plan.aggregate, plan.finalize,
  )


  def report(state) -> dict:
    return {
      "params": state.params, "round": state.round, "scalars": dict(state.metrics.scalars),
    }
'''

# agent 2 holds no row of the rare class, so it reports 'acc' alone and the key sets disagree
EVALUATE_AGENTS = (
  '[{"Held": [{"feat": 1.0, "label": 1}, {"feat": 2.0, "label": 1}]},'
  ' {"Held": [{"feat": 1.0, "label": 1}, {"feat": 2.0, "label": 1}, {"feat": 3.0, "label": 1}]},'
  ' {"Held": [{"feat": 1.0, "label": 0}, {"feat": 2.0, "label": 0}]}]'
)


@pytest.fixture(scope="module")
def measured():
  base = tempfile.mkdtemp(prefix="ifed-test-plans-evaluate-")
  files = {"plan.py": EVALUATE_PLAN.replace("__METRIC_AGG__", "")}
  try:
    yield _played(files, "plan.py", EVALUATE_AGENTS, base)
  finally:
    shutil.rmtree(base, ignore_errors=True)


@pytest.fixture(scope="module")
def over_budget():
  base = tempfile.mkdtemp(prefix="ifed-test-plans-budget-")
  files = {"plan.py": EVALUATE_PLAN.replace("__METRIC_AGG__", "max_skipped_share=0.0")}
  try:
    yield _refused(files, "plan.py", EVALUATE_AGENTS, base)
  finally:
    shutil.rmtree(base, ignore_errors=True)


def test_the_measuring_round_sends_no_parameters_from_the_agent(measured):
  sent = load_state(os.path.join(measured.work, "agent_result_0.pt"), AgentState)
  assert sent.params == {}


def test_the_measuring_round_reports_only_the_scores_evaluate_returned(measured):
  sent = load_state(os.path.join(measured.work, "agent_result_0.pt"), AgentState)
  assert set(sent.metrics.scalars) == {"acc_avg", "rare_avg"}


def test_the_measuring_round_hands_back_no_parameters(measured):
  assert measured.payload["params"] is None


def test_a_round_whose_agents_report_different_metric_keys_still_finishes(measured):
  assert set(measured.payload["scalars"]) == {"acc", "rare"}


def test_the_agent_off_the_majority_metric_keys_is_skipped_with_a_warning(measured):
  assert "MetricAgg skipped 1 of 3 agent results" in measured.stderr
  assert "off the majority metric keys" in measured.stderr


def test_the_pooled_score_leaves_the_skipped_agent_out(measured):
  # the skipped agent scored 0.0 over 2 rows, so it would drag the pooled mean to 0.714
  assert measured.payload["scalars"]["acc"] == pytest.approx(1.0)


def test_the_pooled_score_weighs_the_kept_agents_by_their_rows(measured):
  assert measured.payload["scalars"]["rare"] == pytest.approx((2.0 * 2 + 3.0 * 3) / 5)


def test_a_round_that_skips_more_than_max_skipped_share_fails(over_budget):
  assert "over the max_skipped_share=0.0" in over_budget.stderr


def test_the_round_over_max_skipped_share_fails_after_a_clean_compile(over_budget):
  work = Path(over_budget.args[1]).parents[1] / "work"
  assert len(list(work.glob("agent_result_*.pt"))) == 3
  assert over_budget.stdout == ""
  assert "MetricAgg skipped 1 of 3 agent results" in over_budget.stderr


# --- what the Kotlin reader types ---

def test_the_collect_config_carries_the_collect_flow(collected):
  config = _config(collected)
  assert config["flow"] == {"kind": "collect"}
  assert config["batch_size"] == -1


def test_the_collect_config_is_a_slice_the_kotlin_reader_accepts(collected):
  _kotlin_reads(_config(collected))


def test_the_evaluate_config_carries_the_evaluate_flow(measured):
  config = _config(measured)
  assert config["flow"] == {"kind": "evaluate"}
  assert config["batch_size"] == 1024


def test_the_evaluate_config_declares_no_optimizer_and_no_epochs(measured):
  assert set(_config(measured)["flow"]) == {"kind"}


def test_the_evaluate_config_is_a_slice_the_kotlin_reader_accepts(measured):
  _kotlin_reads(_config(measured))


# --- two iterations of a collecting plan ---

TWICE_PLAN = '''\
  from typing import List, NamedTuple

  import torch

  import ifed
  from ifed import Dataset, Float


  class Points(Dataset):
    x = Float()


  class Chunk(NamedTuple):
    rows: int
    total: torch.Tensor


  class Tally(NamedTuple):
    rows: int
    total: float


  def measure(raw: Points) -> Chunk:
    return Chunk(rows=raw.len(), total=raw.x.tensor().sum())


  def add_up(states: List[Chunk]) -> Tally:
    rows = 0
    total = 0.0
    for state in states:
      rows += state.rows
      total += float(state.total)
    return Tally(rows=rows, total=total)


  plan = ifed.build_collect(map=measure, reduce=add_up)
  Model, init, prepare, aggregate, finalize = (
    plan.model, plan.init, plan.prepare, plan.aggregate, plan.finalize,
  )


  def report(state) -> dict:
    return {"rows": state.rows, "total": state.total}
'''

TWICE_AGENTS = '[{"Points": [{"x": 1.0}, {"x": 2.0}]}, {"Points": [{"x": 4.0}]}]'


@pytest.fixture(scope="module")
def twice():
  base = tempfile.mkdtemp(prefix="ifed-test-plans-twice-")
  try:
    yield _played({"plan.py": TWICE_PLAN}, "plan.py", TWICE_AGENTS, base, iterations=2, progress=True)
  finally:
    shutil.rmtree(base, ignore_errors=True)


def test_a_two_iteration_collect_runs_both_rounds(twice):
  assert "iteration 1/2" in twice.stderr
  assert "iteration 2/2" in twice.stderr
  assert twice.stdout.startswith(_MARK)
  assert len(twice.stdout.splitlines()) == 1


def test_the_second_iteration_counts_one_rounds_rows_not_two(twice):
  assert twice.payload["rows"] == 3


def test_the_second_iteration_sums_one_rounds_values_not_two(twice):
  assert twice.payload["total"] == pytest.approx(7.0)
