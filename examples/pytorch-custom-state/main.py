import os
import sys

import torch
import ifed
import state
from preferences import run_preferences


def main(server):
  store = ifed.LocalDatastore() if server == "local" else ifed.FederatedDatastore(
    server=server, population=os.environ.get("IFED_POPULATION", "/hive"), cardinality=2)
  plan = ifed.Plan(model=state.KTOModel, init=state.init, prepare=state.prepare,
                   aggregate=state.aggregate, finalize=state.finalize)
  initial = plan.init_state
  with ifed.submit(plan, store, iterations=2) as task:
    result = task.wait().result()
  assert result.round == 2
  expected_rows = 200 if server == "local" else 400
  assert float(result.model_params["count_d"] + result.model_params["count_u"]) == expected_rows
  for key, value in initial.model_params.items():
    if key.startswith("ref_"):
      assert torch.equal(value, result.model_params[key]), key
  print("KTO counts:", result.model_params["count_d"], result.model_params["count_u"])
  run_preferences(server)


if __name__ == "__main__":
  main(sys.argv[1] if len(sys.argv) > 1 else os.environ.get("IFED_SERVER", "local"))
