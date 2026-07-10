import json
import sys
import threading
import types

import pytest

import ifed_meter


class _FakeRunWithFinish:
    def __init__(self, name):
        self.name = name
        self.logged = []
        self.finish_count = 0
        self._lock = threading.Lock()

    def log(self, metrics, step):
        with self._lock:
            self.logged.append((step, metrics))

    def finish(self):
        self.finish_count += 1


@pytest.fixture
def fake_trackio(monkeypatch):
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


def _push_ctx(run_name, step, project="p"):
    return json.dumps({
        "project": project, "run_name": run_name, "step": step, "slot": "aggregate",
        "backend": "trackio", "server_url": "http://localhost:1",
        "scalars": {"loss": 0.5}, "histograms": {},
    })


def _finish_ctx(run_name, project="p"):
    return json.dumps({
        "project": project, "run_name": run_name,
        "backend": "trackio", "server_url": "http://localhost:1",
    })


def test_finish_with_cached_run_calls_finish_on_handle(fake_trackio):
    ifed_meter.push(_push_ctx("run", 0))
    run = fake_trackio.runs[("p", "run")]
    ifed_meter.finish(_finish_ctx("run"))

    assert run.finish_count == 1


def test_finish_calls_run_finish_even_when_bucket_sync_raises(fake_trackio, monkeypatch):
    ifed_meter.push(_push_ctx("run", 0))
    run = fake_trackio.runs[("p", "run")]

    def boom(_run):
        raise RuntimeError("bucket down")

    monkeypatch.setattr(ifed_meter, "_sync_to_bucket", boom)
    ifed_meter.finish(_finish_ctx("run"))  # swallows the sync error

    assert run.finish_count == 1  # drain/teardown must still happen
    assert ("p", "run") not in ifed_meter._RUNS


def test_finish_with_cached_run_removes_from_runs(fake_trackio):
    ifed_meter.push(_push_ctx("run", 0))
    ifed_meter.finish(_finish_ctx("run"))

    assert ("p", "run") not in ifed_meter._RUNS


def test_finish_with_cached_run_clears_seen(fake_trackio):
    ifed_meter.push(_push_ctx("run", 0))
    ifed_meter.finish(_finish_ctx("run"))

    assert ("p", "run") not in ifed_meter._SEEN


def test_finish_without_cached_run_reinits_with_resume_allow(fake_trackio):
    # no push → cache is empty
    ifed_meter.finish(_finish_ctx("run"))

    assert len(fake_trackio.init_calls) == 1
    assert fake_trackio.init_calls[0]["resume"] == "allow"


def test_finish_without_cached_run_calls_finish_on_new_handle(fake_trackio):
    ifed_meter.finish(_finish_ctx("run"))

    run = fake_trackio.runs[("p", "run")]
    assert run.finish_count == 1


def test_finish_idempotent_second_call_does_not_raise(fake_trackio):
    ifed_meter.push(_push_ctx("run", 0))
    ifed_meter.finish(_finish_ctx("run"))
    # second finish — cache already empty, re-inits+finishes; must not raise
    ifed_meter.finish(_finish_ctx("run"))


def test_finish_idempotent_second_call_reinits(fake_trackio):
    ifed_meter.push(_push_ctx("run", 0))
    ifed_meter.finish(_finish_ctx("run"))
    ifed_meter.finish(_finish_ctx("run"))

    # first call: push inited + finish inited (uncached path)
    assert len(fake_trackio.init_calls) == 2


def test_finish_non_trackio_backend_raises(fake_trackio):
    ctx = json.dumps({
        "project": "p", "run_name": "r",
        "backend": "wandb",
    })
    with pytest.raises(NotImplementedError):
        ifed_meter.finish(ctx)


def test_finish_non_trackio_backend_does_not_touch_cache(fake_trackio):
    ifed_meter.push(_push_ctx("run", 0))
    ctx = json.dumps({
        "project": "p", "run_name": "run",
        "backend": "wandb",
    })
    try:
        ifed_meter.finish(ctx)
    except NotImplementedError:
        pass

    assert ("p", "run") in ifed_meter._RUNS
