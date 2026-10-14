"""Native regression: empty sources and holdout partitions must not synthesize rows."""

from typing import Dict

import pytest
import torch
import ifed
from ifed._failures import AgentExecutionError


class HoldoutRows(ifed.Dataset):
  value = ifed.Float()
  target = ifed.Float()


def filtered_source(rows: HoldoutRows) -> Dict[str, torch.Tensor]:
  values = rows.get_float("value").tensor()
  keep = values > 0
  return {"input": values[keep].unsqueeze(1), "target": rows.get_float("target").tensor()[keep]}


def squared_error(output: torch.Tensor, target: torch.Tensor) -> torch.Tensor:
  return (output.squeeze(1) - target).square().mean()


def evaluate(output: torch.Tensor, target: torch.Tensor) -> Dict[str, float]:
  return {"mse": float(squared_error(output, target).item())}


def make_plan():
  return ifed.build_train(
    net=torch.nn.Linear(1, 1), source=filtered_source, target="target",
    loss=squared_error, evaluate=ifed.Evaluate(evaluate, holdout=0.2),
    metrics=ifed.Metrics().register(avg=["mse"]),
  )


@pytest.mark.parametrize("rows_per_agent,reason", [
  (0, "SOURCE_EMPTY"),
  (1, "INSUFFICIENT_ROWS_FOR_HOLDOUT"),
])
def test_holdout_rejects_insufficient_source_rows(rows_per_agent, reason):
  rows = HoldoutRows.from_rows([
    {"value": 1.0 if rows_per_agent else -1.0, "target": 1.0},
  ])
  with ifed.submit(make_plan(), ifed.LocalDatastore(datasets=[rows]), device="cpu") as task:
    with pytest.raises(AgentExecutionError) as caught:
      task.wait()
  assert caught.value.reason == reason
  assert caught.value.stage == "SOURCE_PREPARATION"


@pytest.mark.parametrize("rows_per_agent", [2, 5])
def test_holdout_preserves_nonempty_contributions(rows_per_agent):
  rows = HoldoutRows.from_rows([{"value": 1.0, "target": 1.0}] * rows_per_agent)
  with ifed.submit(make_plan(), ifed.LocalDatastore(datasets=[rows, rows]), device="cpu") as task:
    task.wait()
    result = task.result()
  assert result.metrics.overall("n") == 2 * rows_per_agent
  assert all(torch.isfinite(value).all() for value in result.params.values())
