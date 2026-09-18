import argparse
import json

import torch
from torch import nn

import ifed


class Iris(ifed.Dataset):
  sepal_length = ifed.Float()
  sepal_width = ifed.Float()
  petal_length = ifed.Float()
  petal_width = ifed.Float()
  species = ifed.Integer()


def build() -> ifed.Plan:
  return ifed.build_train(
    net=nn.Sequential(nn.Linear(4, 16), nn.ReLU(), nn.Linear(16, 3)),
    source=Iris,
    target="species",
    loss=ifed.Loss.cross_entropy,
    strategy=ifed.FedAvg(optimizer=ifed.Optimizer.Sgd(lr=0.01, momentum=0.9)),
    batch_size=32,
  )


def datastore(args):
  remote = {
    "population": args.population,
    "version": args.version,
    "datasets": args.dataset,
    "assign_delta": args.assign_separation,
    "cpu_count": args.cpu_count,
    "memory_mb": args.memory_mb,
    "disk_available_mb": args.disk_available_mb,
    "gpu": None if args.gpu is None else args.gpu == "true",
    "gpu_memory_mb": args.gpu_memory_mb,
    "sandbox_heap_mb": args.sandbox_heap_mb,
    "platform": args.os,
    "arch": args.arch,
    "gpu_name": args.gpu_name,
    "engine_version": args.engine_version,
    "runtime_version": args.runtime_version,
  }
  remote = {key: value for key, value in remote.items() if value is not None}
  if args.server == "local":
    if remote or args.metrics is not None or args.metrics_project is not None:
      raise ValueError("Agent requirements, dataset policies and metrics reporting need a remote --server.")
    rows = Iris.from_columns(
      sepal_length=torch.rand(30), sepal_width=torch.rand(30),
      petal_length=torch.rand(30), petal_width=torch.rand(30),
      species=torch.randint(0, 3, (30,)),
    )
    return ifed.LocalDatastore(datasets=[rows] * args.cardinality)
  return ifed.FederatedDatastore(server=args.server, cardinality=args.cardinality, **remote)


def dataset_policy(value):
  try:
    return ifed.FederatedDataset(**json.loads(value))
  except (ValueError, TypeError) as error:
    raise argparse.ArgumentTypeError(f"Expected a dataset JSON object: {error}") from error


def csv(value):
  items = [item.strip() for item in value.split(",")]
  if not all(items):
    raise argparse.ArgumentTypeError("Expected nonempty comma-separated values")
  return items


def parse_args(argv=None):
  parser = argparse.ArgumentParser(description="Train an Iris classifier locally or on federated agents.")
  parser.add_argument("--server", default="local", help="local (default), prod, stgn, or a server URL")
  parser.add_argument("--iterations", type=int, default=3, help="number of federated rounds (default: 3)")
  parser.add_argument("--cardinality", type=int, default=2, help="agents per round (default: 2)")
  remote = parser.add_argument_group("remote task settings")
  remote.add_argument("--population", help="agent population (default: /)")
  remote.add_argument("--version", help="population agent version range, e.g. 251.*")
  remote.add_argument("--assign-separation", type=int, help="minimum iteration delta between contributions")
  remote.add_argument("--dataset", type=dataset_policy, action="append", metavar="JSON",
                      help="repeatable dataset JSON object: name, min_count, slice, version, alias")
  remote.add_argument("--cpu-count", type=int, help="minimum agent CPU cores")
  remote.add_argument("--memory-mb", type=int, help="minimum agent RAM in MB")
  remote.add_argument("--disk-available-mb", type=int, help="minimum free disk in MB")
  remote.add_argument("--gpu", choices=("true", "false"), help="force GPU or CPU; omit for automatic selection")
  remote.add_argument("--gpu-memory-mb", type=int, help="minimum GPU memory in MB")
  remote.add_argument("--sandbox-heap-mb", type=int, help="minimum sandbox heap in MB")
  remote.add_argument("--os", type=csv, help="allowed OS values, comma-separated")
  remote.add_argument("--arch", type=csv, help="allowed architectures, comma-separated")
  remote.add_argument("--gpu-name", type=csv, help="allowed GPU names, comma-separated")
  remote.add_argument("--engine-version", type=csv, help="agent ABI ranges, comma-separated; default: automatic pin")
  remote.add_argument("--runtime-version", help="agent runtime version range (default: *)")
  remote.add_argument("--metrics", choices=("stdout", "trackio"), help="metrics backend; omit to disable reporting")
  remote.add_argument("--metrics-project", help="metrics project; defaults to the plan name")
  args = parser.parse_args(argv)
  if args.iterations < 1 or args.cardinality < 1:
    parser.error("--iterations and --cardinality must be at least 1")
  if args.metrics_project is not None and args.metrics is None:
    parser.error("--metrics-project requires --metrics")
  return args


def main(argv=None):
  args = parse_args(argv)
  store = datastore(args)
  with ifed.submit(build(), store, iterations=args.iterations,
                   metrics=args.metrics, metrics_project=args.metrics_project) as task:
    state = task.result()
    torch.save(state.params, "model.pt")
    print(state.metrics)
    print("Saved model.pt")


if __name__ == "__main__":
  main()
