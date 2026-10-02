import pytest
import torch
from torch import nn

import ifed


class Samples(ifed.Dataset):
  input = ifed.Float()
  target = ifed.Float()


def rows(data: Samples) -> ifed.Rows:
  return {"input": data.input.tensor().unsqueeze(1), "target": data.target.tensor()}


class SharedNet(nn.Module):
  def __init__(self, sharing="parameter"):
    super().__init__()
    self.enc = nn.Linear(1, 1, bias=False)
    self.dec = nn.Linear(1, 1, bias=False)
    with torch.no_grad():
      self.enc.weight.fill_(1.0)
      self.dec.weight.fill_(1.0)
    if sharing == "parameter":
      self.dec.weight = self.enc.weight
    elif sharing == "module":
      self.dec = self.enc
    elif sharing == "parent":
      self.weight = self.enc.weight
      self.dec.weight = self.weight
    elif sharing == "storage":
      self.dec.weight = nn.Parameter(self.enc.weight.detach())
    self.frozen = nn.Parameter(torch.tensor([3.0]), requires_grad=False)

  def forward(self, input: torch.Tensor) -> torch.Tensor:
    return self.dec(self.enc(input))


def _strategy(kind):
  if kind == "fedsgd":
    return ifed.FedSgd(lr=0.025)
  optimizer = ifed.Optimizer.Sgd(lr=0.025, momentum=0.4) if kind == "sgd" else ifed.Optimizer.Adam(lr=0.025)
  return ifed.FedAvg(optimizer=optimizer)


def _reference(sharing, kind, device, rounds):
  net = SharedNet(sharing).to(device)
  inputs = torch.tensor([[0.5], [1.0], [1.5]], device=device)
  targets = torch.tensor([[0.0], [0.2], [0.4]], device=device)
  for _ in range(rounds):
    params = [p for p in net.parameters() if p.requires_grad]
    if kind == "adam":
      optimizer = torch.optim.Adam(params, lr=0.025)
    else:
      optimizer = torch.optim.SGD(params, lr=0.025, momentum=0.4 if kind == "sgd" else 0)
    step = len(inputs) if kind == "fedsgd" else 2
    for start in range(0, len(inputs), step):
      optimizer.zero_grad()
      loss = (net(inputs[start:start + step]) - targets[start:start + step]).square().mean()
      loss.backward()
      if kind == "fedsgd":
        # FedSGD updates independent server tensors before loading the next round.
        updated = [(p, p.detach() - 0.025 * p.grad) for p in params]
        with torch.no_grad():
          for p, value in updated:
            p.copy_(value)
      else:
        optimizer.step()
  return net


def _compare(sharing, kind, traced=False, device="cpu"):
  net = SharedNet(sharing)
  if traced:
    net = torch.jit.trace(net, torch.ones(2, 1))
  plan = ifed.build_train(net=net, source=rows, loss=ifed.Loss.mse,
                          batch_size=2, shuffle=False, strategy=_strategy(kind))
  canonical = {name for name, p in net.named_parameters() if p.requires_grad}
  assert set(plan.init_state.params) == canonical
  data = Samples.from_columns(input=[0.5, 1.0, 1.5], target=[0.0, 0.2, 0.4])
  with ifed.submit(plan, ifed.LocalDatastore(datasets=[data]),
                   iterations=3, progress=False, device=device) as task:
    state = task.result()
  expected = _reference(sharing, kind, device, rounds=3)
  assert state.round == 3
  assert set(state.params) == canonical
  for name, parameter in expected.named_parameters():
    if parameter.requires_grad:
      torch.testing.assert_close(state.params[name].cpu(), parameter.detach().cpu(), rtol=2e-5, atol=1e-6)
  with torch.no_grad():
    x = torch.tensor([[0.5], [1.0], [1.5]], device=device)
    y = torch.tensor([[0.0], [0.2], [0.4]], device=device)
    expected_loss = float((expected(x) - y).square().mean())
  assert plan.loss(state.params, data, device=device) == pytest.approx(expected_loss, rel=2e-5, abs=1e-6)


@pytest.mark.parametrize("sharing", ["parameter", "module", "parent", "independent", "storage"])
@pytest.mark.parametrize("kind", ["sgd", "adam", "fedsgd"])
@pytest.mark.parametrize("traced", [False, True])
def test_parameter_identity_matches_pytorch_across_rounds(sharing, kind, traced):
  _compare(sharing, kind, traced)


@pytest.mark.parametrize("device", [
  pytest.param("mps", marks=pytest.mark.skipif(not torch.backends.mps.is_available(), reason="MPS unavailable")),
  pytest.param("cuda", marks=pytest.mark.skipif(not torch.cuda.is_available(), reason="CUDA unavailable")),
])
@pytest.mark.parametrize("sharing", ["parameter", "parent"])
@pytest.mark.parametrize("kind", ["sgd", "fedsgd"])
def test_device_transfer_preserves_tied_parameters(device, sharing, kind):
  _compare(sharing, kind, device=device)
