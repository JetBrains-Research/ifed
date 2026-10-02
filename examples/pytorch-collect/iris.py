import argparse
import json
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

  rows: int
  sums: Dict[str, float]
  lows: Dict[str, float]
  highs: Dict[str, float]
  classes: Dict[str, float]

class Scale(NamedTuple):

  rows: int
  means: Dict[str, float]
  lows: Dict[str, float]
  highs: Dict[str, float]
  classes: Dict[str, float]

class StatsMapper(ifed.Mapper):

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
    tally = torch.bincount(labels.long(), minlength=len(self.classes))
    counts: Dict[str, float] = {}
    for i in range(len(self.classes)):
      counts[self.classes[i]] = float(tally[i].item())
    return Stats(rows=raw.len(), sums=sums, lows=lows, highs=highs, classes=counts)

def reduce(states: List[Stats]) -> Scale:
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

def datastore(options):
  if options.server is None:
    iris = Iris.from_parquet(Path(__file__).with_name("iris.parquet"))
    return ifed.LocalDatastore(datasets=[iris] * options.cardinality)
  return ifed.FederatedDatastore(**options)

def main(argv: list) -> int:
  parser = argparse.ArgumentParser(description="Collect Iris statistics")
  parser.set_defaults(population="/hive")
  return ifed.cli.run(execute, parser=parser, argv=argv[1:])


def execute(args):
  plan = ifed.build_collect(
    map=StatsMapper(["setosa", "versicolor", "virginica"]),
    reduce=reduce,
  )
  with ifed.submit(plan, datastore(args.ifed.datastore), **args.ifed.submit) as task:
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
