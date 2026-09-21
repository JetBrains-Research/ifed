import runpy

for task in ("task-a", "task-b"):
  runpy.run_path(f"{task}/plan.py", run_name="__main__")
