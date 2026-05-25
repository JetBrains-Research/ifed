import os

if __name__ == "__main__":
  DATA_DIR = "/Users/yuraaka/work/trigger-ifed/tasks/trigger-model/assets/data"
  PLAN_DIR = os.path.dirname(os.path.abspath(__file__))
  BUILD_DIR = os.path.join(PLAN_DIR, ".build")
  STATS_PATH = os.path.join(PLAN_DIR, "stats.json")

  if not os.path.exists(STATS_PATH):
    raise FileNotFoundError(f"Run prepare task first: {STATS_PATH} not found")

  from ifed_player import play

  agent_dirs = sorted(
    d for d in os.listdir(DATA_DIR)
    if os.path.isdir(os.path.join(DATA_DIR, d))
  )[:2]

  parquet_paths = [os.path.join(DATA_DIR, d, "train.parquet") for d in agent_dirs]
  datasets = [{"TelemetryRaw": p} for p in parquet_paths]
  play(PLAN_DIR, parquets=datasets, work_dir=BUILD_DIR)
