"""Dataset sources assemble tabular inputs in declaration order."""

from typing import Dict

import pytest
import torch

import ifed


class Table(ifed.Dataset):
  age = ifed.Float()
  target = ifed.Integer()
  coordinates = ifed.Float(2)
  matrix = ifed.Float(2, 2)
  count = ifed.Integer()
  active = ifed.Boolean()


class Identity(torch.nn.Module):
  def forward(self, age: torch.Tensor) -> torch.Tensor:
    return age


class TupleNet(torch.nn.Module):
  def forward(self, unrelated: torch.Tensor):
    return (unrelated, unrelated + 1)


def score(output: torch.Tensor, target: torch.Tensor) -> Dict[str, float]:
  return {"mean": float(output.mean())}


def build(flow, source=Table, net=None, **kwargs):
  args = dict(net=Identity() if net is None else net, source=source, **kwargs)
  if flow == "train":
    return ifed.build_train(**args, loss=ifed.Loss.mse)
  return ifed.build_evaluate(
    **args, evaluate=score, metrics=ifed.Metrics().register(avg=["mean"]),
  )


def columns(rows=2):
  return {
    "active": torch.tensor([True, False])[:rows],
    "count": torch.tensor([8, 18])[:rows],
    "matrix": torch.tensor([[[4, 5], [6, 7]], [[14, 15], [16, 17]]])[:rows],
    "coordinates": torch.tensor([[2, 3], [12, 13]])[:rows],
    "target": torch.tensor([99, 98])[:rows],
    "age": torch.tensor([1.0, 11.0])[:rows],
  }


@pytest.mark.parametrize("flow", ["train", "evaluate"])
@pytest.mark.parametrize("traced", [False, True])
@pytest.mark.parametrize("rows", [0, 2])
def test_tabular_order_flattening_dtype_and_target_exclusion(flow, traced, rows):
  net = torch.jit.trace(TupleNet(), (torch.ones(2, 9),)) if traced else Identity()
  model = torch.jit.script(build(flow, net=net).model())
  data = columns(rows)
  expected = torch.tensor([[1, 2, 3, 4, 5, 6, 7, 8, 1],
                           [11, 12, 13, 14, 15, 16, 17, 18, 0]], dtype=torch.float32)[:rows]
  actual = model(data)
  torch.testing.assert_close(actual, expected)
  assert data["target"].dtype == torch.int64
  assert data["matrix"].shape == (rows, 2, 2)


@pytest.mark.parametrize("flow", ["train", "evaluate"])
def test_string_features_are_rejected_by_name(flow):
  class TextTable(ifed.Dataset):
    age = ifed.Float()
    description = ifed.String()
    target = ifed.Integer()

  with pytest.raises(ValueError, match="string.*description.*Source"):
    build(flow, source=TextTable)


@pytest.mark.parametrize("flow", ["train", "evaluate"])
def test_a_string_target_requires_preprocessing(flow):
  class TextTarget(ifed.Dataset):
    age = ifed.Float()
    target = ifed.String()

  with pytest.raises(ValueError, match="string field"):
    build(flow, source=TextTarget)


@pytest.mark.parametrize("flow", ["train", "evaluate"])
def test_dataset_with_only_a_target_has_no_features(flow):
  class OnlyTarget(ifed.Dataset):
    target = ifed.Integer()

  with pytest.raises(ValueError, match="no.*feature"):
    build(flow, source=OnlyTarget)


@pytest.mark.parametrize("flow", ["train", "evaluate"])
def test_dataset_shortcut_requires_one_network_argument(flow):
  class Multi(torch.nn.Module):
    def forward(self, age: torch.Tensor, count: torch.Tensor) -> torch.Tensor:
      return age + count

  with pytest.raises(ValueError, match="one.*argument.*Source"):
    build(flow, net=Multi())


@pytest.mark.parametrize("flow", ["train", "evaluate"])
def test_explicit_target_is_excluded_from_the_matrix(flow):
  class Renamed(ifed.Dataset):
    label = ifed.Integer()
    first = ifed.Float()
    second = ifed.Float()

  model = torch.jit.script(build(flow, source=Renamed, target="label").model())
  torch.testing.assert_close(
    model({"first": torch.tensor([2.0]), "label": torch.tensor([99]), "second": torch.tensor([3])}),
    torch.tensor([[2.0, 3.0]]),
  )


@pytest.mark.parametrize("flow", ["train", "evaluate"])
def test_tabular_dataset_runs_through_native_bridge(flow):
  net = torch.nn.Linear(9, 1)
  with torch.no_grad():
    net.weight.fill_(1.0)
    net.bias.zero_()
  plan = build(flow, net=net, batch_size=None)
  data = Table.from_rows([
    {"age": 1.0, "target": 3, "coordinates": [2.0, 3.0],
     "matrix": [[4.0, 5.0], [6.0, 7.0]], "count": 8, "active": True},
  ])
  with ifed.submit(plan, ifed.LocalDatastore(datasets=[data])) as task:
    task.wait()
    result = task.result()
  if flow == "train":
    assert result.metrics.scalars["loss"] == pytest.approx((37.0 - 3.0) ** 2)
  else:
    assert result.metrics.scalars["mean"] == pytest.approx(37.0)
