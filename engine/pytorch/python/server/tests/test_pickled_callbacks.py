"""Pickled-plan (callbacks.pkl) phase execution."""
import json
import os
from typing import Dict, List, NamedTuple, Tuple

import cloudpickle
import pytest
import torch

from ifed_server import load_plan_callbacks, load_state, run_phase, save_state_blob
from ifed_server.phases import _save_agent_state_blob


class ServerState(NamedTuple):
  params: Dict[str, torch.Tensor]
  round: int


class AgentState(NamedTuple):
  params: Dict[str, torch.Tensor]


class InterState(NamedTuple):
  round: int


class AggrState(NamedTuple):
  params: Dict[str, torch.Tensor]
  count: int


def _init(seed_dir) -> ServerState:
  return ServerState(params={"w": torch.zeros(2)}, round=0)


def _prepare(state: ServerState) -> Tuple[AgentState, InterState]:
  return AgentState(params=state.params), InterState(round=state.round)


def _aggregate(states: List[AgentState]) -> AggrState:
  total: Dict[str, torch.Tensor] = {}
  for s in states:
    for k, v in s.params.items():
      total[k] = total[k] + v if k in total else v.clone()
  return AggrState(params=total, count=len(states))


def _finalize(aggr: AggrState, inter: InterState) -> ServerState:
  return ServerState(params=aggr.params, round=inter.round + 1)


def _make_plan_dir(tmp_path, callbacks=None):
  plan_dir = tmp_path / "server-plan"
  plan_dir.mkdir(exist_ok=True)
  payload = callbacks if callbacks is not None else {
    "init": _init, "prepare": _prepare, "aggregate": _aggregate, "finalize": _finalize,
  }
  # By-value pickling, like the real client: the executor cannot import this module.
  import sys

  module = sys.modules[__name__]
  cloudpickle.register_pickle_by_value(module)
  try:
    raw = cloudpickle.dumps(payload, protocol=4)
  finally:
    cloudpickle.unregister_pickle_by_value(module)
  (plan_dir / "callbacks.pkl").write_bytes(raw)
  return str(plan_dir)


def test_load_plan_callbacks_absent_returns_none(tmp_path):
  d = tmp_path / "module-plan"
  d.mkdir()
  assert load_plan_callbacks(str(d)) is None


def test_load_plan_callbacks_validates(tmp_path):
  plan_dir = _make_plan_dir(tmp_path, callbacks={"prepare": _prepare})
  with pytest.raises(ValueError, match="aggregate"):
    load_plan_callbacks(plan_dir)


def test_full_phase_cycle(tmp_path):
  plan_dir = _make_plan_dir(tmp_path)
  server_state = str(tmp_path / "server.state")
  agent_state = str(tmp_path / "agent.state")
  inter_state = str(tmp_path / "inter.state")
  aggr_state = str(tmp_path / "aggr.state")

  run_phase("init", plan_dir, json.dumps({"server_state_path": server_state}))
  loaded = load_state(server_state, ServerState)
  assert loaded.round == 0

  run_phase("prepare", plan_dir, json.dumps({
    "server_state_path": server_state,
    "agent_state_path": agent_state,
    "inter_state_path": inter_state,
  }))
  # the agent-bound state uses the C++ bridge's IFED torch-pickle format
  assert open(agent_state, "rb").read(4) == b"IFED"

  # simulate two agent contributions (the bridge writes the same blob format)
  results = []
  for i in range(2):
    path = str(tmp_path / f"agent_result_{i}.state")
    _save_agent_state_blob(AgentState(params={"w": torch.full((2,), float(i + 1))}), path)
    results.append(path)

  run_phase("aggregate", plan_dir, json.dumps({
    "agent_state_paths": results,
    "aggr_state_path": aggr_state,
  }))
  run_phase("finalize", plan_dir, json.dumps({
    "aggr_state_path": aggr_state,
    "inter_state_path": inter_state,
    "server_state_path": server_state,
  }))

  final = load_state(server_state, ServerState)
  assert final.round == 1
  assert torch.equal(final.params["w"], torch.full((2,), 3.0))


def test_round_input_written_by_client_is_loadable(tmp_path):
  """The interactive client writes round inputs with save_state_blob."""
  plan_dir = _make_plan_dir(tmp_path)
  server_state = str(tmp_path / "round.state")
  save_state_blob(ServerState(params={"w": torch.arange(2.0)}, round=7), server_state)
  assert open(server_state, "rb").read(4) == b"IFCP"

  agent_state = str(tmp_path / "agent.state")
  inter_state = str(tmp_path / "inter.state")
  run_phase("prepare", plan_dir, json.dumps({
    "server_state_path": server_state,
    "agent_state_path": agent_state,
    "inter_state_path": inter_state,
  }))
  loaded = load_state(agent_state, AgentState)
  assert torch.equal(loaded.params["w"], torch.arange(2.0))


def test_agent_state_with_empty_containers_gives_clear_error(tmp_path):
  class BadAgentState(NamedTuple):
    params: Dict[str, torch.Tensor]
    metrics: Dict[str, float]

  def bad_prepare(state: ServerState) -> Tuple[BadAgentState, InterState]:
    return BadAgentState(params=state.params, metrics={}), InterState(round=0)

  plan_dir = _make_plan_dir(tmp_path, callbacks={
    "init": _init, "prepare": bad_prepare, "aggregate": _aggregate, "finalize": _finalize,
  })
  server_state = str(tmp_path / "server.state")
  run_phase("init", plan_dir, json.dumps({"server_state_path": server_state}))
  with pytest.raises(ValueError, match="Empty"):
    run_phase("prepare", plan_dir, json.dumps({
      "server_state_path": server_state,
      "agent_state_path": str(tmp_path / "agent.state"),
      "inter_state_path": str(tmp_path / "inter.state"),
    }))


def test_callbacks_survive_pickle_roundtrip_without_source(tmp_path):
  """Simulates the executor: classes arrive by value, no importable module."""
  plan_dir = _make_plan_dir(tmp_path)
  callbacks = load_plan_callbacks(plan_dir)
  # The unpickled prepare/aggregate/finalize carry their own class objects.
  state = callbacks["init"](None)
  agent, inter = callbacks["prepare"](state)
  assert type(agent).__name__ == "AgentState"
  aggr = callbacks["aggregate"]([agent, agent])
  assert aggr.count == 2
