import json
import os
import pathlib

import pytest

FIXTURE = pathlib.Path(__file__).parent / "fixtures" / "frozen_params" / "plan.py"

TRAINABLE = ["trainable.bias", "trainable.weight"]
FROZEN = ["frozen.bias", "frozen.weight"]


@pytest.fixture(scope="module")
def dumped_param_names(tmp_path_factory):
  """Run one federated round for real and capture what the agent sent back."""
  import torch
  from ifed.player import play

  out = tmp_path_factory.mktemp("frozen") / "params.json"
  os.environ["IFED_FROZEN_TEST_OUT"] = str(out)
  try:
    rows = [{"x": torch.randn(1).squeeze(), "y": torch.randint(0, 2, (1,)).squeeze()}
            for _ in range(8)]
    play(str(FIXTURE), datasets=[{"Xs": rows}])
  finally:
    os.environ.pop("IFED_FROZEN_TEST_OUT", None)
  return json.loads(out.read_text())


def test_trainable_params_are_sent(dumped_param_names):
  assert dumped_param_names == TRAINABLE


def test_frozen_params_are_not_sent(dumped_param_names):
  for name in FROZEN:
    assert name not in dumped_param_names, f"{name} is frozen but was sent to the server"
