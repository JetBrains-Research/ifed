import os
import sys
from pathlib import Path
from typing import List, NamedTuple

import ifed


class Iris(ifed.Dataset):
  sepal_length = ifed.Float()
  sepal_width = ifed.Float()
  petal_length = ifed.Float()
  petal_width = ifed.Float()
  species = ifed.Integer()


class Counts(ifed.Dataset):
  count = ifed.Integer(bits=32)


class Totals(NamedTuple):
  flowers: int
  sepal_length: float
  count: int


def summarize(iris: Iris, counts: Counts) -> Totals:
  return Totals(
    flowers=iris.len(),
    sepal_length=float(iris.sepal_length.tensor().double().sum().item()),
    count=int(counts.count.tensor().sum().item()),
  )


def combine(states: List[Totals]) -> Totals:
  flowers = 0
  sepal_length = 0.0
  count = 0
  for state in states:
    flowers += state.flowers
    sepal_length += state.sepal_length
    count += state.count
  return Totals(flowers=flowers, sepal_length=sepal_length, count=count)


def main(server):
  plan = ifed.build_collect(map=summarize, reduce=combine)
  if server == "local":
    datasets = [
      Iris.from_parquet(Path(__file__).with_name("iris.parquet")),
      Counts.from_rows([{"count": 5}, {"count": 3}, {"count": 7}]),
    ]
    store = ifed.LocalDatastore(datasets=datasets * 2)
  else:
    store = ifed.FederatedDatastore(server=server, cardinality=2,
      population=os.environ.get("IFED_POPULATION", "/hive"))
  with ifed.submit(plan, store) as task:
    totals = task.wait().result()
  assert totals.flowers > 0, "No Iris rows were collected"
  print("Flowers:", totals.flowers)
  print(f"Mean sepal length: {totals.sepal_length / totals.flowers:.4f}")
  print("Count total:", totals.count)


if __name__ == "__main__":
  main(sys.argv[1] if len(sys.argv) > 1 else os.environ.get("IFED_SERVER", "local"))
