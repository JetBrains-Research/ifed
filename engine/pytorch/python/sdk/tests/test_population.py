import dataclasses

import pytest

import ifed
from ifed import Cohort, Dataset, Float, Population


class Iris(Dataset):
  sepal_length = Float()


# --- Population ---

def test_population_defaults():
  pop = Population()
  assert pop.uri == "/hive"
  assert pop.datasets == ()


def test_population_normalizes_dataset_classes():
  pop = Population("/hive", datasets=[Iris])
  assert pop.datasets == ("Iris",)


def test_population_accepts_string_ids_and_versions():
  pop = Population("/prod", datasets=["Iris", "Wine@1.2.3"])
  assert pop.datasets == ("Iris", "Wine@1.2.3")


def test_population_mixed_refs():
  pop = Population("/hive", datasets=(Iris, "Wine"))
  assert pop.datasets == ("Iris", "Wine")


def test_population_rejects_bad_uri():
  with pytest.raises(ValueError, match="must start with '/'"):
    Population("hive")


def test_population_rejects_bad_dataset_id():
  with pytest.raises(ValueError, match="invalid dataset id"):
    Population("/hive", datasets=["has space"])
  with pytest.raises(TypeError, match="string id or a class"):
    Population("/hive", datasets=[42])


def test_population_is_frozen():
  pop = Population()
  with pytest.raises(dataclasses.FrozenInstanceError):
    pop.uri = "/other"


def test_population_exported_from_ifed():
  assert ifed.Population is Population
  assert ifed.Cohort is Cohort


# --- Cohort ---

def test_cohort_hand_construction():
  cohort = Cohort(round=0, size=2)
  assert cohort.round == 0
  assert cohort.size == 2
  assert cohort.separation == 0
  assert cohort.rounds is None
  assert cohort.population is None
  assert cohort.origin is None


def test_cohort_is_frozen():
  cohort = Cohort(round=0, size=2)
  with pytest.raises(dataclasses.FrozenInstanceError):
    cohort.size = 3


def test_cohort_replace_stamps_loader_fields():
  pop = Population("/hive", datasets=[Iris])
  origin = object()
  spec = Cohort(round=0, size=2, separation=1)
  stamped = dataclasses.replace(spec, round=4, rounds=10, population=pop, origin=origin)
  assert stamped.round == 4
  assert stamped.rounds == 10
  assert stamped.population is pop
  assert stamped.origin is origin


def test_cohort_origin_excluded_from_equality():
  a = Cohort(round=0, size=2, origin=object())
  b = Cohort(round=0, size=2, origin=object())
  assert a == b


def test_cohort_validation():
  with pytest.raises(ValueError, match="round"):
    Cohort(round=-1, size=2)
  with pytest.raises(ValueError, match="size"):
    Cohort(round=0, size=0)
  with pytest.raises(ValueError, match="separation"):
    Cohort(round=0, size=1, separation=-1)
  with pytest.raises(ValueError, match="rounds"):
    Cohort(round=0, size=1, rounds=0)
