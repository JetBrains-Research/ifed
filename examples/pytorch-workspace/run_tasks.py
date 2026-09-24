import argparse
import runpy

import ifed

parser = argparse.ArgumentParser(description="Run both workspace tasks")
parser.set_defaults(population="/hive", iterations=2)
args = ifed.cli.parse_args(parser)
if args.ifed.submit.attach_to:
  parser.error("--attach-to targets one task; run task-a/plan.py or task-b/plan.py directly")

for task in ("task-a", "task-b"):
  runpy.run_path(f"{task}/plan.py", run_name="__main__")
