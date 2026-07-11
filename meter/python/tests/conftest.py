"""Offline self-hosted trackio server fixture + SQLite read-back."""
import json
import os
import socket
import sqlite3
import subprocess
import sys
import textwrap
import time
import urllib.error
import urllib.request

import pytest

WRITE_TOKEN = "ifed-meter-test-token"


def _free_port() -> int:
  with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
    s.bind(("127.0.0.1", 0))
    return s.getsockname()[1]


def _read_metrics(trackio_dir, project):
  """Single read of the metrics table."""
  db = os.path.join(trackio_dir, f"{project}.db")
  if not os.path.exists(db):
    return []
  con = sqlite3.connect(db)
  try:
    return [
      dict(run_id=r[0], run_name=r[1], step=r[2], metrics=json.loads(r[3]))
      for r in con.execute(
        "SELECT run_id, run_name, step, metrics FROM metrics ORDER BY run_name, step, id")
    ]
  finally:
    con.close()


def _read_metrics_until(trackio_dir, project, predicate, timeout=10.0, interval=0.25):
  """Poll read_metrics until predicate(rows) holds; bounded so a genuine failure still fails."""
  deadline = time.monotonic() + timeout
  while True:
    rows = _read_metrics(trackio_dir, project)
    if predicate(rows):
      return rows
    if time.monotonic() >= deadline:
      return rows
    time.sleep(interval)


class _Server:
  def __init__(self, url, data_dir):
    self.url = url
    self.data_dir = data_dir

  read_metrics = staticmethod(_read_metrics)
  read_metrics_until = staticmethod(_read_metrics_until)


@pytest.fixture
def trackio_server(tmp_path, monkeypatch):
  port = _free_port()
  server_dir = str(tmp_path / "server_dir")
  os.makedirs(server_dir, exist_ok=True)
  env = dict(os.environ, TRACKIO_DIR=server_dir, TRACKIO_WRITE_TOKEN=WRITE_TOKEN)
  script = textwrap.dedent(f"""
    import os, trackio
    os.environ["TRACKIO_DIR"] = {server_dir!r}
    trackio.show(open_browser=False, block_thread=True, host="127.0.0.1", server_port={port})
  """)
  proc = subprocess.Popen([sys.executable, "-c", script], env=env,
                          stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
  url = f"http://127.0.0.1:{port}"
  try:
    up = False
    for _ in range(240):
      if proc.poll() is not None:
        raise RuntimeError("trackio server exited during startup")
      try:
        with urllib.request.urlopen(f"{url}/", timeout=3) as r:
          if r.status == 200:
            up = True
            break
      except (urllib.error.URLError, OSError):
        pass
      time.sleep(0.25)
    if not up:
      raise RuntimeError("trackio server failed to become healthy")
    monkeypatch.setenv("TRACKIO_WRITE_TOKEN", WRITE_TOKEN)
    yield _Server(url, server_dir)
  finally:
    proc.terminate()
    try:
      proc.wait(timeout=10)
    except subprocess.TimeoutExpired:
      proc.kill()
