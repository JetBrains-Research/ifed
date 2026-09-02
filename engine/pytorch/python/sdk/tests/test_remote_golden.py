import json
import os

import pytest

from ifed.remote import _spec
from ifed.task import FederatedDataset

_GOLDEN_RELATIVE_PATH = os.path.join("tool", "src", "test", "resources", "notebook", "task.golden.json")

_INFERRED = {
  "Iris": {
    "sepal_length": "float32", "sepal_width": "float32",
    "petal_length": "float32", "petal_width": "float32", "species": "int64",
  },
  "Extra": {"weight": "float32"},
}


def _repo_root():
  directory = os.path.dirname(os.path.abspath(__file__))
  while True:
    if os.path.exists(os.path.join(directory, "settings.gradle.kts")):
      return directory
    parent = os.path.dirname(directory)
    if parent == directory:
      return None
    directory = parent


def _golden_task_json():
  policies = _spec.data_availability_policies(_INFERRED, [
    FederatedDataset(name="Iris", min_count=10, slice=25, version="v3"),
    FederatedDataset(name="Weights", min_count=2, alias="Extra"),
  ])
  return _spec.task(
    population="/jetbrains/nightly", cardinality=3, version="2.1.*..3.0.0",
    runtime={"abi": "2.0.0", "python": "3.13", "torch": "2.11"},
    server_plan={"path": "tasks/golden/server_plan.pt", "checksum": "aa11bb22" * 8},
    agent_plan={"path": "tasks/golden/agent_plan.pt", "checksum": "cc33dd44" * 8},
    source_state={"path": "tasks/golden/init_state.pt", "checksum": "ee55ff66" * 8},
    data_availability=policies,
    assign_separation=2,
    require=_spec.requirements(
      cpu_count=4, memory_mb=8192, disk_available_mb=20480,
      gpu=True, gpu_memory_mb=4096, sandbox_heap_mb=2048,
      platform="linux", arch=["x86_64", "aarch64"], gpu_name="NVIDIA A100",
      runtime_version="2.*", engine_version=["2.*"],
    ),
    iterations=7,
    metrics=_spec.metrics_spec("trackio", None, "IrisClassifier"),
  )


def test_task_json_matches_the_kotlin_contract_golden_file():
  root = _repo_root()
  if root is None:
    pytest.skip("not inside the ifed checkout: no settings.gradle.kts found walking up from here")
  golden_path = os.path.join(root, _GOLDEN_RELATIVE_PATH)
  with open(golden_path, encoding="utf-8") as handle:
    golden = json.load(handle)
  assert _golden_task_json() == golden
