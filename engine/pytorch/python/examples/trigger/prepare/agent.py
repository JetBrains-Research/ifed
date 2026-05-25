import torch
from typing import Dict, List, NamedTuple

from ifed import FederatedModel, Flow
from trigger_data import TelemetryRaw

MIN_FREQ = 2


class LocalStats(NamedTuple):
  medians: Dict[str, float]
  iqrs: Dict[str, float]
  mins: Dict[str, float]
  maxs: Dict[str, float]
  count: int
  vocabs: Dict[str, List[str]]


class StatsModel(FederatedModel):
  _medians: Dict[str, float]
  _iqrs: Dict[str, float]
  _mins: Dict[str, float]
  _maxs: Dict[str, float]
  _vocabs: Dict[str, List[str]]

  def __init__(self):
    super().__init__(flow=Flow.Collect())
    self._medians = {}
    self._iqrs = {}
    self._mins = {}
    self._maxs = {}
    self._count = 0
    self._vocabs = {}
    self.float_names = [f.name for f in TelemetryRaw.schema if f.dtype in ("float32", "float64")]
    self.cat_columns = [f.name for f in TelemetryRaw.schema if "categorical" in f.tags]
    self.min_freq = MIN_FREQ

  def source(self, raw: TelemetryRaw) -> Dict[str, torch.Tensor]:
    medians: Dict[str, float] = {}
    iqrs: Dict[str, float] = {}
    mins: Dict[str, float] = {}
    maxs: Dict[str, float] = {}
    for name in self.float_names:
      col = raw.get_float(name)
      medians[name] = col.percentile(50.0)
      iqrs[name] = col.iqr()
      mins[name] = col.min()
      maxs[name] = col.max()

    vocabs: Dict[str, List[str]] = {}
    for name in self.cat_columns:
      vocabs[name] = raw.get_string(name).unique(self.min_freq)

    self._medians = medians
    self._iqrs = iqrs
    self._mins = mins
    self._maxs = maxs
    self._count = raw.len()
    self._vocabs = vocabs
    return {}

  def load(self, state: LocalStats) -> None:
    pass

  def dump(self) -> LocalStats:
    return LocalStats(
      medians=self._medians,
      iqrs=self._iqrs,
      mins=self._mins,
      maxs=self._maxs,
      count=self._count,
      vocabs=self._vocabs,
    )
