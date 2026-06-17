import json
import os
import warnings

import pytest
import torch

import ifed
from ifed.metrics import _set_metrics_sink, send_metrics


@pytest.fixture(autouse=True)
def reset_sink(tmp_path):
    # Always start each test with sink unset.
    _set_metrics_sink(None)
    yield
    _set_metrics_sink(None)


# ── coercion ────────────────────────────────────────────────────────────────

def test_int_value_is_coerced_to_float(tmp_path):
    path = str(tmp_path / "m.json")
    _set_metrics_sink(path)
    send_metrics(count=3)
    data = json.loads(open(path).read())
    assert data["count"] == 3.0
    assert isinstance(data["count"], float)


def test_float_value_is_written_as_float(tmp_path):
    path = str(tmp_path / "m.json")
    _set_metrics_sink(path)
    send_metrics(loss=0.25)
    data = json.loads(open(path).read())
    assert data["loss"] == pytest.approx(0.25)


def test_zero_dim_tensor_is_coerced_via_item(tmp_path):
    path = str(tmp_path / "m.json")
    _set_metrics_sink(path)
    send_metrics(val=torch.tensor(1.5))
    data = json.loads(open(path).read())
    assert data["val"] == pytest.approx(1.5)


# ── skip non-numeric ─────────────────────────────────────────────────────────

def test_non_numeric_value_is_skipped(tmp_path):
    path = str(tmp_path / "m.json")
    _set_metrics_sink(path)
    send_metrics(good=1.0, bad="hello")
    data = json.loads(open(path).read())
    assert "bad" not in data
    assert data["good"] == pytest.approx(1.0)


def test_non_numeric_value_emits_exactly_one_warning(tmp_path):
    path = str(tmp_path / "m.json")
    _set_metrics_sink(path)
    with warnings.catch_warnings(record=True) as caught:
        warnings.simplefilter("always")
        send_metrics(a="bad", b="also_bad")
    skip_warns = [w for w in caught if "skipped" in str(w.message).lower()]
    assert len(skip_warns) == 1


# ── no-op when sink is None ──────────────────────────────────────────────────

def test_no_file_written_when_sink_is_none(tmp_path):
    path = str(tmp_path / "m.json")
    # sink is None (fixture ensures this)
    send_metrics(loss=1.0)
    assert not os.path.exists(path)


def test_no_warning_on_bad_value_when_sink_is_none():
    # guard returns before coerce loop, so no warning even for non-numeric
    with warnings.catch_warnings(record=True) as caught:
        warnings.simplefilter("always")
        send_metrics(bad="string_value")
    skip_warns = [w for w in caught if "skipped" in str(w.message).lower()]
    assert len(skip_warns) == 0


# ── read-merge-write accumulation ────────────────────────────────────────────

def test_multiple_calls_accumulate_keys(tmp_path):
    path = str(tmp_path / "m.json")
    _set_metrics_sink(path)
    send_metrics(loss=0.5)
    send_metrics(accuracy=0.9)
    data = json.loads(open(path).read())
    assert data["loss"] == pytest.approx(0.5)
    assert data["accuracy"] == pytest.approx(0.9)


def test_later_call_overwrites_same_key(tmp_path):
    path = str(tmp_path / "m.json")
    _set_metrics_sink(path)
    send_metrics(loss=1.0)
    send_metrics(loss=0.5)
    data = json.loads(open(path).read())
    assert data["loss"] == pytest.approx(0.5)


def test_final_file_is_valid_json(tmp_path):
    path = str(tmp_path / "m.json")
    _set_metrics_sink(path)
    for i in range(5):
        send_metrics(**{f"k{i}": float(i)})
    with open(path) as f:
        data = json.load(f)
    assert len(data) == 5


# ── 256-key cap ──────────────────────────────────────────────────────────────

def test_256_key_cap_warns_and_drops_extras(tmp_path):
    path = str(tmp_path / "m.json")
    _set_metrics_sink(path)
    big = {f"k{i}": float(i) for i in range(300)}
    with warnings.catch_warnings(record=True) as caught:
        warnings.simplefilter("always")
        send_metrics(big)
    data = json.loads(open(path).read())
    assert len(data) == 256
    cap_warns = [w for w in caught if "256" in str(w.message) or "keys" in str(w.message).lower()]
    assert len(cap_warns) == 1


def test_exactly_256_keys_does_not_warn(tmp_path):
    path = str(tmp_path / "m.json")
    _set_metrics_sink(path)
    exact = {f"k{i}": float(i) for i in range(256)}
    with warnings.catch_warnings(record=True) as caught:
        warnings.simplefilter("always")
        send_metrics(exact)
    cap_warns = [w for w in caught if "256" in str(w.message) or "keys" in str(w.message).lower()]
    assert len(cap_warns) == 0
    data = json.loads(open(path).read())
    assert len(data) == 256


# ── exported from top-level ifed package ────────────────────────────────────

def test_send_metrics_accessible_via_ifed_namespace(tmp_path):
    path = str(tmp_path / "m.json")
    _set_metrics_sink(path)
    ifed.send_metrics(x=7.0)
    data = json.loads(open(path).read())
    assert data["x"] == pytest.approx(7.0)
