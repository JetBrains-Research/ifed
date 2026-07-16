"""Unbounded interactive task — train until converged, then finish
=====================================================================
The same Iris functional regression as ``examples/functional-regression``, but
the task is **unbounded**: ``Task(iterations=None, interactive=True)``. The
platform never counts down a fixed number of rounds — the researcher's local
loop decides when it is done and finishes the task explicitly with
``run.complete()``.

This is the shape a real training run wants when the stopping criterion is a
metric (convergence, a validation plateau, a wall-clock budget) rather than a
round count known in advance:

- **``iterations=None``** — an open-ended interactive task. Each
  ``run.iterate(state).result()`` is one federated round; there is no upper
  bound and no "iteration 7/30" progress. The task lives until you complete it.
- **``idle_deadline``** — the only guard against an abandoned unbounded task.
  If the researcher's loop stalls (crashes, hangs) and stops submitting round
  input for longer than ``idle_deadline`` seconds, the platform fails the task
  on its own instead of holding agents forever. Time spent inside a round does
  not count — only the gap between rounds.
- **``run.complete()``** — the terminal transition. It drains any in-flight
  round and moves the task to ``SUCCEEDED``. It is idempotent and is called for
  you if you use the ``Run`` as a context manager.

Run it exactly like the bounded example — as an explicit local simulation, or
supervised by ``ifed run`` which injects the endpoint::

    uv run python main.py                       # explicit ifed.Simulation
    ifed run main.py --                          # supervised by the runner

Or against a live deployment (agents already hold Iris data)::

    uv run python main.py --endpoint http://localhost:55004 --population /hive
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
  parser.add_argument("--lr", type=float, default=0.02)
  parser.add_argument("--tol", type=float, default=1e-5,
                      help="stop once the loss improves by less than this between rounds")
  parser.add_argument("--max-rounds", type=int, default=500,
                      help="safety cap so a non-converging run still terminates")
  parser.add_argument("--idle-deadline", type=int, default=120,
                      help="seconds the platform waits between rounds before failing the task")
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
    iterations=None,               # unbounded: no fixed round count
    interactive=True,
    idle_deadline=args.idle_deadline,
  )

  params = {"w": torch.zeros(1, 1), "b": torch.zeros(1)}
  eval_x, eval_y = load_eval_data()

  endpoint = args.endpoint or os.environ.get("IFED_SERVER")
  with contextlib.ExitStack() as stack:
    if endpoint:
      client = stack.enter_context(ifed.Client(server=endpoint))
    else:
      sim = stack.enter_context(ifed.Simulation(_simulation_groups(args.population, args.cardinality)))
      client = sim.client()

    # `with run:` completes the task on a clean exit and cancels it on an
    # exception — so an unbounded task never leaks even if the loop raises.
    with client.create_task(task) as run:
      print(f"task {run.task_id} (unbounded)")
      previous = float("inf")
      step = 0
      while step < args.max_rounds:
        out = run.iterate(ifed.ModelState(params=params)).result()
        params = {
          key: params[key] - args.lr * grad / out.count
          for key, grad in out.grads.items()
        }
        value = float(loss(params, {"sepal_length": eval_x, "sepal_width": eval_y}))
        step += 1
        if step % 5 == 0:
          print(f"round {step:3d}  loss={value:.6f}  w={float(params['w']):.3f}  b={float(params['b']):.3f}")
        if previous - value < args.tol:
          print(f"converged after {step} rounds (Δloss < {args.tol})")
          break
        previous = value
      else:
        print(f"hit the {args.max_rounds}-round safety cap without converging")
      # Leaving the `with run:` block calls run.complete() for us.

  print("done")


if __name__ == "__main__":
  main()
