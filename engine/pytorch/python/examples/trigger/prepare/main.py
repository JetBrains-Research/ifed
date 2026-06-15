import os

if __name__ == "__main__":
  from ifed_player import play

  PLAN_DIR = os.path.dirname(os.path.abspath(__file__))
  TRIGGER_DIR = os.path.dirname(PLAN_DIR)
  DATA_DIR = "/Users/yuraaka/work/trigger-ifed/tasks/trigger-model/assets/data"

  agent_dirs = sorted(
    d for d in os.listdir(DATA_DIR)
    if os.path.isdir(os.path.join(DATA_DIR, d))
  )[:2]

  parquet_paths = [os.path.join(DATA_DIR, d, "train.parquet") for d in agent_dirs]
  datasets = [{"TelemetryRaw": p} for p in parquet_paths]
  result = play(PLAN_DIR, parquets=datasets, work_dir=os.path.join(PLAN_DIR, ".build"))

  stats_path = os.path.join(TRIGGER_DIR, "train", "stats.json")
  with open(stats_path, "w") as f:
    result.save(f)
  print(f"stats.json written to {stats_path}")
