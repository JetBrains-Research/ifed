from pathlib import Path

import torch
from torch import nn
import ifed


class Iris(ifed.Dataset):
  sepal_length = ifed.Float()
  sepal_width = ifed.Float()
  petal_length = ifed.Float()
  petal_width = ifed.Float()
  species = ifed.Integer()


def source(data: Iris) -> ifed.Rows:
  x = torch.stack([data.sepal_length.tensor(), data.sepal_width.tensor(),
                   data.petal_length.tensor(), data.petal_width.tensor()], dim=1) / 8.0
  return {"x": x, "label": (data.species.tensor() == 2).long()}


class Policy(nn.Module):
  def __init__(self):
    super().__init__()
    torch.manual_seed(42)
    self.policy = nn.Linear(4, 2)
    self.reference = nn.Linear(4, 2)
    self.reference.load_state_dict(self.policy.state_dict())
    self.reference.requires_grad_(False)

  def forward(self, x: torch.Tensor) -> torch.Tensor:
    return torch.cat([self.policy(x).log_softmax(-1), self.reference(x).log_softmax(-1)], dim=1)


def dpo(output: ifed.Output, target: ifed.Target) -> torch.Tensor:
  chosen = target.long().unsqueeze(1)
  rejected = 1 - chosen
  rewards = 0.1 * (output[:, :2] - output[:, 2:])
  margin = rewards.gather(1, chosen) - rewards.gather(1, rejected)
  return -torch.nn.functional.logsigmoid(margin).mean()


def drpo(output: ifed.Output, target: ifed.Target) -> torch.Tensor:
  policy, reference = output[:, :2], output[:, 2:]
  reward_loss = -policy.gather(1, target.long().unsqueeze(1)).mean()
  kl = (policy.exp() * (policy - reference)).sum(-1).mean()
  return reward_loss + 0.01 * kl


def run_preferences(args):
  if args.ifed.datastore.server is None:
    iris = Iris.from_parquet(Path(__file__).with_name("iris.parquet"))
    store = ifed.LocalDatastore(datasets=[iris] * args.ifed.datastore.cardinality)
  else:
    store = ifed.FederatedDatastore(**args.ifed.datastore)
  for objective in (dpo, drpo):
    net = Policy()
    frozen = {name: value.clone() for name, value in net.reference.state_dict().items()}
    plan = ifed.build_train(net=net, source=source, target="label", loss=objective,
      strategy=ifed.FedAvg(optimizer=ifed.Optimizer.AdamW(lr=0.01), local_epochs=2))
    with ifed.submit(plan, store, **(args.ifed.submit | {"attach_to": None})) as task:
      result = task.result()
    assert result.round == args.ifed.submit.iterations and result.params
    assert all(name.startswith("policy.") for name in result.params)
    net.load_state_dict(result.params, strict=False)
    assert all(torch.equal(value, frozen[name]) for name, value in net.reference.state_dict().items())
    print(objective.__name__, result.metrics.overall("loss"))
