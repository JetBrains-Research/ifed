import pytest

from ifed.config import EvalContext
from ifed.metrics import Metrics, aggregate_metrics
from ifed.server import _begin, _end, push_metrics


@pytest.fixture(autouse=True)
def reset_sink_state():
  yield
  _end()


def test_push_metrics_excludes_avg_weights_from_dashboard_scalars():
  a = Metrics()
  a.track_avg("loss", 1.0, EvalContext(4), 4.0)
  b = Metrics()
  b.track_avg("loss", 0.0, EvalContext(4), 12.0)
  agent_bundles = [a.collect(), b.collect()]
  assert all(bundle.avg_weights for bundle in agent_bundles)

  aggregated, _ = aggregate_metrics(agent_bundles)

  _begin()
  push_metrics(aggregated)
  envelope = _end()

  assert envelope["scalars"] == {"after_train_loss": 0.25}
  assert "after_train_loss_avg" not in envelope["scalars"]
  assert "avg_weights" not in envelope
