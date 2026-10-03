"""Exercise the installed wheels through a complete local training task."""

from pathlib import Path
import sys

import torch

import ifed
import ifed_agent_abi
import ifed_server_abi


class Samples(ifed.Dataset):
  input = ifed.Float()
  target = ifed.Float()


def rows(data: Samples) -> ifed.Rows:
  return {"input": data.input.tensor().unsqueeze(1), "target": data.target.tensor()}


def main():
  for package in (ifed, ifed_agent_abi, ifed_server_abi):
    assert Path(package.__file__).is_relative_to(sys.prefix), package.__file__

  from ifed_agent_abi._bindings import ABI, SIGNATURES
  library = ifed_agent_abi.get_library()
  assert library.pytorch_agent_abi() == ABI.encode("ascii")
  assert library.pytorch_agent_torch_version().decode() == torch.__version__.split("+")[0]
  for name, (result, arguments) in SIGNATURES.items():
    function = getattr(library, name)
    assert function.restype == result, name
    assert function.argtypes == arguments, name

  net = torch.nn.Linear(1, 1, bias=False)
  with torch.no_grad():
    net.weight.zero_()
  plan = ifed.build_train(net=net, source=rows, loss=ifed.Loss.mse,
                          strategy=ifed.FedAvg(optimizer=ifed.Optimizer.Sgd(lr=0.1)))
  data = Samples.from_columns(input=[1.0, 1.0], target=[1.0, 1.0])
  with ifed.submit(plan, ifed.LocalDatastore(datasets=[data, data]),
                   iterations=2, device="cpu", progress=False) as task:
    state = task.result()
  torch.testing.assert_close(state.params["weight"], torch.tensor([[0.36]]))
  assert state.metrics.scalars["n"] == 4
  print("Wheel smoke test passed: compiled and ran two local training iterations.")


if __name__ == "__main__":
  main()
