import os
from types import SimpleNamespace

import pytest

from ifed import agent


@pytest.mark.parametrize("failure", [None, RuntimeError, KeyboardInterrupt])
def test_training_suppresses_stdout_but_preserves_errors_and_restores_output(monkeypatch, capfd, failure):
  def train(*args):
    os.write(1, b"native training log\n")
    os.write(2, b"native diagnostic\n")
    if failure is KeyboardInterrupt:
      raise KeyboardInterrupt()
    return 1 if failure else 0

  library = SimpleNamespace(pytorch_train=train, get_last_training_reason=lambda: b"UNKNOWN",
                            get_last_training_stage=lambda: b"TRAINING",
                            get_last_training_context=lambda: b"null")
  monkeypatch.setattr(agent, "get_library", lambda: library)
  print("before training", end="")
  if failure:
    with pytest.raises(failure):
      agent.train("model", "config", "input", "dataset", "output")
  else:
    agent.train("model", "config", "input", "dataset", "output")
  os.write(1, b"after training\n")
  captured = capfd.readouterr()
  assert captured.out == "before trainingafter training\n"
  assert captured.err == "native diagnostic\n"
