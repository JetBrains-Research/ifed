"""Tool-JAR resolution for `ifed.Simulation` — the `ifed-tool-jar` companion wheel
contract and the actionable error when no JAR is found.

The full build-a-wheel-and-install-into-a-clean-venv isolation check needs the native
libtorch bridge and is a CI/manual step (like the compile-based `test_client.py`). What is
pure Python — and what actually decides whether a `pip install ifed-sdk[simulation]` works —
is the resolution *order* and the no-JAR message; those are covered here.
"""

import importlib
import sys

import pytest

from ifed._http import DriverError
from ifed._simulator import _bundled_jar, _discover_jar, _launch_command


def test_explicit_missing_jar_is_an_error():
  with pytest.raises(DriverError, match="jar not found"):
    _discover_jar("/no/such/tool-all.jar")


def test_ifed_jar_env_is_used_when_present(tmp_path, monkeypatch):
  monkeypatch.delenv("IFED_JAR", raising=False)
  jar = tmp_path / "tool-4.0.0-all.jar"
  jar.write_bytes(b"PK\x03\x04")
  monkeypatch.setenv("IFED_JAR", str(jar))
  # No explicit arg and no companion wheel importable -> IFED_JAR wins.
  assert _discover_jar(None, start_dir=tmp_path) == str(jar)


def test_ifed_jar_env_missing_file_is_an_error(monkeypatch):
  monkeypatch.setenv("IFED_JAR", "/no/such/tool-all.jar")
  with pytest.raises(DriverError, match="jar not found"):
    _discover_jar(None)


def test_bundled_jar_resolves_from_companion_wheel(tmp_path, monkeypatch):
  """A `pip install ifed-sdk[simulation]` puts a `tool-*-all.jar` inside an importable
  `ifed_tool_jar` package; the SDK finds it via importlib.resources."""
  pkg = tmp_path / "ifed_tool_jar"
  pkg.mkdir()
  (pkg / "__init__.py").write_text("")
  (pkg / "tool-4.0.0-all.jar").write_bytes(b"PK\x03\x04")
  monkeypatch.syspath_prepend(str(tmp_path))
  sys.modules.pop("ifed_tool_jar", None)
  importlib.invalidate_caches()
  try:
    found = _bundled_jar()
    assert found is not None and found.endswith("tool-4.0.0-all.jar")
    # The companion wheel takes precedence over IFED_JAR / walk-up.
    monkeypatch.setenv("IFED_JAR", "/no/such/other.jar")
    assert _discover_jar(None, start_dir=tmp_path) == found
  finally:
    sys.modules.pop("ifed_tool_jar", None)


def test_no_companion_wheel_returns_none():
  # In this test tree `ifed_tool_jar` is not installed, so the probe is a clean miss.
  assert _bundled_jar() is None


def test_no_jar_and_no_launcher_gives_an_actionable_error(monkeypatch):
  import ifed._simulator as sim
  monkeypatch.setattr(sim.shutil, "which", lambda name: None)
  with pytest.raises(DriverError, match="shadowJar|IFED_JAR|on PATH"):
    _launch_command(None, "java")


def test_jar_launch_command_shape(tmp_path):
  jar = tmp_path / "tool-4.0.0-all.jar"
  jar.write_bytes(b"PK\x03\x04")
  assert _launch_command(str(jar), "java") == ["java", "-jar", str(jar), "server"]
