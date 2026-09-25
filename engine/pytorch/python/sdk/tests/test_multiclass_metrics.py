import io

import pytest
import torch

from ifed import EvalContext, Metrics, MetricsBundle, MulticlassMetrics


class MetricModel(torch.nn.Module):
  def __init__(self, classes):
    super().__init__()
    self.metrics = MulticlassMetrics(classes)

  def forward(self, logits: torch.Tensor, targets: torch.Tensor, stage: int) -> MetricsBundle:
    self.metrics.update(logits, targets, EvalContext(stage))
    return self.metrics.collect()


def _reference_update(metrics, classes, logits, targets, stage):
  pred = logits.argmax(dim=1)
  ctx = EvalContext(stage)
  metrics._add_sum("n", float(targets.numel()), ctx)
  metrics._add_sum("correct", float((pred == targets).sum()), ctx)
  for c in range(classes):
    metrics._add_sum("tp_" + str(c), float(((pred == c) & (targets == c)).sum()), ctx)
    metrics._add_sum("fp_" + str(c), float(((pred == c) & (targets != c)).sum()), ctx)
    metrics._add_sum("fn_" + str(c), float(((pred != c) & (targets == c)).sum()), ctx)


def _case(name):
  generator = torch.Generator().manual_seed(42)
  if name == "many_classes":
    return 100, torch.randn(4096, 100, generator=generator), torch.randint(100, (4096,), generator=generator)
  if name == "empty":
    return 3, torch.empty(0, 3), torch.empty(0, dtype=torch.long)
  if name == "one_class":
    return 1, torch.ones(5, 1), torch.zeros(5, dtype=torch.long)
  if name == "absent_classes":
    return 5, torch.tensor([[5., 0., 0., 0., 0.]]).repeat(4, 1), torch.tensor([0, 0, 2, 2])
  if name == "noncontiguous":
    return 4, torch.randn(4, 8, generator=generator)[:, ::2], torch.arange(8)[::2]
  if name == "spatial":
    return 4, torch.randn(2, 4, 2, 3, generator=generator), torch.randint(4, (2, 2, 3), generator=generator)
  if name == "integer_width":
    return 3, torch.randn(4, 3, generator=generator), torch.tensor([0, 1, 2, -1], dtype=torch.int32)
  if name == "boolean":
    return 2, torch.randn(4, 2, generator=generator), torch.tensor([True, False, True, False])
  if name == "float_labels":
    return 3, torch.randn(4, 3, generator=generator), torch.tensor([0., 1., 2., 0.])
  if name == "invalid_float_labels":
    return 3, torch.randn(7, 3, generator=generator), torch.tensor([-1., 0.5, float('nan'), float('inf'), -float('inf'), 1., 1e20])
  if name == "out_of_range":
    return 3, torch.eye(5), torch.tensor([0, -1, 2, 99, 4])
  if name == "zero_classes":
    return 0, torch.eye(3), torch.tensor([0, 1, 2])
  raise AssertionError(name)


@pytest.mark.parametrize("device", ["cpu", "mps", "cuda"])
@pytest.mark.parametrize("scripted", [False, True])
@pytest.mark.parametrize("case", [
  "many_classes", "empty", "one_class", "absent_classes", "noncontiguous", "spatial",
  "integer_width", "boolean", "float_labels", "invalid_float_labels",
  "out_of_range", "zero_classes",
])
def test_counts_match_per_class_reference(case, scripted, device):
  if device == "mps" and not torch.backends.mps.is_available():
    pytest.skip("MPS unavailable")
  if device == "cuda" and not torch.cuda.is_available():
    pytest.skip("CUDA unavailable")
  classes, logits, targets = _case(case)
  model = MetricModel(classes)
  if scripted:
    stream = io.BytesIO()
    torch.jit.save(torch.jit.script(model), stream)
    stream.seek(0)
    model = torch.jit.load(stream)
  expected = Metrics()
  device_logits = logits.to(device)
  device_targets = targets.to(device)
  for stage in [1, 4, 4]:
    _reference_update(expected, classes, logits, targets, stage)
    actual = model(device_logits, device_targets, stage)
    assert actual == expected.collect()
  torch.testing.assert_close(device_logits.cpu(), logits)
  torch.testing.assert_close(device_targets.cpu(), targets, equal_nan=True)


@pytest.mark.parametrize("scripted", [False, True])
@pytest.mark.parametrize("logit_shape, target_shape", [
  ((2, 3), (2, 1)),
  ((2, 3), (1,)),
  ((2, 3), (3,)),
  ((2, 3), ()),
  ((0, 3), (0, 1)),
  ((2, 3, 2, 3), (2, 3, 2)),
])
def test_mismatched_shapes_fail_without_changing_counts(scripted, logit_shape, target_shape):
  model = MetricModel(3)
  if scripted:
    model = torch.jit.script(model)
  logits = torch.zeros(logit_shape)
  expected_shape = logits.argmax(dim=1).shape
  valid_targets = torch.zeros(expected_shape, dtype=torch.long)
  first = model(logits, valid_targets, 4)
  with pytest.raises(torch.jit.Error if scripted else ValueError) as error:
    model(logits, torch.zeros(target_shape, dtype=torch.long), 4)
  message = str(error.value)
  assert "targets shape " + str(list(target_shape)) in message
  assert "prediction shape " + str(list(expected_shape)) in message
  assert "logits [N, C] require targets [N]" in message
  second = model(logits, valid_targets, 4)
  assert second.scalars == {key: 2 * value for key, value in first.scalars.items()}
