"""FedSGD averages training-row gradients independently of batch partitioning."""

from typing import Dict

import pytest
import torch

import ifed


class Samples(ifed.Dataset):
  input = ifed.Float()
  target = ifed.Float()
  keep = ifed.Boolean()


def rows(data: Samples) -> ifed.Rows:
  return {"input": data.input.tensor().unsqueeze(1), "target": data.target.tensor()}


def filtered_rows(data: Samples) -> ifed.Rows:
  keep = data.keep.tensor()
  return {"input": data.input.tensor()[keep].unsqueeze(1), "target": data.target.tensor()[keep]}


def score(output: torch.Tensor, target: torch.Tensor) -> Dict[str, float]:
  return {"mse": float((output.squeeze(-1) - target).square().mean())}


def _data(inputs, targets, keep=None):
  return Samples.from_columns(input=inputs, target=targets,
                              keep=[True] * len(inputs) if keep is None else keep)


def _plan(batch_size, *, weighted=False, source=rows, evaluate=None, strategy=None):
  net = torch.nn.Linear(1, 1, bias=False)
  with torch.no_grad():
    net.weight.zero_()
  return ifed.build_train(
    net=net, source=source, loss=ifed.Loss.mse, batch_size=batch_size, shuffle=False,
    strategy=ifed.FedSgd(lr=0.1, weighted=weighted) if strategy is None else strategy,
    evaluate=evaluate, metrics=ifed.Metrics().register(avg=["mse"]) if evaluate else None,
  )


def _run(plan, datasets, iterations=1, *, device="auto"):
  with ifed.submit(plan, ifed.LocalDatastore(datasets=datasets),
                   iterations=iterations, progress=False, device=device) as task:
    return task.result()


@pytest.mark.parametrize("batch_size", [None, 2, 1])
def test_identical_rows_take_one_mean_gradient_step(batch_size):
  state = _run(_plan(batch_size), [_data([1.0] * 4, [1.0] * 4)])
  assert state.params["weight"].item() == pytest.approx(0.2)
  assert state.metrics.scalars["n"] == 4
  assert state.metrics.scalars["loss"] == pytest.approx(1.0)


@pytest.mark.parametrize("batch_size", [None, 1, 2, 4])
@pytest.mark.parametrize("weighted", [False, True])
def test_unequal_agents_and_partial_batches_match_full_dataset_gradients(batch_size, weighted):
  shards = [([1.0, 2.0, 3.0], [3.0, -1.0, 2.0]),
            ([1.0, 2.0, 1.0, 2.0, 1.0], [0.0, 2.0, -1.0, 4.0, 3.0])]
  expected = torch.tensor(0.0, requires_grad=True)
  for _ in range(2):
    losses = [(expected * torch.tensor(x) - torch.tensor(y)).square().mean() for x, y in shards]
    gradients = [torch.autograd.grad(loss, expected)[0] for loss in losses]
    weights = [len(x) if weighted else 1 for x, _ in shards]
    gradient = sum(g * n for g, n in zip(gradients, weights)) / sum(weights)
    expected_loss = sum(loss.item() * len(x) for loss, (x, _) in zip(losses, shards)) / 8
    expected = (expected - 0.1 * gradient).detach().requires_grad_()

  plan = _plan(batch_size, weighted=weighted)
  data = [_data(x, y) for x, y in shards]
  state = _run(plan, data, iterations=2)
  assert state.params["weight"].item() == pytest.approx(expected.item(), abs=1e-6)
  assert state.metrics.scalars["n"] == 8
  assert state.metrics.scalars["loss"] == pytest.approx(expected_loss)
  x, y = shards[0]
  local_loss = (expected.detach() * torch.tensor(x) - torch.tensor(y)).square().mean().item()
  assert plan.loss(state.params, data[0], batch_size=2) == pytest.approx(local_loss)


@pytest.mark.parametrize("weighted", [False, True])
def test_filtered_rows_do_not_count_toward_gradient_weight(weighted):
  data = [_data([1.0] * 5, [1.0, 100.0, 100.0, 100.0, 100.0], [True, False, False, False, False]),
          _data([1.0] * 3, [3.0] * 3)]
  state = _run(_plan(2, weighted=weighted, source=filtered_rows), data)
  assert state.params["weight"].item() == pytest.approx(0.5 if weighted else 0.4)
  assert state.metrics.scalars["n"] == 4
  assert state.metrics.scalars["loss"] == pytest.approx(7.0)


@pytest.mark.parametrize("batch_size", [None, 2])
@pytest.mark.parametrize("weighted", [False, True])
def test_holdout_rows_do_not_count_toward_gradient_weight(batch_size, weighted):
  plan = _plan(batch_size, weighted=weighted, evaluate=ifed.Evaluate(
    score, holdout=0.25, at=ifed.EvalStage.BEFORE_TRAIN | ifed.EvalStage.AFTER_TRAIN,
  ))
  state = _run(plan, [_data([1.0] * 3, [1.0] * 3), _data([1.0] * 5, [3.0] * 5)])
  assert state.params["weight"].item() == pytest.approx(0.44 if weighted else 0.4)
  assert state.metrics.scalars["n"] == 5
  assert state.metrics.scalars["loss"] == pytest.approx(5.8)


def test_gradient_normalization_follows_optimizer_configuration():
  plan = _plan(2, strategy=ifed.FedAvg(optimizer=None))
  state = _run(plan, [_data([1.0] * 5, [1.0] * 5)])
  assert state.params["weight"].item() == pytest.approx(-2.0)


def test_fedavg_still_steps_on_batch_means_and_counts_the_input_once():
  plan = _plan(2, strategy=ifed.FedAvg(optimizer=ifed.Optimizer.Sgd(lr=0.1), local_epochs=2))
  state = _run(plan, [_data([1.0] * 4, [1.0] * 4)])
  assert state.params["weight"].item() == pytest.approx(1 - 0.8 ** 4)
  assert state.metrics.scalars["n"] == 4
  assert state.metrics.scalars["loss"] == pytest.approx(sum(0.8 ** (2 * i) for i in range(4)) / 4)


class BranchNet(torch.nn.Module):
  def __init__(self):
    super().__init__()
    self.positive = torch.nn.Linear(1, 1, bias=False)
    self.negative = torch.nn.Linear(1, 1, bias=False)
    self.unused = torch.nn.Parameter(torch.full((2, 3), 1.25, dtype=torch.float64))
    self.frozen = torch.nn.Parameter(torch.ones(1), requires_grad=False)
    with torch.no_grad():
      self.positive.weight.zero_()
      self.negative.weight.zero_()

  def forward(self, input: torch.Tensor) -> torch.Tensor:
    if bool((input > 0).all()):
      return self.positive(input)
    return self.negative(input)


@pytest.mark.parametrize("weighted", [False, True])
@pytest.mark.parametrize("mixed_batches", [False, True])
def test_unused_branch_gradients_keep_the_full_agent_weight(weighted, mixed_batches):
  shards = [([1.0, 1.0], [1.0, 1.0]), ([-1.0] * 3, [2.0] * 3)]
  if mixed_batches:
    shards.append(([1.0, 1.0, -1.0, -1.0, 1.0], [1.0, 1.0, 2.0, 2.0, 1.0]))
  reference = BranchNet()
  parameters = [(name, value) for name, value in reference.named_parameters() if value.requires_grad]
  for _ in range(2):
    updates = []
    for inputs, targets in shards:
      reference.zero_grad(set_to_none=True)
      x, target = torch.tensor(inputs).unsqueeze(1), torch.tensor(targets)
      for start in range(0, len(inputs), 2):
        loss = (reference(x[start:start + 2]).squeeze(-1) - target[start:start + 2]).square().sum()
        loss.backward()
      updates.append({name: torch.zeros_like(value) if value.grad is None else value.grad.detach().clone() / len(inputs)
                      for name, value in parameters})
    weights = [len(inputs) if weighted else 1 for inputs, _ in shards]
    with torch.no_grad():
      for name, value in parameters:
        value -= 0.1 * sum(update[name] * weight for update, weight in zip(updates, weights)) / sum(weights)

  plan = ifed.build_train(net=BranchNet(), source=rows, loss=ifed.Loss.mse, batch_size=2,
                          shuffle=False, strategy=ifed.FedSgd(lr=0.1, weighted=weighted))
  state = _run(plan, [_data(inputs, targets) for inputs, targets in shards], iterations=2, device="cpu")
  assert set(state.params) == {name for name, _ in parameters}
  for name, expected in parameters:
    torch.testing.assert_close(state.params[name], expected.detach())
  assert state.metrics.scalars["n"] == sum(len(inputs) for inputs, _ in shards)
