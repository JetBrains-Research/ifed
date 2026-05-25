import json
from typing import Dict, List, NamedTuple
from agent import StatsModel, LocalStats


class ServerState(NamedTuple):
  vocabs: Dict[str, List[str]]
  scale: Dict[str, Dict[str, float]]

  def save(self, file):
    json.dump({"vocabs": dict(self.vocabs), "scale": dict(self.scale)}, file, indent=2)

  @classmethod
  def load(cls, file) -> "ServerState":
    data = json.load(file)
    return cls(vocabs=data["vocabs"], scale=data["scale"])


def init(model: StatsModel) -> ServerState:
  return ServerState(vocabs={}, scale={})


def prepare(server_state: ServerState):
  return LocalStats(medians={}, iqrs={}, mins={}, maxs={}, count=0, vocabs={}), server_state


def aggregate(agent_states: list[LocalStats]) -> LocalStats:
  total = sum(s.count for s in agent_states)
  if total == 0:
    return agent_states[0]

  all_cols = set()
  for s in agent_states:
    all_cols.update(s.medians.keys())

  medians = {}
  iqrs = {}
  mins = {}
  maxs = {}
  for col in all_cols:
    medians[col] = sum(s.medians.get(col, 0.0) * s.count / total for s in agent_states)
    iqrs[col] = sum(s.iqrs.get(col, 0.0) * s.count / total for s in agent_states)
    mins[col] = min(s.mins.get(col, 0.0) for s in agent_states)
    maxs[col] = max(s.maxs.get(col, 0.0) for s in agent_states)

  merged_vocabs: dict[str, set[str]] = {}
  for s in agent_states:
    for col, vals in s.vocabs.items():
      merged_vocabs.setdefault(col, set()).update(vals)

  return LocalStats(
    medians=medians,
    iqrs=iqrs,
    mins=mins,
    maxs=maxs,
    count=total,
    vocabs={col: sorted(vals) for col, vals in merged_vocabs.items()},
  )


def finalize(aggr_state: LocalStats, _: ServerState) -> ServerState:
  scale = {}
  for col in aggr_state.medians:
    iqr = aggr_state.iqrs.get(col, 0.0)
    if iqr > 0:
      factor = 1.0 / iqr
    else:
      spread = 0.5 * (aggr_state.maxs.get(col, 0.0) - aggr_state.mins.get(col, 0.0))
      factor = 1.0 / (spread + 1e-30) if spread > 0 else 0.0
    scale[col] = {"median": aggr_state.medians[col], "factor": factor}

  return ServerState(vocabs=dict(aggr_state.vocabs), scale=scale)
