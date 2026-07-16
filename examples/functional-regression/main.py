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

Run as an explicit local simulation (a real IFED stack, no services), or wrapped
by ``ifed run`` which injects the endpoint::

    uv run python main.py                       # explicit ifed.Simulation
    ifed run main.py                            # supervised by the runner

Run against a live deployment (agents already hold Iris data)::

    uv run python main.py --endpoint http://localhost:15004 --population /hive
"""

import argparse
import contextlib
import os
from pathlib import Path
from typing import Dict

import torch
import yaml

import ifed

HERE = Path(__file__).parent
DATASETS = str(HERE / "datasets.yaml")


def _simulation_groups(population: str, cardinality: int):
  """Build a typed simulation from the local Iris dataset spec."""
  with open(DATASETS) as f:
    spec = yaml.safe_load(f)[0]
  dataset = ifed.InlineRecords(spec["name"], spec["schema"], spec["values"])
  return [ifed.AgentGroup([dataset], instances=cardinality, population=population, split=True)]


class Iris(ifed.Dataset):
  sepal_length = ifed.Float()
  sepal_width = ifed.Float()
  petal_length = ifed.Float()
  petal_width = ifed.Float()
  species = ifed.Float()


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
  plan = ifed.pytorch.compile(model)
  task = ifed.Task(
    plan=plan,
    population=ifed.Population(name=args.population, cardinality=args.cardinality),
    policy=ifed.ComputationPolicy(),
    iterations=args.rounds,
    interactive=True,
  )

  params = {"w": torch.zeros(1, 1), "b": torch.zeros(1)}
  eval_x, eval_y = load_eval_data()

  # An endpoint (flag, IFED_SERVER, or injected by `ifed run`) connects to a live
  # deployment; otherwise start an explicit local simulation over the Iris data.
  endpoint = args.endpoint or os.environ.get("IFED_SERVER")
  with contextlib.ExitStack() as stack:
    if endpoint:
      client = stack.enter_context(ifed.Client(server=endpoint))
    else:
      sim = stack.enter_context(ifed.Simulation(_simulation_groups(args.population, args.cardinality)))
      client = sim.client()

    run = client.create_task(task)
    print(f"task {run.task_id}")
    for step in range(args.rounds):
      out = run.iterate(ifed.ModelState(params=params)).result()
      params = {
        key: params[key] - args.lr * grad / out.count
        for key, grad in out.grads.items()
      }
      if step % 5 == 0 or step == args.rounds - 1:
        value = loss(params, {"sepal_length": eval_x, "sepal_width": eval_y})
        print(f"round {step + 1:3d}  loss={float(value):.4f}  w={float(params['w']):.3f}  b={float(params['b']):.3f}")
    run.complete()

  print("done")


if __name__ == "__main__":
  main()
