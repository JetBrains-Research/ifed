import hashlib
import io
import pickle
from typing import NamedTuple

import pytest
import torch

from ifed._adapters import _load_agent_state
from ifed._wire import CPKL_MAGIC, save_python_state, write_blob
from ifed.errors import DriverError
from ifed.phases import load_state
from ifed.remote import Task


class State(NamedTuple):
  count: int


def prepare(state: State):
  return state, state


class _WriteMarkerDuringDecode:
  def __init__(self, marker):
    self.marker = str(marker)

  def __reduce__(self):
    expression = (
      f"(__import__('pathlib').Path({self.marker!r}).write_text('pickle reducer executed'), "
      "(42,))[1]"
    )
    return eval, (expression,)


def _payload(tmp_path):
  marker = tmp_path / "decode-executed.txt"
  path = tmp_path / "result.state"
  write_blob(str(path), CPKL_MAGIC, pickle.dumps(_WriteMarkerDuringDecode(marker), protocol=4))
  assert not marker.exists()
  return path, marker


class _CompletedDriver:
  def __init__(self, path, checksum):
    self.result = {
      "storage": {"type": "Fs", "rootDir": str(path.parent)},
      "targetState": {"path": path.name, "checksum": checksum},
    }

  def status(self, task_id):
    return {"taskId": task_id, "result": self.result, "error": None, "cancelled": False}


def _task_result(path, tmp_path, checksum):
  with Task(
    task_id="unsafe-state-decoding-probe",
    driver=_CompletedDriver(path, checksum),
    work_dir=str(tmp_path / "task-scratch"),
    prepare=prepare,
    cancel_on_exit=False,
    progress=False,
  ) as task:
    return task.result()


@pytest.mark.parametrize("reader", ["load_state", "task_result"])
def test_result_state_rejects_executable_pickle_before_side_effects(tmp_path, reader):
  path, marker = _payload(tmp_path)
  checksum = hashlib.sha256(path.read_bytes()).hexdigest()
  with pytest.raises((ValueError, pickle.UnpicklingError)):
    if reader == "load_state":
      load_state(str(path), State)
    else:
      _task_result(path, tmp_path, checksum)

  assert not marker.exists(), f"{reader} executed the pickle reducer"


def test_result_checksum_mismatch_rejects_payload_before_decoding(tmp_path):
  path, marker = _payload(tmp_path)
  with pytest.raises(DriverError, match="Checksum mismatch"):
    _task_result(path, tmp_path, "0" * 64)
  assert not marker.exists()


def test_agent_contribution_rejects_same_payload_before_decoding(tmp_path):
  path, marker = _payload(tmp_path)
  with pytest.raises(ValueError, match="expected IFED format"):
    _load_agent_state(str(path), State)
  assert not marker.exists()


class _LoadStorageDuringDecode:
  def __init__(self, payload):
    self.payload = payload

  def __reduce__(self):
    return torch.storage._load_from_bytes, (self.payload,)


def test_tensor_storage_rejects_executable_nested_pickle(tmp_path):
  marker = tmp_path / "nested-decode-executed.txt"
  storage = io.BytesIO()
  torch.save(_WriteMarkerDuringDecode(marker), storage)
  path = tmp_path / "result.state"
  write_blob(str(path), CPKL_MAGIC, pickle.dumps(_LoadStorageDuringDecode(storage.getvalue())))

  with pytest.raises(pickle.UnpicklingError):
    load_state(str(path))
  assert not marker.exists()


@pytest.mark.parametrize("opcode,code", [(b"\x82", 123), (b"\x83", 1234), (b"\x84", 123456)])
def test_cached_pickle_extensions_cannot_bypass_global_restrictions(tmp_path, monkeypatch, opcode, code):
  marker = tmp_path / "extension-decode-executed.txt"
  _, args = _WriteMarkerDuringDecode(marker).__reduce__()
  width = {b"\x82": 1, b"\x83": 2, b"\x84": 4}[opcode]
  payload = b"\x80\x02" + opcode + code.to_bytes(width, "little")
  payload += pickle.dumps(args, protocol=2)[2:-1] + b"R."
  monkeypatch.setitem(pickle._extension_cache, code, eval)
  path = tmp_path / "result.state"
  write_blob(str(path), CPKL_MAGIC, payload)

  with pytest.raises(pickle.UnpicklingError, match="extensions are forbidden"):
    load_state(str(path))
  assert not marker.exists()


@pytest.mark.parametrize("reader", ["load_state", "task_result"])
def test_data_only_result_state_still_loads(tmp_path, reader):
  path = tmp_path / "result.state"
  state = State(42)
  save_python_state(state, str(path))
  checksum = hashlib.sha256(path.read_bytes()).hexdigest()

  if reader == "load_state":
    result = load_state(str(path), State)
  else:
    result = _task_result(path, tmp_path, checksum)
  assert result == state
  assert isinstance(result, State)


class TensorState(NamedTuple):
  params: dict[str, torch.Tensor]
  metadata: tuple


@pytest.mark.parametrize("dtype", [
  torch.float32, torch.float64, torch.int64, torch.bool, torch.bfloat16, torch.complex64,
])
def test_tensor_state_still_loads(tmp_path, dtype):
  params = {
    "matrix": torch.arange(6).reshape(2, 3).t().to(dtype),
    "empty": torch.empty(0, dtype=dtype),
    "scalar": torch.tensor(1).to(dtype),
  }
  state = TensorState(params, (None, True, 42, 1.5, "label", [], {}, b"bytes"))
  path = tmp_path / "result.state"
  save_python_state(state, str(path))

  result = load_state(str(path), TensorState)

  assert isinstance(result, TensorState)
  assert result.metadata == state.metadata
  for key, expected in state.params.items():
    actual = result.params[key]
    assert actual.device.type == "cpu"
    assert actual.dtype == expected.dtype
    assert actual.shape == expected.shape
    torch.testing.assert_close(actual, expected)
