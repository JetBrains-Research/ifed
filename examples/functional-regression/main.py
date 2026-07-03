"""
Functional Linear Regression — Interactive Federated Task
==========================================================
The same Iris regression as ``examples/pytorch-regression``, driven through
the interactive-task API: the training loop runs *here*, and each
``task.run_iteration`` executes one federated round (prepare → federate →
aggregate → finalize) on the platform.

- The model is built from a **functional loss** (``ifed.FunctionalModel``):
  parameters are explicit, agents run standard FedSGD gradients through the
  compiled TorchScript plan.
- The four server callbacks travel **cloudpickled**. The custom ``aggregate``
  clips each client's gradient before summation (per-client clipping — where
  a DP library like opaque plugs in); noise and the optimizer step stay in
  this local loop.

Run in-process (no services, default)::

    uv run python main.py

Run against a live stack (docker-compose + agents holding Iris data)::

    uv run python main.py --endpoint http://localhost:55004 --population /hive
"""

import argparse
from typing import Dict, List, NamedTuple

import torch

import ifed
from ifed import Float
from ifed_client import AgentState, Client, LocalClient, RoundInput, RoundMarker


class Iris(ifed.Dataset):
  sepal_length = Float()
  sepal_width = Float()
  petal_length = Float()
  petal_width = Float()
  species = Float()


def loss_fn(params: Dict[str, torch.Tensor], data: Dict[str, torch.Tensor]) -> torch.Tensor:
  """Predict sepal_width from sepal_length — written like central opaque:
  explicit params in, scalar loss out."""
  pred = data["sepal_length"].unsqueeze(1) @ params["w"] + params["b"]
  return ((pred.squeeze(-1) - data["sepal_width"]) ** 2).mean()


class ClippedGrads(NamedTuple):
  grads: Dict[str, torch.Tensor]
  count: int


CLIPPING_NORM = 1.0


def aggregate(states: List[AgentState]) -> ClippedGrads:
  """Runs on the (trusted) server: clip each CLIENT's gradient contribution
  to CLIPPING_NORM, then sum. The result's L2 sensitivity to any one client
  is bounded by CLIPPING_NORM — the contract a central-DP noise mechanism
  needs. This is the seam where opaque's federated clipped_grad will live."""
  total: Dict[str, torch.Tensor] = {}
  for state in states:
    flat = torch.cat([g.flatten() for g in state.params.values()])
    scale = min(1.0, CLIPPING_NORM / (float(flat.norm()) + 1e-12))
    for key, grad in state.params.items():
      clipped = grad * scale
      total[key] = total[key] + clipped if key in total else clipped
  return ClippedGrads(grads=total, count=len(states))


def finalize(aggr: ClippedGrads, marker: RoundMarker) -> ClippedGrads:
  return aggr


def make_iris(offset: float):
  return [
    {
      "sepal_length": torch.tensor(5.0 + 0.2 * i + offset),
      "sepal_width": torch.tensor(3.0 + 0.1 * i),
      "petal_length": torch.tensor(1.5),
      "petal_width": torch.tensor(0.2),
      "species": torch.tensor(0.0),
    }
    for i in range(10)
  ]


def main():
  parser = argparse.ArgumentParser()
  parser.add_argument("--endpoint", help="driver URL; omit to simulate in-process")
  parser.add_argument("--population", default="/hive")
  parser.add_argument("--cardinality", type=int, default=2)
  parser.add_argument("--rounds", type=int, default=30)
  parser.add_argument("--lr", type=float, default=0.02)
  parser.add_argument("--noise", type=float, default=0.0, help="stddev of Gaussian noise added locally")
  args = parser.parse_args()

  model = ifed.FunctionalModel(
    loss_fn,
    params={"w": torch.zeros(1, 1), "b": torch.zeros(1)},
    data=Iris,
    batch_size=32,
  )

  if args.endpoint:
    client = Client(args.endpoint)
  else:
    client = LocalClient(datasets=[{"Iris": make_iris(0.0)}, {"Iris": make_iris(1.0)}])

  params = {"w": torch.zeros(1, 1), "b": torch.zeros(1)}
  generator = torch.Generator().manual_seed(42)

  with client.create_task(
    model,
    population=args.population,
    cardinality=args.cardinality,
    iterations=args.rounds,
    aggregate=aggregate,
    finalize=finalize,
  ) as task:
    print(f"task: {task.task_id}")
    for step in range(args.rounds):
      out = task.run_iteration(RoundInput(params=params))     # ← one federated round
      # everything below is local: noise (central DP would calibrate it to
      # CLIPPING_NORM) and the parameter update
      params = {
        key: params[key]
        - args.lr * (grad + args.noise * torch.randn(grad.shape, generator=generator)) / out.count
        for key, grad in out.grads.items()
      }
      if step % 5 == 0 or step == args.rounds - 1:
        x = torch.stack([r["sepal_length"] for r in make_iris(0.0) + make_iris(1.0)])
        y = torch.stack([r["sepal_width"] for r in make_iris(0.0) + make_iris(1.0)])
        loss = loss_fn(params, {"sepal_length": x, "sepal_width": y})
        print(f"round {step + 1:3d}  loss={float(loss):.4f}  w={float(params['w']):.3f}  b={float(params['b']):.3f}")

  print("done")


if __name__ == "__main__":
  main()
