import json
import os

import numpy as np
import pyarrow.parquet as pq


DATA_DIR = "/Users/yuraaka/work/trigger-ifed/tasks/trigger-model/assets/data"
PLAN_DIR = os.path.dirname(os.path.abspath(__file__))
BUILD_DIR = os.path.join(PLAN_DIR, ".build")

from data import TelemetryRaw
CAT_COLUMNS = [f.name for f in TelemetryRaw.schema if "categorical" in f.tags]


def compute_stats(parquet_paths: list[str], columns: list[str], out_path: str):
  vocabs: dict[str, set[str]] = {c: set() for c in columns}
  numeric_values: dict[str, list[float]] = {}

  for path in parquet_paths:
    table = pq.ParquetFile(path).read()
    for col_name in columns:
      if col_name in table.column_names:
        col = table.column(col_name)
        vocabs[col_name].update(v for v in col.to_pylist() if v is not None and v != "")
    for col_name in table.column_names:
      col = table.column(col_name)
      col_type = str(col.type)
      if 'float' in col_type or 'double' in col_type:
        vals = [v for v in col.to_pylist() if v is not None and np.isfinite(v)]
        if vals:
          numeric_values.setdefault(col_name, []).extend(vals)

  scale = {}
  for col_name, vals in numeric_values.items():
    arr = np.array(vals)
    if len(arr) == 0:
      continue
    median = float(np.median(arr))
    q1, q3 = float(np.percentile(arr, 25)), float(np.percentile(arr, 75))
    iqr = q3 - q1
    if iqr > 0:
      factor = 1.0 / iqr
    else:
      spread = 0.5 * (float(arr.max()) - float(arr.min()))
      factor = 1.0 / (spread + 1e-30) if spread > 0 else 0.0
    scale[col_name] = {"median": median, "factor": factor}

  stats = {
    "vocabs": {col: sorted(vals) for col, vals in vocabs.items()},
    "scale": scale,
  }
  with open(out_path, "w") as f:
    json.dump(stats, f, indent=2)


if __name__ == "__main__":
  from ifed_player import play

  agent_dirs = sorted(
    d for d in os.listdir(DATA_DIR)
    if os.path.isdir(os.path.join(DATA_DIR, d))
  )[:2]

  parquet_paths = [os.path.join(DATA_DIR, d, "train.parquet") for d in agent_dirs]
  stats_path = os.path.join(PLAN_DIR, "stats.json")
  compute_stats(parquet_paths, CAT_COLUMNS, stats_path)

  datasets = [{"TelemetryRaw": p} for p in parquet_paths]
  play(PLAN_DIR, parquets=datasets, work_dir=BUILD_DIR)
