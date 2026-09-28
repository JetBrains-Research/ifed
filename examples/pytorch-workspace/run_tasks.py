import argparse
import runpy

import ifed


def execute(args):
  if args.ifed.submit.attach_to:
    raise ValueError("--attach-to targets one task; run task-a/plan.py or task-b/plan.py directly")
  for task in ("task-a", "task-b"):
    runpy.run_path(f"{task}/plan.py")["execute"](args)


if __name__ == "__main__":
  parser = argparse.ArgumentParser(description="Run both workspace tasks")
  parser.set_defaults(population="/hive", iterations=2)
  raise SystemExit(ifed.cli.run(execute, parser=parser))
