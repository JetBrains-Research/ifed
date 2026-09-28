import argparse
import sys
import torch
from torch import nn
import ifed
from iris_shared import Iris, datastore

def main(argv=None):
  parser = argparse.ArgumentParser()
  parser.set_defaults(population="/hive", iterations=2)
  return ifed.cli.run(execute, parser=parser, argv=argv)


def execute(args):
  torch.manual_seed(42)
  net = nn.Sequential(nn.Linear(4, 16), nn.ReLU(), nn.Linear(16, 3))
  plan = ifed.build_train(net=net, source=Iris, target="species", loss=ifed.Loss.cross_entropy,
    strategy=ifed.FedAvg(optimizer=ifed.Optimizer.Adam(lr=0.01), local_epochs=2))
  with ifed.submit(plan, datastore(args.ifed.datastore), **args.ifed.submit) as task:
    state = task.result()
  assert state.params
  net.load_state_dict(state.params)
  print("task-b loss:", state.metrics.overall("loss"))

if __name__ == "__main__":
  raise SystemExit(main(sys.argv[1:]))
