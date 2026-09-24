import argparse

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
  options = args.ifed.datastore
  if options.server is None:
    rows = Iris.from_columns(
      sepal_length=torch.rand(30), sepal_width=torch.rand(30),
      petal_length=torch.rand(30), petal_width=torch.rand(30),
      species=torch.randint(0, 3, (30,)),
    )
    return ifed.LocalDatastore(datasets=[rows] * options.cardinality)
  return ifed.FederatedDatastore(**options)


def parse_args(argv=None):
  parser = argparse.ArgumentParser(description="Train an Iris classifier locally or on federated agents.")
  parser.set_defaults(iterations=3)
  return ifed.cli.parse_args(parser, argv)


def main(argv=None):
  args = parse_args(argv)
  store = datastore(args)
  with ifed.submit(build(), store, **args.ifed.submit) as task:
    state = task.result()
    torch.save(state.params, "model.pt")
    print(state.metrics)
    print("Saved model.pt")


if __name__ == "__main__":
  main()
