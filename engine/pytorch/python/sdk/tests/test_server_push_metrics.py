import pytest
from ifed.metrics import MetricsBundle
from ifed import server as ifed_server


@pytest.fixture(autouse=True)
def reset_state():
  yield
  ifed_server._end()


def test_push_metrics_no_op_when_not_active():
  ifed_server.push_metrics(MetricsBundle(scalars={"loss": 0.5}, histograms={}))
  ifed_server._begin()
  envelope = ifed_server._end()
  assert envelope["scalars"] == {}
  assert envelope["histograms"] == {}


def test_end_returns_schema_envelope_for_scalars():
  ifed_server._begin()
  ifed_server.push_metrics(MetricsBundle(scalars={"acc": 0.9}, histograms={}))
  envelope = ifed_server._end()
  assert envelope == {"schema": 1, "scalars": {"acc": 0.9}, "histograms": {}}


def test_end_returns_schema_envelope_for_histograms():
  ifed_server._begin()
  ifed_server.push_metrics(MetricsBundle(scalars={"acc": 0.9}, histograms={"roc": [1.0, 2.0, 3.0]}))
  envelope = ifed_server._end()
  assert envelope == {"schema": 1, "scalars": {"acc": 0.9}, "histograms": {"roc": [1.0, 2.0, 3.0]}}


def test_push_metrics_merges_scalars_across_calls():
  ifed_server._begin()
  ifed_server.push_metrics(MetricsBundle(scalars={"a": 1.0, "b": 2.0}, histograms={}))
  ifed_server.push_metrics(MetricsBundle(scalars={"c": 3.0}, histograms={}))
  envelope = ifed_server._end()
  assert envelope["scalars"] == {"a": 1.0, "b": 2.0, "c": 3.0}


def test_push_metrics_merges_histograms_across_calls_later_key_wins():
  ifed_server._begin()
  ifed_server.push_metrics(MetricsBundle(scalars={}, histograms={"a": [1.0], "b": [2.0]}))
  ifed_server.push_metrics(MetricsBundle(scalars={}, histograms={"b": [9.0], "c": [3.0]}))
  envelope = ifed_server._end()
  assert envelope["histograms"] == {"a": [1.0], "b": [9.0], "c": [3.0]}


def test_push_metrics_later_scalar_wins_on_key_collision():
  ifed_server._begin()
  ifed_server.push_metrics(MetricsBundle(scalars={"loss": 0.8}, histograms={}))
  ifed_server.push_metrics(MetricsBundle(scalars={"loss": 0.5}, histograms={}))
  envelope = ifed_server._end()
  assert envelope["scalars"]["loss"] == 0.5


def test_push_metrics_arbitrary_key_names_round_trip():
  ifed_server._begin()
  scalars = {"custom_key_xyz": 42.0, "another.metric/here": -1.5}
  ifed_server.push_metrics(MetricsBundle(scalars=scalars, histograms={}))
  envelope = ifed_server._end()
  assert envelope["scalars"] == scalars


def test_push_metrics_no_op_after_end():
  ifed_server._begin()
  ifed_server._end()
  ifed_server.push_metrics(MetricsBundle(scalars={"leak": 1.0}, histograms={}))
  ifed_server._begin()
  envelope = ifed_server._end()
  assert envelope["scalars"] == {}


def test_push_metrics_rejects_non_list_histogram():
  ifed_server._begin()
  with pytest.raises(ValueError):
    ifed_server.push_metrics(MetricsBundle(scalars={}, histograms={"roc": 1.0}))
  assert ifed_server._end()["histograms"] == {}


def test_push_metrics_rejects_non_finite_histogram_element():
  ifed_server._begin()
  with pytest.raises(ValueError):
    ifed_server.push_metrics(MetricsBundle(scalars={}, histograms={"roc": [1.0, float("nan")]}))
  assert ifed_server._end()["histograms"] == {}


def test_push_metrics_rejects_exceeding_histogram_element_cap():
  ifed_server._begin()
  histograms = {"roc": [0.0] * (ifed_server.MAX_HISTOGRAM_ELEMENTS + 1)}
  with pytest.raises(ValueError):
    ifed_server.push_metrics(MetricsBundle(scalars={}, histograms=histograms))
  assert ifed_server._end()["histograms"] == {}


def test_push_metrics_rejects_nan():
  ifed_server._begin()
  with pytest.raises(ValueError):
    ifed_server.push_metrics(MetricsBundle(scalars={"loss": float("nan")}, histograms={}))
  assert ifed_server._end()["scalars"] == {}


def test_push_metrics_rejects_inf():
  ifed_server._begin()
  with pytest.raises(ValueError):
    ifed_server.push_metrics(MetricsBundle(scalars={"loss": float("inf")}, histograms={}))
  assert ifed_server._end()["scalars"] == {}


def test_push_metrics_rejects_non_numeric():
  ifed_server._begin()
  with pytest.raises(ValueError):
    ifed_server.push_metrics(MetricsBundle(scalars={"loss": "oops"}, histograms={}))
  assert ifed_server._end()["scalars"] == {}


def test_push_metrics_rejects_exceeding_key_cap():
  ifed_server._begin()
  scalars = {f"k{i}": float(i) for i in range(ifed_server.MAX_METRIC_KEYS + 1)}
  with pytest.raises(ValueError):
    ifed_server.push_metrics(MetricsBundle(scalars=scalars, histograms={}))
  assert ifed_server._end()["scalars"] == {}


def test_push_metrics_rejects_over_length_key():
  ifed_server._begin()
  scalars = {"k" * (ifed_server.MAX_KEY_LEN + 1): 1.0}
  with pytest.raises(ValueError):
    ifed_server.push_metrics(MetricsBundle(scalars=scalars, histograms={}))
  assert ifed_server._end()["scalars"] == {}


def test_push_metrics_rejects_non_string_key():
  ifed_server._begin()
  with pytest.raises(ValueError):
    ifed_server.push_metrics(MetricsBundle(scalars={42: 1.0}, histograms={}))
  assert ifed_server._end()["scalars"] == {}


@pytest.mark.parametrize("bad_key", ["loss’", "a,b", "x=y", "pipe|d", "tab\tkey", "nul\x00"])
def test_push_metrics_rejects_disallowed_charset(bad_key):
  # Mirror the meter's ASCII allowlist at the producer so bad keys fail here, not non-retryably at the meter.
  ifed_server._begin()
  with pytest.raises(ValueError):
    ifed_server.push_metrics(MetricsBundle(scalars={bad_key: 1.0}, histograms={}))
  assert ifed_server._end()["scalars"] == {}


def test_push_metrics_allows_meter_allowlist_specials():
  ifed_server._begin()
  scalars = {"mAP@[0.5:0.95]": 0.5, "loss/train": 0.1, "pct%": 1.0, "a-b_c.d (x)": 2.0}
  ifed_server.push_metrics(MetricsBundle(scalars=scalars, histograms={}))
  assert ifed_server._end()["scalars"] == scalars


# --- histogram_edges in push_metrics / envelope ---

def test_push_metrics_with_edges_envelope_carries_histogram_edges():
  ifed_server._begin()
  ifed_server.push_metrics(MetricsBundle(
    scalars={},
    histograms={"roc": [1.0, 2.0, 3.0]},
    histogram_edges={"roc": [0.0, 0.33, 0.66, 1.0]},
  ))
  envelope = ifed_server._end()
  assert "histogram_edges" in envelope
  assert envelope["histogram_edges"]["roc"] == pytest.approx([0.0, 0.33, 0.66, 1.0])


def test_push_metrics_without_edges_histogram_edges_key_absent_from_envelope():
  # envelope must NOT contain the key at all (not just be empty)
  ifed_server._begin()
  ifed_server.push_metrics(MetricsBundle(scalars={"acc": 0.9}, histograms={"h": [1.0, 2.0]}))
  envelope = ifed_server._end()
  assert "histogram_edges" not in envelope


def test_push_metrics_edges_key_absent_when_bundle_has_none_edges():
  ifed_server._begin()
  ifed_server.push_metrics(MetricsBundle(scalars={}, histograms={"h": [1.0]}))
  envelope = ifed_server._end()
  assert "histogram_edges" not in envelope


# --- _validate_histogram_edges: rejection cases ---

def test_push_metrics_rejects_non_finite_edge():
  ifed_server._begin()
  with pytest.raises(ValueError):
    ifed_server.push_metrics(MetricsBundle(
      scalars={},
      histograms={"h": [1.0, 2.0]},
      histogram_edges={"h": [0.0, float("nan"), 1.0]},
    ))
  assert "histogram_edges" not in ifed_server._end()


def test_push_metrics_rejects_inf_edge():
  ifed_server._begin()
  with pytest.raises(ValueError):
    ifed_server.push_metrics(MetricsBundle(
      scalars={},
      histograms={"h": [1.0]},
      histogram_edges={"h": [0.0, float("inf")]},
    ))
  assert "histogram_edges" not in ifed_server._end()


def test_push_metrics_rejects_edges_wrong_length_too_short():
  # counts has 3 elements; edges must have 4
  ifed_server._begin()
  with pytest.raises(ValueError):
    ifed_server.push_metrics(MetricsBundle(
      scalars={},
      histograms={"h": [1.0, 2.0, 3.0]},
      histogram_edges={"h": [0.0, 1.0, 2.0]},
    ))
  assert "histogram_edges" not in ifed_server._end()


def test_push_metrics_rejects_edges_wrong_length_too_long():
  ifed_server._begin()
  with pytest.raises(ValueError):
    ifed_server.push_metrics(MetricsBundle(
      scalars={},
      histograms={"h": [1.0, 2.0]},
      histogram_edges={"h": [0.0, 1.0, 2.0, 3.0]},
    ))
  assert "histogram_edges" not in ifed_server._end()


def test_push_metrics_rejects_orphan_edges_key_no_histogram_at_all():
  ifed_server._begin()
  with pytest.raises(ValueError):
    ifed_server.push_metrics(MetricsBundle(
      scalars={},
      histograms={},
      histogram_edges={"ghost": [0.0, 1.0]},
    ))
  assert "histogram_edges" not in ifed_server._end()


def test_push_metrics_rejects_orphan_edges_key_histogram_in_earlier_call():
  # histogram pushed first, then a second push_metrics supplies edges for a DIFFERENT key
  ifed_server._begin()
  ifed_server.push_metrics(MetricsBundle(scalars={}, histograms={"known": [1.0, 2.0]}))
  with pytest.raises(ValueError):
    ifed_server.push_metrics(MetricsBundle(
      scalars={},
      histograms={},
      histogram_edges={"unknown": [0.0, 0.5, 1.0]},
    ))
  # state is partially committed up to the failed call; "known" histogram survives
  envelope = ifed_server._end()
  assert "histogram_edges" not in envelope


def test_push_metrics_rejects_descending_edges():
  ifed_server._begin()
  with pytest.raises(ValueError):
    ifed_server.push_metrics(MetricsBundle(
      scalars={},
      histograms={"h": [1.0, 2.0]},
      histogram_edges={"h": [1.0, 0.5, 0.0]},
    ))
  assert "histogram_edges" not in ifed_server._end()


def test_push_metrics_rejects_duplicate_edges():
  ifed_server._begin()
  with pytest.raises(ValueError):
    ifed_server.push_metrics(MetricsBundle(
      scalars={},
      histograms={"h": [1.0, 2.0]},
      histogram_edges={"h": [0.0, 0.5, 0.5]},
    ))
  assert "histogram_edges" not in ifed_server._end()


def test_push_metrics_accepts_strictly_increasing_edges():
  ifed_server._begin()
  ifed_server.push_metrics(MetricsBundle(
    scalars={},
    histograms={"h": [1.0, 2.0]},
    histogram_edges={"h": [0.0, 0.5, 1.0]},
  ))
  envelope = ifed_server._end()
  assert envelope["histogram_edges"]["h"] == [0.0, 0.5, 1.0]


# --- edges keys do not inflate MAX_METRIC_KEYS ---

def test_push_metrics_edges_keys_do_not_count_toward_key_cap():
  # a bundle with N histogram keys + their N edges keys must not trip the cap at N
  n = ifed_server.MAX_METRIC_KEYS
  ifed_server._begin()
  histograms = {f"h{i}": [float(i)] for i in range(n)}
  edges = {f"h{i}": [float(i), float(i) + 1.0] for i in range(n)}
  # this must NOT raise even though histogram keys + edges keys together = 2N
  ifed_server.push_metrics(MetricsBundle(scalars={}, histograms=histograms, histogram_edges=edges))
  envelope = ifed_server._end()
  assert len(envelope["histograms"]) == n
  assert len(envelope["histogram_edges"]) == n
