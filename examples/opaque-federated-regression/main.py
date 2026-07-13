"""DP federated linear regression — the central opaque loop, federated
=====================================================================
The same Iris regression as ``examples/functional-regression``, written as the
**central opaque DP-SGD loop** with the data primitives swapped for their
federated twins (``opaque.federated``): the dataset becomes a population, the
sampler a min-separation cohort sampler, the batch a symbolic cohort, and
``clipped_grad`` clips per **client** on IFED. Noise, the optimizer step, and
accounting are the unchanged central chain, running right here.

One ``clipped_grad`` factory = ONE interactive IFED task; each loop iteration
executes one federated round of it (agent-side min-separation spans the run).

Run as a local simulation (a real IFED stack the client spins up, no services)::

    uv run python main.py                       # datasets from datasets.yaml

Run against a live deployment (agents already hold Iris data)::

    uv run python main.py --endpoint http://localhost:15004 --population /hive
"""

import argparse
from pathlib import Path
from typing import Dict

import torch
import torchopt
import yaml

import ifed
import opaque.federated as fed
from ifed import Float
from ifed_client import Client
from opaque.dpsgd.noise import gaussian_noise
from opaque.optimizers import sgd
from opaque.random import key

HERE = Path(__file__).parent
DATASETS = str(HERE / "datasets.yaml")


class Iris(ifed.Dataset):
  sepal_length = Float()
  sepal_width = Float()
  petal_length = Float()
  petal_width = Float()
  species = Float()


def loss_fn(params: Dict[str, torch.Tensor], data: Dict[str, torch.Tensor]) -> torch.Tensor:
  """Predict sepal_width from sepal_length — explicit params in, scalar loss out."""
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
  parser.add_argument("--rounds", type=int, default=30)
  parser.add_argument("--cohort", type=int, default=2, help="clients per round (exact)")
  parser.add_argument("--bands", type=int, default=1, help="min-separation b (1 = none)")
  parser.add_argument("--clip", type=float, default=1.0, help="per-client L2 clipping norm C")
  parser.add_argument("--sigma", type=float, default=0.1, help="noise multiplier")
  parser.add_argument("--lr", type=float, default=0.5)
  args = parser.parse_args()

  params = {"w": torch.zeros(1, 1), "b": torch.zeros(1)}
  eval_x, eval_y = load_eval_data()

  # The federated data primitives — twins of dataset / sampler / loader.
  population = ifed.Population(args.population, datasets=[Iris])
  sampler = fed.MinSepSampler(population, batch_size=args.cohort, bands=args.bands)
  loader = fed.DataLoader(population, batch_sampler=sampler, rounds=args.rounds)

  # No endpoint -> a local simulation the client spins up from datasets.yaml.
  # With an endpoint -> a live deployment whose agents already hold the data.
  with Client(server=args.endpoint or None,
              datasets=None if args.endpoint else DATASETS,
              agents=None if args.endpoint else max(2, args.cohort)) as client:
    # Compile ONCE (eager); per-client clipping ships as the pickled aggregate.
    grad_fn, clip_state = fed.clipped_grad(
      loss_fn, client, clipping_norm=args.clip, params=params, data=Iris,
      population=args.population,
    )
    # The rest is byte-for-byte the central opaque DP-SGD chain.
    noise_fn, noise_state = gaussian_noise(noise_multiplier=args.sigma, key=key(42))
    optimizer = sgd(lr=args.lr)
    opt_state = optimizer.init(params)

    for step, cohort in enumerate(loader):
      grads, clip_state = grad_fn(params, cohort, state=clip_state)   # one federated round
      noisy, noise_state = noise_fn(grads, noise_state)
      updates, opt_state = optimizer.update(noisy, opt_state)
      params = torchopt.apply_updates(params, updates)

      if step % 5 == 0 or step == args.rounds - 1:
        loss = loss_fn(params, {"sepal_length": eval_x, "sepal_width": eval_y})
        print(f"round {step + 1:3d}  loss={float(loss):.4f}"
              f"  w={float(params['w']):.3f}  b={float(params['b']):.3f}")

  # Accounting (user-owned, unchanged central): with bands > 1 use the
  # non-amplified BandMF mechanism from opaque.dpftrl.accounting with
  # min_sep = sampler.bands and max_participations = ceil(rounds / bands).
  print("done")


if __name__ == "__main__":
  main()
