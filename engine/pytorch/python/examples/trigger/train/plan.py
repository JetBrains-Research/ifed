from ifed import aggregate_metrics, derive_classification, weighted_fedavg
from agent import TriggerModel, AgentState


def init(model: TriggerModel):
  return AgentState(params=dict(model.state_dict()), metrics={})


def prepare(server_state: AgentState):
  return server_state, server_state


def aggregate(agent_states: list[AgentState]) -> AgentState:
  metrics, weights = aggregate_metrics(
    [s.metrics for s in agent_states],
    derive=derive_classification,
  )
  return AgentState(
    params=weighted_fedavg([s.params for s in agent_states], weights),
    metrics=metrics,
  )


def finalize(aggr_state: AgentState, _: AgentState) -> AgentState:
  return aggr_state
