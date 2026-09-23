import io
from typing import Dict

import pytest
import torch

import ifed
from ifed import BinaryMetrics, EvalContext, Metrics, MetricsBundle


class HistogramModel(torch.nn.Module):
  def __init__(self, bins, threshold=0.0):
    super().__init__()
    self.metrics = BinaryMetrics(auc_bins=bins, threshold=threshold)

  def forward(self, logits: torch.Tensor, targets: torch.Tensor, stage: int) -> MetricsBundle:
    self.metrics.update(logits, targets, EvalContext(stage))
    return self.metrics.collect()


def _reference_update(metrics, logits, targets, bins, threshold, stage):
  pred = (logits > threshold).float().cpu()
  probs = logits.sigmoid().flatten().cpu()
  targets = targets.cpu()
  ctx = EvalContext(stage)
  metrics._add_sum("n", float(targets.numel()), ctx)
  for name, mask in [("tp", (pred == 1) & (targets == 1)),
                     ("fp", (pred == 1) & (targets == 0)),
                     ("tn", (pred == 0) & (targets == 0)),
                     ("fn", (pred == 0) & (targets == 1))]:
    metrics._add_sum(name, float(mask.sum()), ctx)
  if bins > 0:
    positive = targets.flatten() > 0.5
    negative = targets.flatten() <= 0.5
    pos, neg = [], []
    edges = [float(i) / bins for i in range(bins + 1)]
    for i in range(bins):
      selected = probs >= edges[i]
      if i < bins - 1:
        selected &= probs < edges[i + 1]
      pos.append(float((selected & positive).sum()))
      neg.append(float((selected & negative).sum()))
    metrics._add_histogram("roc_pos", pos, ctx, edges)
    metrics._add_histogram("roc_neg", neg, ctx, edges)


def _case(name):
  generator = torch.Generator().manual_seed(42)
  if name in ("random", "disabled", "single_bin"):
    bins = {"random": 100, "disabled": 0, "single_bin": 1}[name]
    return bins, torch.randn(4096, generator=generator), torch.randint(2, (4096,), generator=generator)
  if name == "empty":
    return 10, torch.empty(0), torch.empty(0)
  if name == "endpoints_and_nan":
    return 10, torch.tensor([-float('inf'), -1000., 0., 1000., float('inf'), float('nan')]), torch.tensor([0, 1, 0, 1, 0, 1])
  if name == "nonbinary_targets":
    return 7, torch.linspace(-4, 4, 8), torch.tensor([-1., 0., 0.5, 0.51, 2., float('nan'), float('inf'), -float('inf')])
  if name == "noncontiguous":
    return 7, torch.randn(4, 6, generator=generator)[:, ::2], torch.randint(2, (4, 6), generator=generator)[:, ::2]
  if name in ("boundaries", "half", "bfloat16"):
    bins = 100 if name == "boundaries" else 1024
    dtype = {"boundaries": torch.float32, "half": torch.float16, "bfloat16": torch.bfloat16}[name]
    edges = torch.tensor([i / bins for i in range(bins + 1)], dtype=dtype)
    probs = torch.cat((edges, torch.nextafter(edges, torch.zeros_like(edges)),
                       torch.nextafter(edges, torch.ones_like(edges))))
    return bins, probs.logit(), torch.arange(probs.numel()) % 2
  if name == "scalar_target":
    return 3, torch.tensor([-1., 0., 1.]), torch.tensor(1)
  if name == "scalar_logit":
    return 3, torch.tensor(0.), torch.tensor([0, 1, 1])
  raise AssertionError(name)


def _require_device(device):
  if device == "mps" and not torch.backends.mps.is_available():
    pytest.skip("MPS unavailable")
  if device == "cuda" and not torch.cuda.is_available():
    pytest.skip("CUDA unavailable")


@pytest.mark.parametrize("device", ["cpu", "mps", "cuda"])
@pytest.mark.parametrize("scripted", [False, True])
@pytest.mark.parametrize("case", [
  "random", "disabled", "single_bin", "empty", "endpoints_and_nan", "nonbinary_targets",
  "noncontiguous", "boundaries", "half", "bfloat16", "scalar_target", "scalar_logit",
])
def test_histograms_match_per_bin_reference(case, scripted, device):
  _require_device(device)
  bins, logits, targets = _case(case)
  model = HistogramModel(bins, threshold=0.25)
  if scripted:
    stream = io.BytesIO()
    torch.jit.save(torch.jit.script(model), stream)
    stream.seek(0)
    model = torch.jit.load(stream)
  device_logits, device_targets = logits.to(device), targets.to(device)
  expected = Metrics()
  for stage in [1, 4, 4]:
    _reference_update(expected, device_logits, device_targets, bins, 0.25, stage)
    assert model(device_logits, device_targets, stage) == expected.collect()
  torch.testing.assert_close(device_logits.cpu(), logits, equal_nan=True)
  torch.testing.assert_close(device_targets.cpu(), targets, equal_nan=True)


@pytest.mark.parametrize("device", ["cpu", "mps", "cuda"])
def test_exact_boundary_belongs_to_upper_bin(device):
  _require_device(device)
  logits = torch.tensor([-float('inf'), -1e-4, 0., 1e-4, float('inf'), float('nan')], device=device)
  result = HistogramModel(2)(logits, torch.ones_like(logits), 4)
  assert result.histograms == {"after_train_roc_pos": [2., 3.], "after_train_roc_neg": [0., 0.]}
  assert result.histogram_edges == {"after_train_roc_pos": [0., 0.5, 1.], "after_train_roc_neg": [0., 0.5, 1.]}


def test_double_precision_boundaries():
  bins = 7
  edges = torch.tensor([i / bins for i in range(bins + 1)], dtype=torch.float64)
  logits = edges.logit()
  targets = torch.arange(logits.numel()) % 2
  expected = Metrics()
  _reference_update(expected, logits, targets, bins, 0., 4)
  assert HistogramModel(bins)(logits, targets, 4) == expected.collect()


class LogitRows(ifed.Dataset):
  value = ifed.Float()
  label = ifed.Integer()


class IdentityLogits(torch.nn.Module):
  def __init__(self):
    super().__init__()
    self.linear = torch.nn.Linear(1, 1)
    with torch.no_grad():
      self.linear.weight.fill_(1.)
      self.linear.bias.zero_()

  def forward(self, x: torch.Tensor) -> torch.Tensor:
    return self.linear(x).squeeze(1)


def binary_accuracy(output: torch.Tensor, target: torch.Tensor) -> Dict[str, float]:
  return {"accuracy": float(((output > 0) == (target == 1)).float().mean().item())}


def test_histograms_survive_native_evaluation_and_aggregation():
  plan = ifed.build_evaluate(net=IdentityLogits(), source=LogitRows, target="label",
                            evaluate=binary_accuracy,
                            metrics=BinaryMetrics(auc_bins=2).register(avg=["accuracy"]))
  data = LogitRows.from_columns(value=[-2., 0., 2.], label=[0, 1, 1])
  with ifed.submit(plan, ifed.LocalDatastore(datasets=[data, data]), device="cpu", progress=False) as task:
    result = task.result()
  assert result.metrics.histograms == {"roc_pos": [0., 4.], "roc_neg": [2., 0.]}
  assert result.metrics.histogram_edges == {"roc_pos": [0., 0.5, 1.], "roc_neg": [0., 0.5, 1.]}
