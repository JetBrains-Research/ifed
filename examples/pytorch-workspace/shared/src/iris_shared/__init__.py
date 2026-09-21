from pathlib import Path
import os
import ifed

class Iris(ifed.Dataset):
  sepal_length = ifed.Float()
  sepal_width = ifed.Float()
  petal_length = ifed.Float()
  petal_width = ifed.Float()
  species = ifed.Integer()

def datastore(server):
  if server == "local":
    iris = Iris.from_parquet(Path(__file__).resolve().parents[3] / "iris.parquet")
    return ifed.LocalDatastore(datasets=[iris, iris])
  return ifed.FederatedDatastore(server=server,
    population=os.environ.get("IFED_POPULATION", "/hive"), cardinality=2)
