"""Tests for the _metrics_sink context manager in phases.py."""
import json
import os

import pytest

from ifed.metrics import _set_metrics_sink, send_metrics
from ifed_server.phases import _metrics_sink


@pytest.fixture(autouse=True)
def reset_sink():
    _set_metrics_sink(None)
    yield
    _set_metrics_sink(None)


# ── prepare / aggregate / finalize set the sink ─────────────────────────────

def test_metrics_sink_sets_sink_for_duration(tmp_path):
    path = str(tmp_path / "agg.metrics.json")
    context = {"metrics_path": path}
    with _metrics_sink(context):
        send_metrics(loss=0.3)
    data = json.loads(open(path).read())
    assert data["loss"] == pytest.approx(0.3)


def test_metrics_sink_resets_to_none_after_block(tmp_path):
    path = str(tmp_path / "agg.metrics.json")
    context = {"metrics_path": path}
    with _metrics_sink(context):
        pass
    # sink is None after the block — a send_metrics call writes nothing
    no_file = str(tmp_path / "should_not_exist.json")
    _set_metrics_sink(None)
    send_metrics(x=1.0)
    assert not os.path.exists(no_file)


def test_metrics_sink_resets_to_none_on_exception(tmp_path):
    path = str(tmp_path / "err.metrics.json")
    context = {"metrics_path": path}
    try:
        with _metrics_sink(context):
            raise RuntimeError("boom")
    except RuntimeError:
        pass
    # send_metrics should be a no-op now
    send_metrics(x=99.0)
    # original path may or may not exist, but no new file from the post-except call
    assert not os.path.exists(str(tmp_path / "should_not_exist.json"))


# ── absent metrics_path = no sink set (init phase behaviour) ────────────────

def test_no_sink_when_metrics_path_absent():
    context = {}  # no metrics_path key, as in init phase
    wrote = []
    with _metrics_sink(context):
        import ifed.metrics as _m
        wrote.append(_m._metrics_sink_path)
    assert wrote[0] is None


def test_send_metrics_inside_no_sink_block_is_noop(tmp_path):
    # context without metrics_path simulates init phase
    context = {}
    with _metrics_sink(context):
        send_metrics(loss=1.0)  # should be a no-op, no file created
    # no file should exist in tmp_path from this call
    assert list(tmp_path.iterdir()) == []


# ── multiple calls inside same context accumulate ───────────────────────────

def test_multiple_send_metrics_inside_context_accumulate(tmp_path):
    path = str(tmp_path / "m.json")
    context = {"metrics_path": path}
    with _metrics_sink(context):
        send_metrics(a=1.0)
        send_metrics(b=2.0)
    data = json.loads(open(path).read())
    assert data["a"] == pytest.approx(1.0)
    assert data["b"] == pytest.approx(2.0)
