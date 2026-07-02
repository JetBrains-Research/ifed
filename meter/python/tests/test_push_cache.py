import json
import sys
import threading
import time
import types

import pytest

import ifed_meter


class _FakeRun:
  def __init__(self, name):
    self.name = name
    self.logged = []
    self._lock = threading.Lock()

  def log(self, metrics, step):
    time.sleep(0)  # yield the GIL so a racing thread can observe the reserve
    with self._lock:
      self.logged.append((step, metrics))


@pytest.fixture
def fake_trackio(monkeypatch):
  inits = []

  def init(**kwargs):
    inits.append(kwargs)
    return _FakeRun(kwargs["name"])

  module = types.SimpleNamespace(init=init)
  module.init_calls = inits
  monkeypatch.setitem(sys.modules, "trackio", module)
  ifed_meter._RUNS.clear()
  ifed_meter._SEEN.clear()
  yield module
  ifed_meter._RUNS.clear()
  ifed_meter._SEEN.clear()


def _ctx(run_name, step, scalars, project="p", slot="aggregate"):
  return json.dumps({
    "project": project, "run_name": run_name, "step": step, "slot": slot, "backend": "trackio",
    "server_url": "http://localhost:1", "scalars": scalars, "histograms": {},
  })


def test_run_cache_reuses_handle_for_same_name(fake_trackio):
  ifed_meter.push(_ctx("run", 0, {"loss": 1.0}))
  ifed_meter.push(_ctx("run", 1, {"loss": 0.5}))
  assert len(fake_trackio.init_calls) == 1
  run = ifed_meter._RUNS[("p", "run")]
  assert run.logged == [(0, {"loss": 1.0}), (1, {"loss": 0.5})]


def test_idempotency_skips_duplicate_step(fake_trackio):
  ifed_meter.push(_ctx("run", 0, {"loss": 1.0}))
  ifed_meter.push(_ctx("run", 0, {"loss": 2.0}))
  run = ifed_meter._RUNS[("p", "run")]
  assert run.logged == [(0, {"loss": 1.0})]


def test_same_step_distinct_slots_both_logged(fake_trackio):
  # Different server phases push the same iteration step; each must reach the run.
  ifed_meter.push(_ctx("run", 0, {"prep": 1.0}, slot="prepare"))
  ifed_meter.push(_ctx("run", 0, {"agg": 2.0}, slot="aggregate"))
  ifed_meter.push(_ctx("run", 0, {"fin": 3.0}, slot="finalize"))
  run = ifed_meter._RUNS[("p", "run")]
  assert run.logged == [(0, {"prep": 1.0}), (0, {"agg": 2.0}), (0, {"fin": 3.0})]


def test_same_step_same_slot_dedupes(fake_trackio):
  # A retry of the SAME phase at the same step must not double-plot.
  ifed_meter.push(_ctx("run", 0, {"agg": 1.0}, slot="aggregate"))
  ifed_meter.push(_ctx("run", 0, {"agg": 2.0}, slot="aggregate"))
  run = ifed_meter._RUNS[("p", "run")]
  assert run.logged == [(0, {"agg": 1.0})]


def test_missing_slot_rejected(fake_trackio):
  ctx = json.dumps({
    "project": "p", "run_name": "run", "step": 0, "backend": "trackio",
    "server_url": "http://localhost:1", "scalars": {"loss": 1.0}, "histograms": {},
  })
  with pytest.raises(KeyError):
    ifed_meter.push(ctx)


def test_same_run_name_distinct_projects_do_not_collide(fake_trackio):
  ifed_meter.push(_ctx("run", 0, {"loss": 1.0}, project="a"))
  ifed_meter.push(_ctx("run", 0, {"loss": 2.0}, project="b"))
  assert len(fake_trackio.init_calls) == 2
  assert ifed_meter._RUNS[("a", "run")].logged == [(0, {"loss": 1.0})]
  assert ifed_meter._RUNS[("b", "run")].logged == [(0, {"loss": 2.0})]


def test_concurrent_same_step_logs_exactly_once(fake_trackio):
  barrier = threading.Barrier(8)

  def worker():
    barrier.wait()
    ifed_meter.push(_ctx("run", 0, {"loss": 1.0}))

  threads = [threading.Thread(target=worker) for _ in range(8)]
  for t in threads:
    t.start()
  for t in threads:
    t.join()
  run = ifed_meter._RUNS[("p", "run")]
  assert run.logged == [(0, {"loss": 1.0})]


def test_concurrent_distinct_steps_each_logged_once(fake_trackio):
  barrier = threading.Barrier(8)

  def worker(step):
    barrier.wait()
    ifed_meter.push(_ctx("run", step, {"loss": float(step)}))

  threads = [threading.Thread(target=worker, args=(s,)) for s in range(8)]
  for t in threads:
    t.start()
  for t in threads:
    t.join()
  run = ifed_meter._RUNS[("p", "run")]
  assert sorted(s for s, _ in run.logged) == list(range(8))


@pytest.mark.parametrize("step", [2.5, "2", True])
def test_non_int_step_rejected(fake_trackio, step):
  with pytest.raises(ValueError):
    ifed_meter.push(_ctx("run", step, {"loss": 1.0}))


# --- eviction ---

class _FakeRunWithFinish:
  """Extends _FakeRun to record finish() calls."""
  def __init__(self, name):
    self.name = name
    self.logged = []
    self.finish_count = 0
    self._lock = threading.Lock()

  def log(self, metrics, step):
    with self._lock:
      self.logged.append((step, metrics))

  def finish(self):
    with self._lock:
      self.finish_count += 1


@pytest.fixture
def fake_trackio_with_finish(monkeypatch):
  inits = []
  runs = {}

  def init(**kwargs):
    run = _FakeRunWithFinish(kwargs["name"])
    key = (kwargs.get("project", ""), kwargs["name"])
    runs[key] = run
    inits.append(kwargs)
    return run

  module = types.SimpleNamespace(init=init)
  module.init_calls = inits
  module.runs = runs
  monkeypatch.setitem(sys.modules, "trackio", module)
  ifed_meter._RUNS.clear()
  ifed_meter._SEEN.clear()
  yield module
  ifed_meter._RUNS.clear()
  ifed_meter._SEEN.clear()


def test_eviction_caps_runs_at_max(fake_trackio_with_finish, monkeypatch):
  monkeypatch.setattr(ifed_meter, "_MAX_RUNS", 3)
  for i in range(4):
    ifed_meter.push(_ctx(f"run{i}", 0, {"loss": float(i)}, project=f"p{i}"))
  assert len(ifed_meter._RUNS) <= 3


def test_eviction_calls_finish_on_evicted_run(fake_trackio_with_finish, monkeypatch):
  monkeypatch.setattr(ifed_meter, "_MAX_RUNS", 2)
  # push 2 runs to fill the cache, then a 3rd to trigger eviction of the first
  ifed_meter.push(_ctx("run0", 0, {"loss": 0.0}, project="proj"))
  ifed_meter.push(_ctx("run1", 0, {"loss": 1.0}, project="proj"))
  ifed_meter.push(_ctx("run2", 0, {"loss": 2.0}, project="proj"))

  evicted = fake_trackio_with_finish.runs[("proj", "run0")]
  assert evicted.finish_count == 1, "evicted run must have finish() called once"


def test_eviction_does_not_evict_current_key(fake_trackio_with_finish, monkeypatch):
  monkeypatch.setattr(ifed_meter, "_MAX_RUNS", 2)
  # fill cache with run0, run1; then push run1 again (re-push of a cached key at capacity)
  ifed_meter.push(_ctx("run0", 0, {"loss": 0.0}, project="proj"))
  ifed_meter.push(_ctx("run1", 0, {"loss": 1.0}, project="proj"))
  # push a third distinct run → run0 is evicted, run1 stays (just-pushed = run2 becomes current)
  ifed_meter.push(_ctx("run2", 0, {"loss": 2.0}, project="proj"))
  assert ("proj", "run2") in ifed_meter._RUNS, "just-pushed key must not be evicted"


def test_eviction_repush_of_cached_key_does_not_reinit(fake_trackio_with_finish, monkeypatch):
  monkeypatch.setattr(ifed_meter, "_MAX_RUNS", 4)
  ifed_meter.push(_ctx("run", 0, {"loss": 0.0}))
  ifed_meter.push(_ctx("run", 1, {"loss": 1.0}))
  # still only one init call — the existing handle must be reused
  assert len(fake_trackio_with_finish.init_calls) == 1


def test_eviction_removes_seen_set_for_evicted_key(fake_trackio_with_finish, monkeypatch):
  monkeypatch.setattr(ifed_meter, "_MAX_RUNS", 1)
  ifed_meter.push(_ctx("run0", 0, {"loss": 0.0}, project="proj"))
  ifed_meter.push(_ctx("run1", 0, {"loss": 1.0}, project="proj"))
  # run0's seen set must be cleaned up to avoid unbounded growth
  assert ("proj", "run0") not in ifed_meter._SEEN
