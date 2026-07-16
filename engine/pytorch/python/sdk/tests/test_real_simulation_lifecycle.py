"""Opt-in real native simulation coverage for the interactive SDK lifecycle.

Set ``IFED_REAL_SIMULATION=1``, ``IFED_JAR`` to a tool fat JAR, and
``IFED_BRIDGE_PATH`` to a provisioned agent bridge directory. Without that
provisioned native runtime this test is intentionally skipped; it never falls
back to a checkout path or a fake simulator.
"""

import os
import subprocess
import time
from importlib import metadata
from pathlib import Path
from typing import Dict

import pytest
import torch

import ifed
from ifed import IdleDeadlineExceededError, ModelState, Population, Task, pytorch


class Iris(ifed.Dataset):
  sepal_length = ifed.Float()
  sepal_width = ifed.Float()
  petal_length = ifed.Float()
  petal_width = ifed.Float()
  species = ifed.Float()


def loss(params: Dict[str, torch.Tensor], data: Dict[str, torch.Tensor]) -> torch.Tensor:
  prediction = data["sepal_length"].unsqueeze(1) @ params["w"] + params["b"]
  return ((prediction.squeeze(-1) - data["sepal_width"]) ** 2).mean()


def _require_native_jar() -> Path:
  jar = Path(os.environ.get("IFED_JAR", ""))
  if not jar.is_file():
    pytest.skip("requires IFED_JAR pointing to a tool fat JAR with the native bridge")
  if os.environ.get("IFED_REAL_SIMULATION") != "1":
    pytest.skip("set IFED_REAL_SIMULATION=1 when the native runtime packages are provisioned")
  version = metadata.version("ifed-sdk")
  runtime = subprocess.run(
    [
      "uv", "pip", "install", "--dry-run",
      "--index-url", "https://packages.jetbrains.team/pypi/p/fed/python/simple/",
      f"ifed-agent=={version}", f"ifed-server=={version}",
    ],
    capture_output=True,
    text=True,
    timeout=30,
  )
  if runtime.returncode:
    pytest.skip(f"requires published IFED runtime packages at version {version}")
  bridge_dir = Path(os.environ.get("IFED_BRIDGE_PATH", ""))
  if not any(bridge_dir.glob("libpytorch_agent_bridge-*")):
    pytest.skip("requires IFED_BRIDGE_PATH pointing to a provisioned agent bridge directory")
  return jar


def test_unbounded_task_expires_idle_deadline_and_stops_simulator(tmp_path):
  _require_native_jar()
  model = ifed.FunctionalModel(
    loss=loss,
    params={"w": torch.zeros(1, 1), "b": torch.zeros(1)},
    data=Iris,
    batch_size=4,
  )
  plan = pytorch.compile(model, work_dir=str(tmp_path / "compiled"))
  records = ifed.InlineRecords("Iris", {
    "sepal_length": "float32", "sepal_width": "float32",
    "petal_length": "float32", "petal_width": "float32", "species": "float32",
  }, [
    {"sepal_length": 5.1, "sepal_width": 3.5, "petal_length": 1.4, "petal_width": 0.2, "species": 0.0},
    {"sepal_length": 4.9, "sepal_width": 3.0, "petal_length": 1.4, "petal_width": 0.2, "species": 0.0},
    {"sepal_length": 6.4, "sepal_width": 3.2, "petal_length": 4.5, "petal_width": 1.5, "species": 1.0},
    {"sepal_length": 6.9, "sepal_width": 3.1, "petal_length": 4.9, "petal_width": 1.5, "species": 1.0},
  ])
  task = Task(
    plan=plan,
    population=Population(name="/hive", cardinality=2),
    iterations=None,
    interactive=True,
    idle_deadline=2,
  )
  params = {"w": torch.zeros(1, 1), "b": torch.zeros(1)}

  with ifed.Simulation([ifed.AgentGroup([records], instances=2, population="/hive", split=True)], startup_timeout=90) as simulation:
    simulator_process = simulation._sim._proc
    with simulation.client() as client:
      run = client.create_task(task)
      try:
        run.iterate(ModelState(params=params)).result(timeout=120)
      except Exception as e:
        pytest.fail(
          f"first interactive round failed: {e}\n"
          f"simulator output:\n{''.join(simulation._sim._lines[-80:])}",
          pytrace=False,
        )

      deadline = time.monotonic() + 45
      while run.status().get("state") != "IDLE_DEADLINE_EXCEEDED":
        if time.monotonic() >= deadline:
          pytest.fail("unbounded task did not reach IDLE_DEADLINE_EXCEEDED")
        time.sleep(0.2)

      with pytest.raises(IdleDeadlineExceededError, match="idle deadline"):
        run.iterate(ModelState(params=params))
      assert run._finished
      assert run.task_id not in client._created_task_ids

  assert simulator_process.poll() is not None