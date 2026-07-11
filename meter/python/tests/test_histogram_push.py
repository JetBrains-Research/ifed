"""Tests for histogram rendering in ifed_meter.push."""
import json
import sys
import types

import pytest

import ifed_meter


class _FakeHistogram:
    def __init__(self, np_histogram):
        counts, edges = np_histogram
        self.values = list(counts)
        self.bins = list(edges)


class _FakeRun:
    def __init__(self, name):
        self.name = name
        self.logged = []

    def log(self, metrics, step):
        self.logged.append((step, metrics))

    def finish(self):
        pass


@pytest.fixture
def fake_trackio(monkeypatch):
    inits = []
    runs = {}

    def init(**kwargs):
        run = _FakeRun(kwargs["name"])
        key = (kwargs.get("project", ""), kwargs["name"])
        runs[key] = run
        inits.append(kwargs)
        return run

    module = types.SimpleNamespace(init=init, Histogram=_FakeHistogram)
    module.init_calls = inits
    module.runs = runs
    monkeypatch.setitem(sys.modules, "trackio", module)
    ifed_meter._RUNS.clear()
    ifed_meter._SEEN.clear()
    yield module
    ifed_meter._RUNS.clear()
    ifed_meter._SEEN.clear()


def _ctx(run_name, step, scalars=None, histograms=None, histogram_edges=None, project="p"):
    payload = {
        "project": project, "run_name": run_name, "step": step, "slot": "aggregate",
        "backend": "trackio", "server_url": "http://localhost:1",
        "scalars": scalars or {},
        "histograms": histograms or {},
    }
    if histogram_edges is not None:
        payload["histogram_edges"] = histogram_edges
    return json.dumps(payload)


def test_histogram_without_edges_uses_index_bins(fake_trackio):
    counts = [10.0, 20.0, 30.0]
    ifed_meter.push(_ctx("run", 0, histograms={"grad": counts}))

    logged = fake_trackio.runs[("p", "run")].logged
    assert len(logged) == 1
    hist = logged[0][1]["grad"]
    assert isinstance(hist, _FakeHistogram)
    assert hist.values == counts
    assert hist.bins == list(range(len(counts) + 1))
    assert len(hist.bins) == len(hist.values) + 1


def test_histogram_with_edges_uses_provided_edges(fake_trackio):
    counts = [5.0, 15.0]
    edges = [0.0, 0.5, 1.0]
    ifed_meter.push(_ctx("run", 0, histograms={"w": counts}, histogram_edges={"w": edges}))

    hist = fake_trackio.runs[("p", "run")].logged[0][1]["w"]
    assert hist.values == counts
    assert hist.bins == edges
    assert len(hist.bins) == len(hist.values) + 1


def test_empty_count_histogram_is_skipped(fake_trackio):
    ifed_meter.push(_ctx("run", 0, histograms={"empty": [], "valid": [1.0, 2.0]}))

    logged_metrics = fake_trackio.runs[("p", "run")].logged[0][1]
    assert "empty" not in logged_metrics
    assert "valid" in logged_metrics


def test_scalars_and_histograms_coexist_in_single_log_call(fake_trackio):
    ifed_meter.push(_ctx("run", 0, scalars={"loss": 0.5}, histograms={"grad": [1.0, 2.0]}))

    logged_metrics = fake_trackio.runs[("p", "run")].logged[0][1]
    assert "loss" in logged_metrics
    assert logged_metrics["loss"] == 0.5
    assert "grad" in logged_metrics
    assert isinstance(logged_metrics["grad"], _FakeHistogram)


def test_single_log_call_for_scalars_and_histograms(fake_trackio):
    ifed_meter.push(_ctx("run", 0, scalars={"acc": 0.9}, histograms={"grads": [3.0, 4.0]}))

    assert len(fake_trackio.runs[("p", "run")].logged) == 1


def test_multiple_histograms_all_rendered(fake_trackio):
    ifed_meter.push(_ctx("run", 0, histograms={"a": [1.0, 2.0], "b": [3.0, 4.0, 5.0]}))

    logged = fake_trackio.runs[("p", "run")].logged[0][1]
    assert "a" in logged and "b" in logged
    assert len(logged["a"].bins) == len(logged["a"].values) + 1
    assert len(logged["b"].bins) == len(logged["b"].values) + 1


def test_no_histogram_section_logs_only_scalars(fake_trackio):
    ifed_meter.push(_ctx("run", 0, scalars={"loss": 0.1}, histograms={}))

    logged = fake_trackio.runs[("p", "run")].logged[0][1]
    assert logged == {"loss": 0.1}
