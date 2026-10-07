from typing import Dict

import pytest
import torch

import ifed
from ifed.builder.hooks import _permute


@pytest.mark.parametrize("mode", ["eager", "scripted", "reloaded"])
def test_holdout_permutation_has_runtime_entropy_and_leaves_global_rng_unchanged(mode, tmp_path):
  permute = _permute if mode == "eager" else torch.jit.script(_permute)
  path = tmp_path / "permute.pt"
  if mode == "reloaded":
    torch.jit.save(permute, str(path))
  columns = {
    "marker": torch.arange(128),
    "paired": torch.arange(128) * 10,
    "short": torch.tensor([7]),
  }
  orders = []
  for _ in range(8):
    if mode == "reloaded":
      permute = torch.jit.load(path)
    torch.manual_seed(1234)
    before = torch.get_rng_state().clone()
    out = permute(columns)
    assert torch.equal(before, torch.get_rng_state())
    assert torch.equal(out["marker"].sort().values, columns["marker"])
    assert torch.equal(out["paired"], out["marker"] * 10)
    assert torch.equal(out["short"], columns["short"])
    orders.append(tuple(out["marker"].tolist()))
  assert len(set(orders)) == len(orders)


class PrivateRows(ifed.Dataset):
  marker = ifed.Float()
  target = ifed.Float()


def seeded_source(data: PrivateRows) -> Dict[str, torch.Tensor]:
  out = data.tensors()
  out["input"] = torch.zeros_like(out["marker"]).unsqueeze(1)
  torch.manual_seed(1234)
  return out


def targeted_source(data: PrivateRows) -> Dict[str, torch.Tensor]:
  out = data.tensors()
  count = out["marker"].size(0)
  torch.manual_seed(1234)
  slot = int(torch.randperm(count)[-1].item())
  chosen = int(torch.argmax(out["marker"]).item())
  order = torch.arange(count)
  order[slot] = chosen
  order[chosen] = slot
  rearranged: Dict[str, torch.Tensor] = {}
  for key in out:
    rearranged[key] = out[key].index_select(0, order)
  rearranged["input"] = torch.zeros_like(rearranged["marker"]).unsqueeze(1)
  torch.manual_seed(1234)
  return rearranged


def score(output: torch.Tensor, target: torch.Tensor,
          data: Dict[str, torch.Tensor]) -> Dict[str, float]:
  return {
    "marker": float(data["marker"].sum()),
    "accuracy": float((output.squeeze(-1).round() == target).float().mean()),
  }


@pytest.mark.parametrize("source", [seeded_source, targeted_source])
def test_source_cannot_choose_the_holdout_by_seeding_or_reordering_rows(source):
  rows = 128
  torch.manual_seed(1234)
  predicted_marker = 1000.0 + int(torch.randperm(rows)[-1])
  net = torch.nn.Linear(1, 1)
  with torch.no_grad():
    net.weight.zero_()
    net.bias.zero_()
  plan = ifed.build_train(
    net=net, source=source, target="target", loss=ifed.Loss.mse, shuffle=False,
    strategy=ifed.FedAvg(optimizer=ifed.Optimizer.Sgd(lr=0.0)),
    evaluate=ifed.Evaluate(score, holdout=1.0 / rows),
    metrics=ifed.Metrics().register(avg=["accuracy"], sum=["marker"]),
  )
  store = ifed.LocalDatastore(datasets=[PrivateRows.from_columns(
    marker=[float(1000 + i) for i in range(rows)],
    target=[1.0] * (rows - 1) + [0.0],
  )])
  markers, accuracies = [], []
  for _ in range(8):
    with ifed.submit(plan, store, iterations=1, progress=False, device="cpu") as task:
      state = task.result()
    markers.append(state.metrics.scalars["after_train_marker"])
    accuracies.append(state.metrics.scalars["after_train_accuracy"])
  assert len(set(markers)) > 1
  if source is seeded_source:
    assert any(marker != predicted_marker for marker in markers)
  else:
    assert any(marker != 1000.0 + rows - 1 for marker in markers)
    assert any(accuracy == 0.0 for accuracy in accuracies)
