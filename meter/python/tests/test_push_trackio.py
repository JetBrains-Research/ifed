import json

import pytest

import ifed_meter


@pytest.fixture(autouse=True)
def reset_caches():
  ifed_meter._RUNS.clear()
  ifed_meter._SEEN.clear()
  yield
  ifed_meter._RUNS.clear()
  ifed_meter._SEEN.clear()


def _ctx(server, project, run_name, step, scalars, histograms=None):
  return json.dumps({
    "project": project, "run_name": run_name, "step": step, "slot": "aggregate", "backend": "trackio",
    "server_url": server.url, "scalars": scalars, "histograms": histograms or {},
  })


def test_single_push_lands_scalars(trackio_server):
  ifed_meter.push(_ctx(trackio_server, "single", "run-1", 0, {"loss": 0.5}))
  rows = trackio_server.read_metrics_until(
    trackio_server.data_dir, "single", lambda rows: any(r["step"] == 0 for r in rows))
  assert len(rows) == 1
  assert rows[0]["metrics"]["loss"] == 0.5


def test_sequential_steps_converge_to_one_run(trackio_server):
  for step in (0, 1, 2):
    ifed_meter.push(_ctx(trackio_server, "seq", "run-seq", step, {"loss": float(step)}))
  rows = trackio_server.read_metrics_until(
    trackio_server.data_dir, "seq",
    lambda rows: {r["step"] for r in rows if r["run_name"] == "run-seq"} >= {0, 1, 2})
  rows = [r for r in rows if r["run_name"] == "run-seq"]
  assert len({r["run_id"] for r in rows}) == 1
  assert sorted(r["step"] for r in rows) == [0, 1, 2]


def test_duplicate_step_stored_once(trackio_server):
  ifed_meter.push(_ctx(trackio_server, "idem", "run-idem", 0, {"loss": 1.0}))
  ifed_meter.push(_ctx(trackio_server, "idem", "run-idem", 0, {"loss": 2.0}))
  rows = trackio_server.read_metrics_until(
    trackio_server.data_dir, "idem",
    lambda rows: any(r["run_name"] == "run-idem" and r["step"] == 0 for r in rows))
  rows = [r for r in rows if r["run_name"] == "run-idem"]
  assert len(rows) == 1
  assert rows[0]["metrics"]["loss"] == 1.0


def test_distinct_run_names_yield_distinct_runs(trackio_server):
  ifed_meter.push(_ctx(trackio_server, "multi", "run-a", 0, {"loss": 0.1}))
  ifed_meter.push(_ctx(trackio_server, "multi", "run-b", 0, {"loss": 0.2}))
  rows = trackio_server.read_metrics_until(
    trackio_server.data_dir, "multi",
    lambda rows: {r["run_name"] for r in rows} >= {"run-a", "run-b"})
  names = {r["run_name"] for r in rows}
  assert names == {"run-a", "run-b"}
  assert len({r["run_id"] for r in rows}) == 2


def test_unknown_backend_raises():
  ctx = json.dumps({
    "project": "p", "run_name": "r", "step": 0, "backend": "wandb",
    "scalars": {"loss": 0.5}, "histograms": {},
  })
  with pytest.raises(NotImplementedError):
    ifed_meter.push(ctx)
