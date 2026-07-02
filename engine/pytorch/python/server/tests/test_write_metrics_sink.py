import json
import os

import pytest

from ifed_server.phases import _write_metrics_sink


def test_write_metrics_sink_round_trips_envelope(tmp_path):
  path = tmp_path / "metrics.json"
  envelope = {"schema": 1, "scalars": {"loss": 0.5}, "histograms": {"roc": [1.0, 2.0]}}
  _write_metrics_sink(str(path), envelope)
  assert json.loads(path.read_text()) == envelope


def test_write_metrics_sink_leaves_no_tmp_file(tmp_path):
  path = tmp_path / "metrics.json"
  _write_metrics_sink(str(path), {"schema": 1, "scalars": {"x": 1.0}, "histograms": {}})
  assert not os.path.exists(str(path) + ".tmp")


def test_write_metrics_sink_refuses_symlink_target(tmp_path):
  target = tmp_path / "target.json"
  path = tmp_path / "metrics.json"
  os.symlink(target, path)
  with pytest.raises(ValueError):
    _write_metrics_sink(str(path), {"schema": 1, "scalars": {}, "histograms": {}})


def test_write_metrics_sink_refuses_symlink_tmp(tmp_path):
  target = tmp_path / "target.json"
  path = tmp_path / "metrics.json"
  os.symlink(target, str(path) + ".tmp")
  with pytest.raises(ValueError):
    _write_metrics_sink(str(path), {"schema": 1, "scalars": {}, "histograms": {}})
