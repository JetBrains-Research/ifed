"""Federated statistics through `build_collect`: every agent measures, the server reduces.

Run it as `uv run python iris.py [target]`, where target is "local" (measure iris.parquet
here), "prod", "stgn" or a base URL (submit to that driver).

The floor is two arguments:

    plan = ifed.build_collect(map=my_map, reduce=my_reduce)

There is no net, no loss and no forward: a collecting round reads rows and reports numbers.
`reduce` returns the final server state, so nothing is exported -- this script saves it.
"""

import json
import os
import sys
from pathlib import Path
from typing import Dict, List, NamedTuple

import torch

import ifed
from ifed import Dataset, Float, Integer


class Iris(Dataset):
  sepal_length = Float()
  sepal_width = Float()
  petal_length = Float()
  petal_width = Float()
  species = Integer()


class Stats(NamedTuple):
  """What one agent reports. Any NamedTuple works; these fields are this task's choice."""

  rows: int
  sums: Dict[str, float]
  lows: Dict[str, float]
  highs: Dict[str, float]
  classes: Dict[str, float]


class Scale(NamedTuple):
  """The final server state. `reduce` returns it; there is no finalize step after this."""

  rows: int
  means: Dict[str, float]
  lows: Dict[str, float]
  highs: Dict[str, float]
  classes: Dict[str, float]


class StatsMapper(ifed.Mapper):
  """A mapper carrying state: the column and class names are baked into model.pt."""

  columns: List[str]
  classes: List[str]

  def __init__(self, classes: List[str]):
    super().__init__()
    self.columns = [f.name for f in Iris.schema if f.dtype.startswith("float")]
    self.classes = classes

  def forward(self, raw: Iris) -> Stats:
    cols = raw.tensors()
    sums: Dict[str, float] = {}
    lows: Dict[str, float] = {}
    highs: Dict[str, float] = {}
    for name in self.columns:
      column = cols[name]
      sums[name] = float(column.sum().item())
      lows[name] = float(column.min().item())
      highs[name] = float(column.max().item())
    labels = raw.species.tensor()
    # one pass over the rows for every class at once, not one comparison per class
    tally = torch.bincount(labels.long(), minlength=len(self.classes))
    counts: Dict[str, float] = {}
    for i in range(len(self.classes)):
      counts[self.classes[i]] = float(tally[i].item())
    return Stats(rows=raw.len(), sums=sums, lows=lows, highs=highs, classes=counts)


def reduce(states: List[Stats]) -> Scale:
  """Ordinary Python on the server: one list in, the final state out."""
  rows = 0
  sums: Dict[str, float] = {}
  lows: Dict[str, float] = {}
  highs: Dict[str, float] = {}
  classes: Dict[str, float] = {}
  for s in states:
    rows += s.rows
    for name, value in s.sums.items():
      sums[name] = sums.get(name, 0.0) + value
    for name, value in s.lows.items():
      lows[name] = min(lows.get(name, value), value)
    for name, value in s.highs.items():
      highs[name] = max(highs.get(name, value), value)
    for name, value in s.classes.items():
      classes[name] = classes.get(name, 0.0) + value
  divisor = float(max(rows, 1))
  return Scale(
    rows=rows,
    means={name: total / divisor for name, total in sums.items()},
    lows=lows,
    highs=highs,
    classes=classes,
  )


def datastore(target: str):
  """Where the data is: "local" is this machine's parquet, anything else is a server's agents."""
  if target == "local":
    # One file per agent, so listing it twice is what makes two agents.
    iris = Iris.from_parquet(Path(__file__).with_name("iris.parquet"))
    return ifed.LocalDatastore(datasets=[iris, iris])
  return ifed.FederatedDatastore(server=target, population="/hive", cardinality=2)


def main(argv: list) -> int:
  target = argv[1] if len(argv) > 1 else os.environ.get("IFED_SERVER", "prod")
  plan = ifed.build_collect(
    map=StatsMapper(["setosa", "versicolor", "virginica"]),
    reduce=reduce,
  )
  with ifed.submit(plan, datastore(target)) as task:
    task.wait()
    scale = task.result()
  print(f"rows: {scale.rows}")
  for name in sorted(scale.means):
    print(f"  {name}: mean={scale.means[name]:.3f} "
          f"range=[{scale.lows[name]:.1f}, {scale.highs[name]:.1f}]")
  print("classes:", scale.classes)
  out = Path(__file__).with_name("scale.json")
  out.write_text(json.dumps(scale._asdict(), indent=2))
  print(f"wrote {out.name}")
  return 0


if __name__ == "__main__":
  raise SystemExit(main(sys.argv))
