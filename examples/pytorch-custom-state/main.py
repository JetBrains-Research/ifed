import argparse
import sys

import torch
import ifed
import state
from preferences import run_preferences


def main(argv=None):
  parser = argparse.ArgumentParser(description="Custom task state and preference objectives")
  parser.set_defaults(population="/hive", iterations=2)
  return ifed.cli.run(execute, parser=parser, argv=argv)


def execute(args):
  local = args.ifed.datastore.server is None
  if local and args.ifed.datastore.cardinality != 1:
    raise ValueError("this generated-data local example uses one agent")
  store = ifed.LocalDatastore() if local else ifed.FederatedDatastore(**args.ifed.datastore)
  plan = ifed.Plan(model=state.KTOModel, init=state.init, prepare=state.prepare,
                   aggregate=state.aggregate, finalize=state.finalize)
  initial = plan.init_state
  with ifed.submit(plan, store, **args.ifed.submit) as task:
    result = task.result()
  expected_rows = 100 * result.round * args.ifed.datastore.cardinality
  if args.ifed.submit.attach_to is None:
    assert float(result.model_params["count_d"] + result.model_params["count_u"]) == expected_rows
  for key, value in initial.model_params.items():
    if key.startswith("ref_"):
      assert torch.equal(value, result.model_params[key]), key
  print("KTO counts:", result.model_params["count_d"], result.model_params["count_u"])
  run_preferences(args)


if __name__ == "__main__":
  raise SystemExit(main(sys.argv[1:]))
