import os
import subprocess
import sys
from concurrent.futures import ThreadPoolExecutor
from threading import Barrier, Event
from types import SimpleNamespace

import pytest

from ifed import agent
from ifed._failures import AgentExecutionError


@pytest.mark.parametrize("failure", [None, AgentExecutionError, KeyboardInterrupt])
def test_training_preserves_process_output_and_errors(monkeypatch, capfd, failure):
  entered, written = Event(), Event()

  def train(*args):
    entered.set()
    assert written.wait(5)
    os.write(1, b"user task output\n")
    os.write(2, b"native diagnostic\n")
    if failure is KeyboardInterrupt:
      raise KeyboardInterrupt()
    return 1 if failure else 0

  def unrelated_writer():
    assert entered.wait(5)
    try:
      print("unrelated Python output", flush=True)
      os.write(1, b"unrelated native output\n")
      subprocess.run([sys.executable, '-c', 'print("child output")'], check=True, timeout=5)
    finally:
      written.set()

  library = SimpleNamespace(pytorch_train=train, get_last_training_reason=lambda: b"ALLOCATION_FAILED",
                            get_last_training_stage=lambda: b"TRAINING",
                            get_last_training_context=lambda: b"null",
                            get_last_training_warnings=lambda: b"[]")
  monkeypatch.setattr(agent, "get_library", lambda: library)
  with ThreadPoolExecutor(max_workers=1) as pool:
    writer = pool.submit(unrelated_writer)
    if failure:
      with pytest.raises(failure) as caught:
        agent.train("model", "config", "input", "dataset", "output")
      if failure is AgentExecutionError:
        assert caught.value.reason == "ALLOCATION_FAILED"
        assert caught.value.stage == "TRAINING"
    else:
      agent.train("model", "config", "input", "dataset", "output")
    writer.result(timeout=5)
  os.write(1, b"after training\n")
  captured = capfd.readouterr()
  assert captured.out.splitlines() == ["unrelated Python output", "unrelated native output", "child output",
                                       "user task output", "after training"]
  assert captured.err == "native diagnostic\n"


def test_training_calls_are_not_serialized(monkeypatch):
  entered = Barrier(2, timeout=5)

  def train(*args):
    entered.wait()
    return 0

  monkeypatch.setattr(agent, "get_library", lambda: SimpleNamespace(pytorch_train=train, get_last_training_warnings=lambda: b"[]"))
  with ThreadPoolExecutor(max_workers=2) as pool:
    calls = [pool.submit(agent.train, "model", "config", "input", "dataset", f"output-{i}") for i in range(2)]
    for call in calls:
      call.result(timeout=10)
