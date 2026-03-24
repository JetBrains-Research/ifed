"""
Federated PyTorch Plan
======================
This file defines both the model architecture and the server-side
federated learning logic (init / prepare / aggregate / finalize).

The model class (a standard nn.Module) is TorchScript-compiled at
build time.

Training configuration (optimizer, loss, epochs, datasets) is defined
in task.yaml alongside task parameters.
"""

from typing import NewType

import torch
import torch.nn as nn

AgentState = NewType("AgentState", dict[str, torch.Tensor | int | float | str])
AggrState = NewType("AggrState", dict[str, torch.Tensor | int | float | str])
InterState = NewType("InterState", dict[str, torch.Tensor | int | float | str])
ServerState = NewType("ServerState", dict[str, torch.Tensor | int | float | str])


# ---------------------------------------------------------------------------
# 1. Model definition — must be a single nn.Module subclass
# ---------------------------------------------------------------------------

class SimpleModel(nn.Module):
  def __init__(self):
    super().__init__()
    self.fc1 = nn.Linear(4, 16)
    self.fc2 = nn.Linear(16, 3)

  def forward(self, x: torch.Tensor) -> torch.Tensor:
    x = torch.relu(self.fc1(x))
    return self.fc2(x)

  # Uncomment to use a custom loss instead of the one from task.yaml.
  # Receives raw batch tensors; must return a scalar torch.Tensor.
  # When present, the `loss` field in task.yaml is ignored.
  #
  # @torch.jit.export
  # def compute_loss(self, input: torch.Tensor, target: torch.Tensor) -> torch.Tensor:
  #   output = self.forward(input)
  #   ce = torch.nn.functional.cross_entropy(output, target)
  #   reg = 0.01 * self.fc1.weight.norm()
  #   return ce + reg


# ---------------------------------------------------------------------------
# 2. Server-side federated callbacks
# ---------------------------------------------------------------------------

def init() -> ServerState:
  """Return the initial server state.
  State is a flat dict: tensor values go to tensors.safetensors, non-tensors to metadata.json.
  """
  model = SimpleModel()
  state = dict(model.state_dict())
  state["round"] = 0
  return ServerState(state)


def prepare(server_state: ServerState) -> tuple[AgentState, InterState]:
  """Split the server state into (agent_state, inter_state).
  Agent receives model weights (tensors). Inter keeps non-tensor metadata.
  """
  agent_state = AgentState({k: v for k, v in server_state.items() if isinstance(v, torch.Tensor)})
  inter_state = InterState({k: v for k, v in server_state.items() if not isinstance(v, torch.Tensor)})
  return agent_state, inter_state


def aggregate(agent_states: list[AgentState]) -> AggrState:
  """Average agent states into a single aggregated state (FedAvg)."""
  avg: dict[str, torch.Tensor] = {}
  for key in agent_states[0]:
    stacked = torch.stack([s[key] for s in agent_states])
    avg[key] = stacked.mean(dim=0)
  return AggrState(avg)


def finalize(aggr_state: AggrState, inter_state: InterState) -> ServerState:
  """Produce the next iteration's server state from aggregated + inter_state."""
  state = dict(aggr_state)
  state["round"] = inter_state.get("round", 0) + 1
  return ServerState(state)


# ---------------------------------------------------------------------------
# 3. Builder functions (optional) — transform or generate datasets
# ---------------------------------------------------------------------------
# Builders must be @torch.jit.script compatible. They receive a DatasetRow
# and return a new row type. Reference by name in task.yaml: `builder: compute_features`
#
# DataRecord = NewType("DataRecord", dict[str, torch.Tensor | int | float])
# TransformedRecord = NewType("TransformedRecord", dict[str, torch.Tensor | int | float])
# SyntheticRecord = NewType("SyntheticRecord", dict[str, torch.Tensor | int | float])
#
# @torch.jit.script
# def transform_record(row: DataRecord) -> TransformedRecord:
#   """Transform a base dataset row into derived features."""
#   raw = row["raw_input"]
#   return {"feature": torch.relu(raw), "label": row["label"]}
#
# @torch.jit.script
# def generate_data(row: DataRecord) -> SyntheticRecord:
#   """Generate synthetic data (no base dataset needed)."""
#   x = torch.randn(10)
#   return {"x": x}


# ---------------------------------------------------------------------------
# 4. Test function — executed by `ifed test <task>`
# ---------------------------------------------------------------------------

def test():
  """Quick smoke test: init -> prepare -> federate -> aggregate -> finalize."""
  from ifed import federate
  from torch.utils.data import TensorDataset

  server_state = init()
  print(f"init() => {list(server_state.keys())}")
  agent_state, inter_state = prepare(server_state)
  print(f"prepare() => (agent: {list(agent_state.keys())}, inter: {list(inter_state.keys())})")

  train_config = {"optimizer": {"type": "SGD", "lr": 0.01, "momentum": 0.9},
                  "loss": "CrossEntropyLoss", "local_epochs": 1, "batch_size": 32}

  def run_agent(name: str) -> AgentState:
    n = 50
    inputs = torch.randn(n, 4)
    targets = torch.randint(0, 3, (n,))
    dataset = TensorDataset(inputs, targets)
    print(f"{name}: dataset = {n} samples")
    result = federate(SimpleModel, agent_state, dataset, train_config)
    print(f"{name}: federate() => {list(result.keys())}")
    return result

  agent_state1 = run_agent("agent 1")
  agent_state2 = run_agent("agent 2")

  aggr_state = aggregate([agent_state1, agent_state2])
  print(f"aggregate() => {list(aggr_state.keys())}")
  final_state = finalize(aggr_state, inter_state)
  print(f"finalize() => {list(final_state.keys())}")


if __name__ == "__main__":
  test()

