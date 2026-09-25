from pathlib import Path
import ifed

class Iris(ifed.Dataset):
  sepal_length = ifed.Float()
  sepal_width = ifed.Float()
  petal_length = ifed.Float()
  petal_width = ifed.Float()
  species = ifed.Integer()

def datastore(options):
  if options.server is None:
    iris = Iris.from_parquet(Path(__file__).resolve().parents[3] / "iris.parquet")
    return ifed.LocalDatastore(datasets=[iris] * options.cardinality)
  return ifed.FederatedDatastore(**options)
