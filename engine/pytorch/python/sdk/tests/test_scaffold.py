import importlib.util
import sys
from contextlib import nullcontext
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import Mock

import pytest

import ifed


@pytest.fixture(scope="module")
def scaffold():
  path = Path(__file__).resolve().parents[2] / "scaffold-task" / "plan.py"
  spec = importlib.util.spec_from_file_location("scaffold_example", path)
  module = importlib.util.module_from_spec(spec)
  sys.modules[spec.name] = module
  spec.loader.exec_module(module)
  yield module
  del sys.modules[spec.name]


def test_remote_arguments_reach_submission(scaffold, monkeypatch):
  task = SimpleNamespace(result=lambda: SimpleNamespace(params={}, metrics={}))
  submit = Mock(return_value=nullcontext(task))
  plan = object()
  monkeypatch.setattr(scaffold, "build", lambda: plan)
  monkeypatch.setattr(ifed, "submit", submit)
  monkeypatch.setattr(scaffold.torch, "save", Mock())
  scaffold.main([
    "--server", "https://staging.example.org", "--population", "/hive", "--cardinality", "4",
    "--version", "251.*", "--iterations", "5", "--assign-delta", "2",
    "--cpu-count", "8", "--memory-mb", "4096", "--disk-available-mb", "8192",
    "--no-gpu", "--gpu-memory-mb", "2048", "--sandbox-heap-mb", "1024",
    "--platform", "linux", "macos", "--arch", "amd64", "aarch64", "--gpu-name", "A100", "H100",
    "--engine-version", "3.*", "4.*", "--runtime-version", "2.*",
    "--datasets", '{"name":"Flowers","alias":"Iris","min_count":10,"slice":100,"version":"1.*"}',
    '{"name":"Other"}',
    "--metrics", "trackio", "--metrics-project", "iris-demo",
  ])
  expected = ifed.FederatedDatastore(
    server="https://staging.example.org", population="/hive", cardinality=4, version="251.*", assign_delta=2,
    cpu_count=8, memory_mb=4096, disk_available_mb=8192, gpu=False,
    gpu_memory_mb=2048, sandbox_heap_mb=1024, platform=["linux", "macos"],
    arch=["amd64", "aarch64"], gpu_name=["A100", "H100"], engine_version=["3.*", "4.*"],
    runtime_version="2.*", datasets=[
      ifed.FederatedDataset(name="Flowers", alias="Iris", min_count=10, slice=100, version="1.*"),
      ifed.FederatedDataset(name="Other"),
    ],
  )
  submit.assert_called_once_with(plan, expected, iterations=5, metrics="trackio", metrics_project="iris-demo",
                                 attach_to=None, keep=False, cancel_on_exit=True, device="auto", progress="auto")


def test_omitted_options_preserve_sdk_defaults(scaffold, monkeypatch):
  received = []
  monkeypatch.setattr(scaffold, "execute", received.append)
  assert scaffold.main(["--server", "https://ifed.example.org"]) == 0
  args = received[0]
  assert scaffold.datastore(args) == ifed.FederatedDatastore(server="https://ifed.example.org")
  assert args.ifed.submit["metrics"] is None and args.ifed.submit["metrics_project"] is None


def test_local_cardinality_controls_agent_count(scaffold, monkeypatch):
  received = []
  monkeypatch.setattr(scaffold, "execute", received.append)
  assert scaffold.main(["--cardinality", "3"]) == 0
  store = scaffold.datastore(received[0])
  assert isinstance(store, ifed.LocalDatastore)
  assert len(store.agents()) == 3


@pytest.mark.parametrize("options", [
  ["--population", "/hive"], ["--no-gpu"], ["--metrics", "stdout"],
  ["--datasets", '{"name":"Iris"}'],
])
def test_remote_settings_are_not_silently_ignored_locally(scaffold, options):
  with pytest.raises(SystemExit) as error:
    scaffold.main(options)
  assert error.value.code == 2


@pytest.mark.parametrize("options", [
  ["--datasets", "not-json"], ["--datasets", "[]"], ["--datasets", '{"name":"Iris","unknown":1}'],
  ["--gpu", "maybe"], ["--iterations", "0"], ["--cardinality", "0"],
  ["--assign-delta", "-1"], ["--metrics-project", "no-backend"],
])
def test_malformed_options_fail_at_argument_parsing(scaffold, options):
  with pytest.raises(SystemExit) as error:
    scaffold.main(options)
  assert error.value.code == 2
