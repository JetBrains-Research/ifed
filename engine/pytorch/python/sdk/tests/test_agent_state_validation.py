import pickle
import re
from typing import Dict, List, NamedTuple, Optional, Tuple

import pytest
import torch

from ifed import _adapters
from ifed._adapters import Aggregate, _load_agent_state, _load_state
from ifed._wire import CPKL_MAGIC, IFED_MAGIC, as_plain_tuples, save_python_state, write_blob
from ifed.compiler.codec import save_state
from ifed.states import AgentState


def _write_state(tmp_path, value, encoding="ifed"):
  path = tmp_path / "agent.state"
  if encoding == "archive":
    save_state(value, str(path))
  elif encoding == "cpkl":
    save_python_state(value, str(path))
  else:
    write_blob(str(path), IFED_MAGIC, torch._C._pickle_save(as_plain_tuples(value)))
  return {
    "agent_state_paths": [str(path)],
    "aggr_state_path": str(tmp_path / "aggregate.state"),
  }


def _adapter(state_type):
  received = []

  def aggregate(states):
    received.extend(states)
    return len(states)

  aggregate.__annotations__ = {"states": List[state_type]}
  return Aggregate(aggregate), received


@pytest.mark.parametrize("value,kind", [
  pytest.param("abc", "str", id="string"),
  pytest.param(True, "bool", id="boolean"),
  pytest.param(torch.tensor(1.0), "Tensor", id="scalar-tensor"),
  pytest.param(torch.tensor([1.0, 2.0]), "Tensor", id="vector-tensor"),
])
def test_invalid_metric_never_reaches_aggregate(tmp_path, value, kind):
  paths = _write_state(tmp_path, (None, ({"n_sum": value}, {"h": [1.0]}, None, None)))
  adapter, received = _adapter(AgentState)

  message = f"AgentState.metrics.scalars['n_sum']: expected float, got {kind}"
  with pytest.raises(ValueError, match=re.escape(message)) as error:
    adapter.run(str(tmp_path), paths)

  assert paths["agent_state_paths"][0] in str(error.value)
  assert received == []
  assert not (tmp_path / "aggregate.state").exists()


@pytest.mark.parametrize("params,metrics,message", [
  (None, ({1: 1.0}, {"h": [1.0]}, None, None),
   "AgentState.metrics.scalars.<key>: expected str, got int"),
  (None, ({"n_sum": 1.0}, {"h": ["bad"]}, None, None),
   "AgentState.metrics.histograms['h'][0]: expected float, got str"),
  (None, ({"n_sum": 1.0}, {"h": (1.0,)}, None, None),
   "AgentState.metrics.histograms['h']: expected list, got tuple"),
  (None, ({"n_sum": 1.0}, {"h": [1.0]}, None, {"loss_avg": True}),
   "AgentState.metrics.avg_weights['loss_avg']: expected float, got bool"),
  ({"weight": 1.0}, ({"n_sum": 1.0}, {"h": [1.0]}, None, None),
   "AgentState.params['weight']: expected Tensor, got float"),
  (None, "bad", "AgentState.metrics: expected MetricsBundle, got str"),
])
def test_invalid_nested_fields_never_reach_aggregate(tmp_path, params, metrics, message):
  paths = _write_state(tmp_path, (params, metrics))
  adapter, received = _adapter(AgentState)

  with pytest.raises(ValueError, match=re.escape(message)):
    adapter.run(str(tmp_path), paths)
  assert received == []


def test_integer_metrics_are_normalized_to_floats(tmp_path):
  paths = _write_state(tmp_path, (
    {"weight": torch.ones(2)},
    ({"n_sum": 2}, {"h": [1, 2]}, {"h": [0, 1, 2]}, {"loss_avg": 2}),
  ))
  adapter, received = _adapter(AgentState)
  adapter.run(str(tmp_path), paths)

  state, = received
  assert isinstance(state, AgentState)
  assert type(state.metrics.scalars["n_sum"]) is float
  assert state.metrics.scalars["n_sum"] == 2.0
  assert all(type(v) is float for v in state.metrics.histograms["h"])
  assert all(type(v) is float for v in state.metrics.histogram_edges["h"])
  assert type(state.metrics.avg_weights["loss_avg"]) is float
  assert torch.equal(state.params["weight"], torch.ones(2))
  assert _load_state(paths["aggr_state_path"]) == 1


class Record(NamedTuple):
  count: int
  enabled: bool
  label: str
  score: float


class WrongRecord(NamedTuple):
  count: int
  enabled: bool
  label: str
  score: str


def test_native_state_is_validated(tmp_path):
  paths = _write_state(tmp_path, WrongRecord(1, True, "sample", "bad"))
  adapter, received = _adapter(Record)

  with pytest.raises(ValueError, match="Record.score: expected float, got str"):
    adapter.run(str(tmp_path), paths)
  assert received == []


def test_valid_native_state_loads(tmp_path):
  record = Record(1, True, "sample", 2.0)
  paths = _write_state(tmp_path, record)
  adapter, received = _adapter(Record)
  adapter.run(str(tmp_path), paths)
  assert received == [record]
  assert isinstance(received[0], Record)


@pytest.mark.parametrize("encoding", ["ifed", "cpkl", "archive"])
def test_plan_owned_state_still_loads_from_every_format(tmp_path, encoding):
  record = Record(1, True, "sample", 2.0)
  paths = _write_state(tmp_path, record, encoding)
  assert _load_state(paths["agent_state_paths"][0], Record) == record


@pytest.mark.parametrize("encoding", ["cpkl", "archive"])
def test_executable_formats_are_rejected_before_decoding(tmp_path, monkeypatch, encoding):
  import cloudpickle

  paths = _write_state(tmp_path, Record(1, True, "sample", 2.0), encoding)
  adapter, received = _adapter(Record)

  def unexpected_decode(*args, **kwargs):
    pytest.fail("Agent contributions must not use executable decoders")

  monkeypatch.setattr(_adapters, "jit_load", unexpected_decode)
  monkeypatch.setattr(cloudpickle, "loads", unexpected_decode)
  with pytest.raises(ValueError, match="expected IFED format") as error:
    adapter.run(str(tmp_path), paths)
  assert paths["agent_state_paths"][0] in str(error.value)
  assert received == []
  assert not (tmp_path / "aggregate.state").exists()


class PrintDuringDecode:
  def __reduce__(self):
    return print, ("Agent pickle hook executed",)


@pytest.mark.parametrize("magic", [CPKL_MAGIC, IFED_MAGIC])
def test_python_pickle_hook_is_never_executed(tmp_path, capsys, magic):
  path = str(tmp_path / "agent.state")
  write_blob(path, magic, pickle.dumps(PrintDuringDecode()))
  with pytest.raises((ValueError, RuntimeError)):
    _load_agent_state(path, Record)
  assert capsys.readouterr().out == ""


@pytest.mark.parametrize("content,message", [
  (b"", "expected IFED format"),
  (b"IFE", "expected IFED format"),
  (b"nope1234", "expected IFED format"),
  (IFED_MAGIC, "shorter than the 8-byte header"),
  (IFED_MAGIC + b"\x00\x00\x00", "shorter than the 8-byte header"),
])
def test_invalid_headers_are_rejected_before_native_decoding(tmp_path, monkeypatch, content, message):
  path = tmp_path / "agent.state"
  path.write_bytes(content)

  def unexpected_decode(*args):
    pytest.fail("Invalid headers must be rejected before decoding")

  monkeypatch.setattr(torch._C, "_pickle_load_obj", unexpected_decode)
  with pytest.raises(ValueError, match=message):
    _load_agent_state(str(path), Record)


@pytest.mark.parametrize("loader", [_load_agent_state, _load_state])
def test_state_size_limit_is_checked_before_decoding(tmp_path, monkeypatch, loader):
  paths = _write_state(tmp_path, Record(1, True, "sample", 2.0))
  monkeypatch.setattr(_adapters, "MAX_STATE_FILE_BYTES", 8)

  def unexpected_decode(*args):
    pytest.fail("Oversized state must be rejected before decoding")

  monkeypatch.setattr(torch._C, "_pickle_load_obj", unexpected_decode)
  with pytest.raises(ValueError, match="state file too large"):
    loader(paths["agent_state_paths"][0], Record)


class Collected(NamedTuple):
  records: List[Record]
  keyed: Dict[str, Record]
  span: Tuple[int, float]
  counts: Tuple[int, ...]
  optional: Optional[Record]
  nullable: Record | None


@pytest.mark.parametrize("present", [False, True])
def test_nested_collect_state_is_reconstructed_and_validated(tmp_path, present):
  record = Record(3, True, "sample", 2)
  optional = record if present else None
  raw = Collected([record], {"first": record}, (1, 2), (3, 4), optional, optional)
  paths = _write_state(tmp_path, raw)
  adapter, received = _adapter(Collected)
  adapter.run(str(tmp_path), paths)

  state, = received
  assert isinstance(state, Collected)
  assert isinstance(state.records[0], Record)
  assert isinstance(state.keyed["first"], Record)
  assert type(state.records[0].score) is float
  assert type(state.span[1]) is float
  assert state.counts == (3, 4)
  assert state.optional == optional
  assert state.nullable == optional
  if present:
    assert isinstance(state.optional, Record)
    assert isinstance(state.nullable, Record)
  assert state == raw


@pytest.mark.parametrize("value,field,kind", [
  ((True, True, "sample", 1.0), "count", "bool"),
  ((1.5, True, "sample", 1.0), "count", "float"),
  ((1, 1, "sample", 1.0), "enabled", "int"),
  ((1, True, 7, 1.0), "label", "int"),
])
def test_scalar_types_are_not_coerced(tmp_path, value, field, kind):
  paths = _write_state(tmp_path, [value])
  adapter, received = _adapter(List[Record])
  expected = Record.__annotations__[field].__name__
  message = f"[0].{field}: expected {expected}, got {kind}"

  with pytest.raises(ValueError, match=re.escape(message)):
    adapter.run(str(tmp_path), paths)
  assert received == []


@pytest.mark.parametrize("hint,value,message", [
  (Record, (1, True), "Record: expected 4 fields, got 2"),
  (Tuple[int, float], (1, 2, 3), "expected 2 tuple elements, got 3"),
  (Tuple[int, ...], (1, "bad"), "[1]: expected int, got str"),
  (List[int], (1, 2), "expected list, got tuple"),
  (Dict[str, float], [1.0], "expected dict, got list"),
])
def test_container_shapes_are_checked(tmp_path, hint, value, message):
  paths = _write_state(tmp_path, value)
  adapter, received = _adapter(hint)
  with pytest.raises(ValueError, match=re.escape(message)):
    adapter.run(str(tmp_path), paths)
  assert received == []
