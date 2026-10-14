"""Native regression: a filtered-out agent must not synthesize a training row."""

from typing import Dict

import pytest
import torch
import ifed


class HoldoutRows(ifed.Dataset):
  value = ifed.Float()
  target = ifed.Float()


def filtered_source(rows: HoldoutRows) -> Dict[str, torch.Tensor]:
  values = rows.get_float("value").tensor()
  keep = values > 0
  return {"x": values[keep].unsqueeze(1), "target": rows.get_float("target").tensor()[keep]}


def squared_error(output: torch.Tensor, target: torch.Tensor) -> torch.Tensor:
  return (output.squeeze(1) - target).square().mean()


def evaluate(output: torch.Tensor, target: torch.Tensor) -> Dict[str, float]:
  return {"mse": float(squared_error(output, target).item())}


@pytest.mark.parametrize("rows_per_agent", [1, 2, 5])
def test_holdout_preserves_empty_agents_and_nonempty_contributions(rows_per_agent):
  plan = ifed.build_train(
    net=torch.nn.Linear(1, 1), source=filtered_source, features=["x"], target="target",
    loss=squared_error, evaluate=ifed.Evaluate(evaluate, holdout=0.2),
    metrics=ifed.Metrics().register_avg("mse"),
  )
  empty = HoldoutRows.from_rows([{"value": -1.0, "target": 1.0}])
  valid = HoldoutRows.from_rows([{"value": 1.0, "target": 1.0}] * rows_per_agent)
  with ifed.submit(plan, ifed.LocalDatastore(datasets=[empty, valid, valid]), iterations=1) as task:
    with pytest.warns(RuntimeWarning, match="skipped 1 of 3 agent results"):
      task.wait()
    result = task.result()
  assert result.metrics.overall("n") == 2 * max(1, int(rows_per_agent * 0.8))
  assert all(torch.isfinite(value).all() for value in result.params.values())
