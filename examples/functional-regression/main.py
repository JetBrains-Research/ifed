"""Functional Linear Regression — an IFED interactive task
=============================================================
The same Iris regression as ``examples/pytorch-regression``, driven from a
local loop. The PyTorch plan compiles once; one interactive task then runs one
federated iteration for every locally owned model state.

- The model is built from a **functional loss** (``ifed.FunctionalModel``):
  parameters are explicit, and agents run standard FedSGD gradients through
  the compiled TorchScript plan.
- IFED's default callbacks broadcast model parameters and sum gradients. The
  local loop applies an ordinary SGD update after every round.

Run as a local simulation (a real IFED stack the client spins up from
``simulation.yaml``, no services)::

    uv run python main.py                       # discovers simulation.yaml

Run against a live deployment (agents already hold Iris data)::

    uv run python main.py --endpoint http://localhost:15004 --population /hive
"""

import argparse
from pathlib import Path
from typing import Dict

import torch
import yaml

import ifed
from ifed import Float
from ifed_client import Client, ComputationPolicy, ModelState, Population, Task, pytorch

HERE = Path(__file__).parent
DATASETS = str(HERE / "datasets.yaml")


class Iris(ifed.Dataset):
  sepal_length = Float()
  sepal_width = Float()
  petal_length = Float()
  petal_width = Float()
  species = Float()


def loss(params: Dict[str, torch.Tensor], data: Dict[str, torch.Tensor]) -> torch.Tensor:
  """Predict sepal_width from sepal_length with explicit model parameters."""
  pred = data["sepal_length"].unsqueeze(1) @ params["w"] + params["b"]
  return ((pred.squeeze(-1) - data["sepal_width"]) ** 2).mean()


def load_eval_data():
  """Stack the datasets.yaml rows for a local loss readout."""
  with open(DATASETS) as f:
    rows = yaml.safe_load(f)[0]["values"]
  x = torch.tensor([float(r["sepal_length"]) for r in rows])
  y = torch.tensor([float(r["sepal_width"]) for r in rows])
  return x, y


def main():
  parser = argparse.ArgumentParser()
  parser.add_argument("--endpoint", help="driver URL; omit to run a local simulation")
  parser.add_argument("--population", default="/hive")
  parser.add_argument("--cardinality", type=int, default=2)
  parser.add_argument("--rounds", type=int, default=30)
  parser.add_argument("--lr", type=float, default=0.02)
  args = parser.parse_args()

  model = ifed.FunctionalModel(
    loss=loss,
    params={"w": torch.zeros(1, 1), "b": torch.zeros(1)},
    data=Iris,
    batch_size=32,
  )
  plan = pytorch.compile(model)
  task = Task(
    plan=plan,
    population=Population(name=args.population, cardinality=args.cardinality),
    policy=ComputationPolicy(),
    iterations=args.rounds,
    interactive=True,
  )

  params = {"w": torch.zeros(1, 1), "b": torch.zeros(1)}
  eval_x, eval_y = load_eval_data()

  # Without --endpoint or IFED_SERVER, Client discovers simulation.yaml.
  # With either, it uses a live deployment whose agents already hold the data.
  with Client(server=args.endpoint) as client:
    run = client.create_task(task)
    print(f"task {run.task_id}")
    for step in range(args.rounds):
      out = run.iterate(ModelState(params=params)).result()
      params = {
        key: params[key] - args.lr * grad / out.count
        for key, grad in out.grads.items()
      }
      if step % 5 == 0 or step == args.rounds - 1:
        value = loss(params, {"sepal_length": eval_x, "sepal_width": eval_y})
        print(f"round {step + 1:3d}  loss={float(value):.4f}  w={float(params['w']):.3f}  b={float(params['b']):.3f}")

  print("done")


if __name__ == "__main__":
  main()
