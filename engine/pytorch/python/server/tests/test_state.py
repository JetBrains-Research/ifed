import importlib.util
import os
import sys
from typing import Dict, NamedTuple

import pytest
import torch

from ifed_server.state import (
  _collect_user_named_tuples,
  _is_user_named_tuple,
  _make_wrapper_class,
  _validate_identifier,
)


@pytest.fixture(autouse=True)
def restore_plan_module_state():
  tracked = {
    name: module for name, module in sys.modules.items()
    if name == "plan" or name.startswith("_ifed_test_")
  }
  yield
  for name in list(sys.modules):
    if name == "plan" or name.startswith("_ifed_test_"):
      if name not in tracked:
        sys.modules.pop(name, None)
  for name, module in tracked.items():
    sys.modules[name] = module


# ---------------------------------------------------------------------------
# _validate_identifier
# ---------------------------------------------------------------------------

def test_validate_identifier_simple_name_passes():
  _validate_identifier("MyState")


def test_validate_identifier_underscore_prefix_passes():
  _validate_identifier("_my_state")


def test_validate_identifier_alphanumeric_passes():
  _validate_identifier("State123")


def test_validate_identifier_empty_string_raises():
  with pytest.raises(ValueError):
    _validate_identifier("")


def test_validate_identifier_with_spaces_raises():
  with pytest.raises(ValueError):
    _validate_identifier("my state")


def test_validate_identifier_expression_raises():
  with pytest.raises(ValueError):
    _validate_identifier("1+1")


def test_validate_identifier_leading_digit_raises():
  with pytest.raises(ValueError):
    _validate_identifier("1state")


def test_validate_identifier_dotted_name_raises():
  with pytest.raises(ValueError):
    _validate_identifier("my.state")


def test_validate_identifier_non_string_raises():
  with pytest.raises(ValueError):
    _validate_identifier(None)


# ---------------------------------------------------------------------------
# _is_user_named_tuple
# ---------------------------------------------------------------------------

def _build_module(source: str, tmp_path, filename="plan.py"):
  plan_file = tmp_path / filename
  plan_file.write_text(source)
  mod_name = plan_file.stem
  spec = importlib.util.spec_from_file_location(mod_name, str(plan_file))
  mod = importlib.util.module_from_spec(spec)
  sys.modules[mod_name] = mod
  spec.loader.exec_module(mod)
  return mod


def test_is_user_named_tuple_plan_named_tuple_returns_true(tmp_path):
  mod = _build_module(
    "import torch\nfrom typing import NamedTuple\n"
    "class AgentState(NamedTuple):\n  x: torch.Tensor\n",
    tmp_path,
  )
  assert _is_user_named_tuple(mod.AgentState, str(tmp_path)) is True


def test_is_user_named_tuple_dot_record_qualname_returns_false(tmp_path):
  mod = _build_module(
    "import torch\nfrom typing import NamedTuple\n"
    "class Dataset:\n"
    "  class Record(NamedTuple):\n    x: torch.Tensor\n",
    tmp_path,
  )
  assert _is_user_named_tuple(mod.Dataset.Record, str(tmp_path)) is False


def test_is_user_named_tuple_regular_class_returns_false():
  class Ordinary:
    pass
  assert _is_user_named_tuple(Ordinary) is False


def test_is_user_named_tuple_tuple_itself_returns_false():
  assert _is_user_named_tuple(tuple) is False


def test_is_user_named_tuple_different_dir_returns_false(tmp_path):
  other_dir = tmp_path / "other"
  other_dir.mkdir()
  mod = _build_module(
    "import torch\nfrom typing import NamedTuple\n"
    "class SomeState(NamedTuple):\n  x: torch.Tensor\n",
    other_dir,
  )
  assert _is_user_named_tuple(mod.SomeState, str(tmp_path / "plan_dir")) is False


def test_is_user_named_tuple_non_type_returns_false():
  assert _is_user_named_tuple(42) is False


def test_is_user_named_tuple_plain_tuple_instance_returns_false():
  assert _is_user_named_tuple((1, 2)) is False


# ---------------------------------------------------------------------------
# _collect_user_named_tuples
# ---------------------------------------------------------------------------

def test_collect_user_named_tuples_returns_only_plan_named_tuples(tmp_path):
  mod = _build_module(
    "import torch\nfrom typing import NamedTuple\n"
    "class A(NamedTuple):\n  x: torch.Tensor\n"
    "class B(NamedTuple):\n  y: torch.Tensor\n"
    "not_a_tuple = 'hello'\n",
    tmp_path,
  )
  result = _collect_user_named_tuples(mod, str(tmp_path))
  assert set(result) == {mod.A, mod.B}


def test_collect_user_named_tuples_empty_module_returns_empty(tmp_path):
  mod = _build_module("x = 1\n", tmp_path)
  result = _collect_user_named_tuples(mod, str(tmp_path))
  assert result == []


def test_collect_user_named_tuples_excludes_foreign_dir(tmp_path):
  other_dir = tmp_path / "other"
  other_dir.mkdir()
  plan_dir = tmp_path / "plan_dir"
  plan_dir.mkdir()
  mod = _build_module(
    "from typing import NamedTuple\nclass Foreign(NamedTuple):\n  z: int\n",
    other_dir,
  )
  plan_mod = _build_module("x = 1\n", plan_dir, "plan.py")
  result = _collect_user_named_tuples(plan_mod, str(plan_dir))
  assert result == []


def test_collect_user_named_tuples_no_duplicates_when_attr_aliased(tmp_path):
  mod = _build_module(
    "import torch\nfrom typing import NamedTuple\n"
    "class A(NamedTuple):\n  x: torch.Tensor\n"
    "A_alias = A\n",
    tmp_path,
  )
  result = _collect_user_named_tuples(mod, str(tmp_path))
  assert result.count(mod.A) == 1


def test_collect_user_named_tuples_single_class_returned(tmp_path):
  mod = _build_module(
    "import torch\nfrom typing import NamedTuple\n"
    "class S(NamedTuple):\n  v: torch.Tensor\n",
    tmp_path,
  )
  result = _collect_user_named_tuples(mod, str(tmp_path))
  assert result == [mod.S]


def test_collect_user_named_tuples_topological_dep_before_dependent(tmp_path):
  mod = _build_module(
    "import torch\nfrom typing import NamedTuple\n"
    "class Dep(NamedTuple):\n  w: torch.Tensor\n"
    "class Dependent(NamedTuple):\n  dep: Dep\n",
    tmp_path,
  )
  result = _collect_user_named_tuples(mod, str(tmp_path))
  assert result.index(mod.Dep) < result.index(mod.Dependent)


# ---------------------------------------------------------------------------
# _make_wrapper_class
# ---------------------------------------------------------------------------

def _build_plan_module_from_source(source: str, tmp_path):
  plan_file = tmp_path / "plan.py"
  plan_file.write_text(source)
  mod_name = f"_ifed_test_{hash(str(plan_file)) & 0xFFFFFFFF:08x}"
  spec = importlib.util.spec_from_file_location(mod_name, str(plan_file))
  plan = importlib.util.module_from_spec(spec)
  sys.modules[mod_name] = plan
  spec.loader.exec_module(plan)
  return plan


def test_make_wrapper_class_raises_for_non_named_tuple(tmp_path):
  plan = _build_plan_module_from_source(
    "class NotATuple:\n  pass\n", tmp_path,
  )
  with pytest.raises(ValueError):
    _make_wrapper_class(plan.NotATuple, plan)


def test_make_wrapper_class_returns_instantiable_class(tmp_path):
  plan = _build_plan_module_from_source("""
import torch
from typing import Dict, NamedTuple

class AgentState(NamedTuple):
  params: Dict[str, torch.Tensor]
""", tmp_path)

  wrapper_cls = _make_wrapper_class(plan.AgentState, plan)
  instance = wrapper_cls(plan.AgentState(params={}))
  assert instance is not None



def test_make_wrapper_class_raises_for_invalid_identifier():
  with pytest.raises(ValueError):
    _validate_identifier("bad name!")


# ---------------------------------------------------------------------------
# MetricsBundle state round-trip
# ---------------------------------------------------------------------------

def test_metrics_bundle_state_round_trip_preserves_scalars_and_histograms(tmp_path):
  """_save_state scripts a MetricsBundle-typed field without NameError; _load_state rebuilds the nested bundle."""
  from ifed_server.phases import _save_state, _load_state
  from ifed.metrics import MetricsBundle

  plan = _build_plan_module_from_source("""
import torch
from typing import Dict, List, NamedTuple
from ifed.metrics import MetricsBundle

class ServerState(NamedTuple):
    params: Dict[str, torch.Tensor]
    metrics: MetricsBundle
""", tmp_path)

  scalars = {"after_train_tp": 8.0, "after_train_n": 16.0}
  histograms = {
    "after_train_roc_pos": [0.0, 1.0, 2.0],
    "after_train_roc_neg": [3.0, 0.0, 0.0],
  }
  bundle = MetricsBundle(scalars=scalars, histograms=histograms)
  state = plan.ServerState(params={}, metrics=bundle)

  state_path = str(tmp_path / "server_state.pt")
  _save_state(state, state_path, plan)

  loaded = _load_state(state_path, plan.ServerState)

  assert loaded.metrics.scalars == scalars
  assert loaded.metrics.histograms == histograms


def test_metrics_bundle_round_trip_feeds_aggregate(tmp_path):
  """The loaded nested bundle works in the production aggregate path (attribute access, not positional)."""
  from ifed_server.phases import _save_state, _load_state
  from ifed.metrics import MetricsBundle, aggregate_metrics, classification_metrics

  plan = _build_plan_module_from_source("""
import torch
from typing import Dict, List, NamedTuple
from ifed.metrics import MetricsBundle

class AgentState(NamedTuple):
    params: Dict[str, torch.Tensor]
    metrics: MetricsBundle
""", tmp_path)

  bundle = MetricsBundle(
    scalars={"after_train_tp_sum": 8.0, "after_train_fp_sum": 2.0,
             "after_train_tn_sum": 5.0, "after_train_fn_sum": 1.0, "after_train_n_sum": 16.0},
    histograms={"after_train_roc_pos": [0.0, 1.0, 2.0]},
  )
  state = plan.AgentState(params={}, metrics=bundle)
  state_path = str(tmp_path / "agent_state.pt")
  _save_state(state, state_path, plan)

  loaded = _load_state(state_path, plan.AgentState)
  agg, _ = aggregate_metrics([loaded.metrics, loaded.metrics])
  agg += classification_metrics(agg)
  assert agg.scalars["after_train_tp"] == 16.0
  assert "after_train_recall" in agg.scalars
  assert agg.histograms["after_train_roc_pos"] == [0.0, 2.0, 4.0]


def test_load_state_rejects_oversized_histogram(tmp_path, monkeypatch):
  """A malicious bundle whose histogram exceeds the list-element budget is rejected at load."""
  import ifed_server.phases as phases
  from ifed_server.phases import _save_state, _load_state
  from ifed.metrics import MetricsBundle

  plan = _build_plan_module_from_source("""
import torch
from typing import Dict, List, NamedTuple
from ifed.metrics import MetricsBundle

class AgentState(NamedTuple):
    params: Dict[str, torch.Tensor]
    metrics: MetricsBundle
""", tmp_path)

  monkeypatch.setattr(phases, "MAX_STATE_LIST_ELEMENTS", 8)
  bundle = MetricsBundle(scalars={}, histograms={"after_train_roc_pos": [0.0] * 12})
  state = plan.AgentState(params={}, metrics=bundle)
  state_path = str(tmp_path / "big.pt")
  _save_state(state, state_path, plan)

  with pytest.raises(ValueError, match="list-element budget"):
    _load_state(state_path, plan.AgentState)


def test_load_state_allows_within_budget_histogram(tmp_path, monkeypatch):
  """A bundle within the budget still loads (the cap doesn't reject normal histograms)."""
  import ifed_server.phases as phases
  from ifed_server.phases import _save_state, _load_state
  from ifed.metrics import MetricsBundle

  plan = _build_plan_module_from_source("""
import torch
from typing import Dict, List, NamedTuple
from ifed.metrics import MetricsBundle

class AgentState(NamedTuple):
    params: Dict[str, torch.Tensor]
    metrics: MetricsBundle
""", tmp_path)

  monkeypatch.setattr(phases, "MAX_STATE_LIST_ELEMENTS", 8)
  bundle = MetricsBundle(scalars={}, histograms={"after_train_roc_pos": [1.0, 2.0, 3.0]})
  state = plan.AgentState(params={}, metrics=bundle)
  state_path = str(tmp_path / "ok.pt")
  _save_state(state, state_path, plan)

  loaded = _load_state(state_path, plan.AgentState)
  assert loaded.metrics.histograms["after_train_roc_pos"] == [1.0, 2.0, 3.0]


# ---------------------------------------------------------------------------
# MetricsBundle.avg_weights: agent -> server boundary
# ---------------------------------------------------------------------------

def test_metrics_bundle_avg_weights_round_trips_through_state(tmp_path):
  # a real Metrics.collect() bundle, nested the way plans declare server state, through save+load
  from ifed_server.phases import _save_state, _load_state
  from ifed.config import EvalContext
  from ifed.metrics import Metrics

  plan = _build_plan_module_from_source("""
import torch
from typing import Dict, NamedTuple
from ifed.metrics import MetricsBundle

class ServerState(NamedTuple):
    params: Dict[str, torch.Tensor]
    metrics: MetricsBundle
""", tmp_path)

  m = Metrics()
  m.track_avg("loss", 1.0, EvalContext(4), 6.0)
  m.track_avg("loss", 0.0, EvalContext(4), 4.0)
  bundle = m.collect()
  state = plan.ServerState(params={}, metrics=bundle)

  state_path = str(tmp_path / "server_state.pt")
  _save_state(state, state_path, plan)
  loaded = _load_state(state_path, plan.ServerState)

  assert loaded.metrics.scalars == bundle.scalars
  assert loaded.metrics.histograms == bundle.histograms
  assert loaded.metrics.histogram_edges == bundle.histogram_edges
  assert loaded.metrics.avg_weights == bundle.avg_weights
  assert loaded.metrics.avg_weights["after_train_loss_avg"] == pytest.approx(10.0)


def test_three_field_bundle_from_pre_change_agent_rejected_not_coerced(tmp_path):
  # a pre-change agent ships a 3-field MetricsBundle wire shape; the server must fail loudly
  from ifed_server.phases import _save_state, _load_state

  plan = _build_plan_module_from_source("""
import torch
from typing import Dict, List, NamedTuple, Optional, Tuple
from ifed.metrics import MetricsBundle

class OldAgentState(NamedTuple):
    params: Dict[str, torch.Tensor]
    metrics: Tuple[Dict[str, float], Dict[str, List[float]], Optional[Dict[str, List[float]]]]

class AgentState(NamedTuple):
    params: Dict[str, torch.Tensor]
    metrics: MetricsBundle
""", tmp_path)

  old_metrics = ({"after_train_n_sum": 4.0}, {}, None)
  old_state = plan.OldAgentState(params={}, metrics=old_metrics)
  state_path = str(tmp_path / "agent_state.pt")
  _save_state(old_state, state_path, plan)

  with pytest.raises(ValueError) as exc_info:
    _load_state(state_path, plan.AgentState)
  msg = str(exc_info.value)
  assert "3 elements, expected 4" in msg
  assert "['scalars', 'histograms', 'histogram_edges', 'avg_weights']" in msg
