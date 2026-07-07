"""Unit tests for dataset-spec normalization and the simulator launcher —
the pure-Python pieces that don't need the JVM or native bridge."""

import pytest
import yaml

from ifed_client._datasets import write_simulation_yaml
from ifed_client._http import DriverError
from ifed_client._simulator import _discover_jar, _launch_command


# -- write_simulation_yaml ----------------------------------------------------

def _load(path):
  with open(path) as f:
    return yaml.safe_load(f)


def test_flat_dataset_list_wraps_into_one_split_group(tmp_path):
  spec = [{"name": "Iris", "schema": {"x": "float32"}, "values": [{"x": 1.0}, {"x": 2.0}]}]
  out = write_simulation_yaml(spec, str(tmp_path / "sim.yaml"), population="/hive", cardinality=3)
  groups = _load(out)
  assert len(groups) == 1
  group = groups[0]
  assert group["population"] == "/hive"
  assert group["instances"] == 3
  assert group["split"] is True
  assert group["datasets"] == spec


def test_agent_group_spec_passthrough_fills_population(tmp_path):
  spec = [
    {"datasets": [{"name": "Iris", "schema": {"x": "float32"}, "values": [{"x": 1.0}]}]},
    {"datasets": [{"name": "Iris", "schema": {"x": "float32"}, "values": [{"x": 9.0}]}],
     "population": "/other"},
  ]
  out = write_simulation_yaml(spec, str(tmp_path / "sim.yaml"), population="/hive", cardinality=2)
  groups = _load(out)
  assert groups[0]["population"] == "/hive"      # filled from default
  assert groups[1]["population"] == "/other"     # preserved


def test_yaml_path_input_is_loaded(tmp_path):
  src = tmp_path / "datasets.yaml"
  src.write_text("- name: Iris\n  schema: {x: float32}\n  values: [{x: 1.0}]\n")
  out = write_simulation_yaml(str(src), str(tmp_path / "sim.yaml"), population="/hive", cardinality=1)
  groups = _load(out)
  assert groups[0]["datasets"][0]["name"] == "Iris"


def test_empty_spec_rejected(tmp_path):
  with pytest.raises(DriverError, match="non-empty"):
    write_simulation_yaml([], str(tmp_path / "sim.yaml"), population="/hive", cardinality=1)


def test_mixed_entries_rejected(tmp_path):
  spec = [{"datasets": []}, {"name": "Iris"}]
  with pytest.raises(DriverError, match="either agent groups"):
    write_simulation_yaml(spec, str(tmp_path / "sim.yaml"), population="/hive", cardinality=1)


# -- simulator launcher -------------------------------------------------------

def test_discover_jar_explicit_missing_raises():
  with pytest.raises(DriverError, match="jar not found"):
    _discover_jar("/nonexistent/tool.jar")


def test_discover_jar_walks_up_from_start_dir_not_cwd(tmp_path, monkeypatch):
  """Regression: ifed_compiler.chdir()s into the plan dir and never restores
  it, so discovery must anchor on the caller-supplied start_dir, not the
  process's current (possibly already-relocated) working directory."""
  repo = tmp_path / "repo"
  jar_dir = repo / "tool" / "build" / "libs"
  jar_dir.mkdir(parents=True)
  (jar_dir / "tool-1.0.2-all.jar").write_bytes(b"")
  unrelated_cwd = tmp_path / "somewhere-else"
  unrelated_cwd.mkdir()
  monkeypatch.chdir(unrelated_cwd)

  assert _discover_jar(None, repo / "sub" / "dir") == str(jar_dir / "tool-1.0.2-all.jar")
  assert _discover_jar(None, unrelated_cwd) is None


def test_discover_jar_explicit_found(tmp_path):
  jar = tmp_path / "tool-1.0.2-all.jar"
  jar.write_bytes(b"")
  assert _discover_jar(str(jar)) == str(jar)


def test_launch_command_with_jar_uses_server_subcommand(tmp_path):
  jar = tmp_path / "tool-1.0.2-all.jar"
  jar.write_bytes(b"")
  cmd = _launch_command(str(jar), "java")
  assert cmd == ["java", "-jar", str(jar), "server"]


def test_launch_command_without_jar_or_ifed_raises(monkeypatch):
  monkeypatch.setattr("ifed_client._simulator.shutil.which", lambda _: None)
  with pytest.raises(DriverError, match="cannot find the IFED tool"):
    _launch_command(None, "java")
