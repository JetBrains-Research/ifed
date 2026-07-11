import json
import sys
import threading
import types

import pytest

import ifed_meter


class _FakeRun:
  """Fake trackio Run that records the synchronous drain calls. _bucket_id mirrors
  trackio: set only in Space (space_id) mode, None in self-hosted (server_url) mode."""

  def __init__(self, name, bucket_id):
    self.name = name
    self.logged = []
    self._bucket_id = bucket_id
    self._client_lock = threading.Lock()
    self.flush_calls = 0
    self.drain_calls = 0
    self.finish_count = 0

  def log(self, metrics, step):
    self.logged.append((step, metrics))

  def _flush_queues_inline(self):
    self.flush_calls += 1

  def _drain_pending_to_bucket(self):
    self.drain_calls += 1

  def finish(self):
    self.finish_count += 1


@pytest.fixture
def fake_trackio(monkeypatch):
  runs = {}

  def init(**kwargs):
    bucket_id = "u/space-storage" if kwargs.get("space_id") else None
    run = _FakeRun(kwargs["name"], bucket_id)
    runs[(kwargs.get("project", ""), kwargs["name"])] = run
    return run

  module = types.SimpleNamespace(init=init, runs=runs)
  monkeypatch.setitem(sys.modules, "trackio", module)
  ifed_meter._RUNS.clear()
  ifed_meter._SEEN.clear()
  yield module
  ifed_meter._RUNS.clear()
  ifed_meter._SEEN.clear()


def _ctx(run_name, step, scalars, project="p", space=True):
  ctx = {
    "project": project, "run_name": run_name, "step": step, "slot": "aggregate", "backend": "trackio",
    "scalars": scalars, "histograms": {},
  }
  ctx["space_id" if space else "server_url"] = "u/space" if space else "http://localhost:1"
  return json.dumps(ctx)


def test_push_drains_to_bucket_synchronously(fake_trackio):
  # Regression: the meter's embedded CPython never schedules trackio's async sender
  # thread, so push MUST flush + drain to the Space bucket synchronously after logging.
  ifed_meter.push(_ctx("run", 0, {"loss": 1.0}))
  run = fake_trackio.runs[("p", "run")]
  assert run.logged == [(0, {"loss": 1.0})]
  assert run.flush_calls >= 1, "push must flush queued logs synchronously"
  assert run.drain_calls >= 1, "push must drain to the bucket synchronously"


def test_finish_drains_to_bucket_before_finish(fake_trackio):
  ifed_meter.push(_ctx("run", 0, {"loss": 1.0}))
  run = fake_trackio.runs[("p", "run")]
  ifed_meter.finish(_ctx("run", 0, {"loss": 1.0}))
  assert run.drain_calls >= 1, "finish must drain to the bucket synchronously"
  assert run.finish_count == 1


def test_server_url_mode_does_not_touch_bucket(fake_trackio):
  # Self-hosted (server_url) mode has no bucket; the sync-drain must no-op there.
  ifed_meter.push(_ctx("run", 0, {"loss": 1.0}, space=False))
  run = fake_trackio.runs[("p", "run")]
  assert run.logged == [(0, {"loss": 1.0})]
  assert run.flush_calls == 0
  assert run.drain_calls == 0


def test_trackio_bucket_internals_still_exist():
  # Guards the private-internals coupling: a trackio upgrade that renames these must
  # fail loudly here, not silently drop metrics (the exact bug this test was added for).
  import inspect

  from trackio.run import Run

  assert hasattr(Run, "_flush_queues_inline"), "trackio.run.Run._flush_queues_inline is gone"
  assert hasattr(Run, "_drain_pending_to_bucket"), "trackio.run.Run._drain_pending_to_bucket is gone"
  init_src = inspect.getsource(Run.__init__)
  assert "_bucket_id" in init_src, "trackio.run.Run no longer sets _bucket_id"
  assert "_client_lock" in init_src, "trackio.run.Run no longer sets _client_lock"
