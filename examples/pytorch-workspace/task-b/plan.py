import os
import sys
import torch
from torch import nn
import ifed
from iris_shared import Iris, datastore

def main(server):
  torch.manual_seed(42)
  net = nn.Sequential(nn.Linear(4, 16), nn.ReLU(), nn.Linear(16, 3))
  plan = ifed.build_train(net=net, source=Iris, target="species", loss=ifed.Loss.cross_entropy,
    strategy=ifed.FedAvg(optimizer=ifed.Optimizer.Adam(lr=0.01), local_epochs=2))
  with ifed.submit(plan, datastore(server), iterations=2) as task:
    state = task.wait().result()
  assert state.round == 2 and state.params
  net.load_state_dict(state.params)
  print("task-b loss:", state.metrics.overall("loss"))

if __name__ == "__main__":
  main(sys.argv[1] if len(sys.argv) > 1 else os.environ.get("IFED_SERVER", "local"))
