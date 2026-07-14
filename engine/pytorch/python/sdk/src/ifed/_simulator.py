"""Launch a local IFED stack for simulation mode.

Spark's ``local`` master runs the *real* engine locally; likewise, simulation
mode here spawns the real IFED ``Simulator`` (driver + assigner + executor +
agents + Temporal + sandbox) via ``ifed server --agents <simulation.yaml>`` and
connects to it over the same driver HTTP API a deployment exposes. Datasets are
loaded Kotlin-side from the spec; this module reads no dataset bytes.
"""

import glob
import json
import os
import shutil
import subprocess
import threading
import time
from pathlib import Path
from typing import List, Optional

from ifed._http import DriverError

_READY_MARKER = "Server running at "


def _bundled_jar() -> Optional[str]:
  """The tool fat JAR shipped by the optional ``ifed-tool-jar`` companion wheel
  (installed via ``ifed-sdk[simulation]``), resolved with importlib.resources."""
  try:
    from importlib import resources
    root = resources.files("ifed_tool_jar")
  except (ImportError, ModuleNotFoundError, TypeError):
    return None
  try:
    for entry in root.iterdir():
      if entry.name.startswith("tool-") and entry.name.endswith("-all.jar"):
        # importlib.resources entries may be zipped; materialize to a real path.
        with resources.as_file(entry) as p:
          if Path(p).is_file():
            return str(p)
  except (FileNotFoundError, NotADirectoryError):
    return None
  return None


def _discover_jar(explicit: Optional[str], start_dir: Optional[Path] = None) -> Optional[str]:
  """Locate the IFED tool fat JAR, or None if we should fall back to an `ifed`
  launcher on PATH.

  Order: explicit arg → ``ifed-tool-jar`` companion wheel → IFED_JAR env →
  tool/build/libs/tool-*-all.jar walking up from `start_dir` (dev checkout).
  `start_dir` should be captured by the caller before compiling, so jar
  discovery stays anchored if a lower-level compiler API changes the directory."""
  if explicit:
    if not Path(explicit).is_file():
      raise DriverError(f"IFED jar not found: {explicit}")
    return explicit

  bundled = _bundled_jar()
  if bundled:
    return bundled

  env_jar = os.environ.get("IFED_JAR")
  if env_jar:
    if not Path(env_jar).is_file():
      raise DriverError(f"IFED jar not found: {env_jar}")
    return env_jar

  here = Path(start_dir) if start_dir is not None else Path.cwd()
  for base in (here, *here.parents):
    hits = sorted(glob.glob(str(base / "tool" / "build" / "libs" / "tool-*-all.jar")))
    if hits:
      return hits[-1]
  return None


def _launch_command(jar: Optional[str], java: str) -> List[str]:
  if jar:
    return [java, "-jar", jar, "server"]
  ifed = shutil.which("ifed")
  if ifed:
    return [ifed, "server"]
  raise DriverError(
    "cannot find the IFED tool to start a simulation: set jar=…/IFED_JAR to the "
    "tool fat JAR (./gradlew :tool:shadowJar → tool/build/libs/tool-*-all.jar), "
    "or put `ifed` on PATH; or pass server=… to connect to a running deployment"
  )


class LocalSimulator:
  """A spawned ``ifed server --agents`` process serving the driver HTTP API."""

  def __init__(
    self,
    simulation_yaml: str,
    *,
    jar: Optional[str] = None,
    java: Optional[str] = None,
    work_dir: Optional[str] = None,
    start_dir: Optional[str] = None,
    startup_timeout: float = 300.0,
    log=None,
  ):
    self._simulation_yaml = str(simulation_yaml)
    self._jar = _discover_jar(jar, Path(start_dir) if start_dir else None)
    self._java = java or os.environ.get("IFED_JAVA") or "java"
    self._work_dir = work_dir
    self._startup_timeout = startup_timeout
    self._log = log
    self._proc: Optional[subprocess.Popen] = None
    self._reader: Optional[threading.Thread] = None
    self._lines: List[str] = []
    self._endpoint: Optional[str] = None
    self._ready = threading.Event()

  @property
  def endpoint(self) -> str:
    if self._endpoint is None:
      raise DriverError("simulator not started")
    return self._endpoint

  def start(self) -> "LocalSimulator":
    cmd = _launch_command(self._jar, self._java)
    cmd += ["--agents", self._simulation_yaml, "--port", "0", "--ready-json"]
    if self._work_dir:
      cmd += ["--work-dir", self._work_dir]
    self._proc = subprocess.Popen(
      cmd,
      stdout=subprocess.PIPE,
      stderr=subprocess.STDOUT,
      text=True,
      bufsize=1,
    )
    self._reader = threading.Thread(target=self._drain, daemon=True)
    self._reader.start()

    if not self._ready.wait(self._startup_timeout):
      tail = "".join(self._lines[-40:])
      self.close()
      raise DriverError(
        f"IFED simulator did not report a ready endpoint within {self._startup_timeout:.0f}s.\n{tail}"
      )
    return self

  def _drain(self) -> None:
    assert self._proc is not None and self._proc.stdout is not None
    for line in self._proc.stdout:
      self._lines.append(line)
      if self._log is not None:
        self._log(line.rstrip("\n"))
      if self._endpoint is not None:
        continue
      # Prefer the machine-readable readiness line; fall back to the human marker.
      stripped = line.strip()
      if stripped.startswith("{") and '"event"' in stripped:
        try:
          event = json.loads(stripped)
        except ValueError:
          event = None
        if isinstance(event, dict) and event.get("event") == "ready" and event.get("endpoint"):
          self._endpoint = event["endpoint"]
          self._ready.set()
          continue
      if _READY_MARKER in line:
        self._endpoint = line.split(_READY_MARKER, 1)[1].strip()
        self._ready.set()

  def close(self) -> None:
    proc = self._proc
    if proc is None:
      return
    self._proc = None
    if proc.poll() is None:
      proc.terminate()
      try:
        proc.wait(timeout=30)
      except subprocess.TimeoutExpired:
        proc.kill()
        proc.wait()

  def __enter__(self) -> "LocalSimulator":
    return self.start()

  def __exit__(self, *exc) -> bool:
    self.close()
    return False
