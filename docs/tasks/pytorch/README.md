# PyTorch plans

[IFED](../../../README.md) / [Docs](../../README.md) / [Tasks](../README.md) / PyTorch

A PyTorch plan is `plan.py` containing exactly one `FederatedModel` subclass plus server-side callbacks. Agent-side training runs in a C++ libtorch sandbox; server-side callbacks run in embedded CPython on the executor.

Or none of that is written by hand: `ifed.build_train`, `ifed.build_evaluate` and `ifed.build_collect` assemble the model and the four callbacks out of an `nn.Module` and plain functions — see [plan builders](sdk-reference.md#plan-builders).

## Create

```bash
ifed task pytorch my_task
```

The scaffolded `my_task/` directory contains:

| File | Role |
|---|---|
| `plan.py` | One `FederatedModel` subclass (with `source`, `forward`, `loss`, `load`, `dump`) plus server callbacks (`init`, `prepare`, `aggregate`, `finalize`) and `Dataset` subclasses. |
| `task.yaml` | Task config — iterations, agent population, dataset declarations, GPU requirements. |
| `simulation.yaml` | Per-agent dataset bindings used by `ifed task run --server simulation` to feed simulated agents. |
| `pyproject.toml` | Python deps for `plan.py` — catalog packages plus any extras you add. See [dependencies](dependencies.md). |
| `type` | Engine marker — contains `PYTORCH`. Drives engine routing in the CLI. |

A plan may also be split across several `.py` files in the task directory — the compiler loads all of them, so callbacks, the model, and `Dataset` subclasses can live wherever you like. Files (and package directories) whose names start with `_` are ignored by the loader; use that for local helper scripts that are not part of the plan (see [pitfalls](pitfalls.md#helper-scripts-run-at-compile-time--prefix-them-with-_)).

## Plans that are not a directory

A task directory is one way in, not the only one. The compiler also takes the model class
directly, which is what you want when the plan lives inside a library you already import:

```python
from ifed.compiler import Compiler
from mylib import MyModel, prepare, aggregate, finalize, init

Compiler(output_dir="build").compile(
    model=MyModel, init=init,
    prepare=prepare, aggregate=aggregate, finalize=finalize,
)
```

`ifed.player.play` stays path-based on purpose: it rehearses how a plan is really executed,
discovery included, so what it runs is what a submitted task runs.

Nothing is inferred from the layout in this mode: no directory is globbed, the working
directory is not consulted, and the model may sit in any package alongside any other
imports. Two consequences follow.

**Relative file reads need an anchor.** A plan that opens its own asset (`open("tokenizer.json")`)
resolves it against the working directory, so state one:

```python
Compiler(output_dir="build", assets_dir="/where/the/assets/live")
```

In directory mode that is filled in for you — the plan directory is its own assets directory.

**The bundle carries your code.** Everything the callbacks reach travels inside the bundle
by value, except `cloudpickle`, `ifed_server_abi`, `numpy` and `torch`, which the executor
already has. Compiling then dry-runs the bundle with the SDK uninstalled, so a reference to
something only your machine has fails at compile time rather than mid-iteration on the
server. Pass `verify=False` to skip that check.

Walkthrough with sample data and assertions: [quickstart](../quickstart.md#pytorch-quickstart).

## Example

A minimal `plan.py` that classifies Iris flowers using federated SGD with FedAvg:

```python
import torch
import torch.nn as nn
from pathlib import Path
from typing import Dict, NamedTuple, Optional

from ifed import (
  Dataset, Float, Integer, FederatedModel, Flow, Optimizer,
  TrainEvaluate, EvalStage, EvalContext, MulticlassMetrics, MetricsBundle,
  load_params, dump_params, aggregate_metrics, multiclass_metrics, weighted_fedavg,
)

# --- State types: you define these NamedTuples; IFED serializes them between phases ---

# Crosses the privacy boundary: shipped to each agent, then back with trained weights + metrics.
class AgentState(NamedTuple):
  params: Optional[Dict[str, torch.Tensor]]   # None on round 0 -> load_params keeps model.pt's weights
  metrics: MetricsBundle                       # per-agent eval metrics (empty on the way out)

# Server-side result of combining one round's agent contributions.
class AggrState(NamedTuple):
  params: Dict[str, torch.Tensor]   # averaged weights
  metrics: MetricsBundle            # aggregated metrics

# Persistent global state threaded from one iteration to the next.
class ServerState(NamedTuple):
  model_params: Optional[Dict[str, torch.Tensor]]   # None on round 0 keeps model.pt's weights
  round: int

# Server-only scratch for a single iteration — never sent to agents.
class InterState(NamedTuple):
  round: int

# --- Dataset: the schema of the physical data each agent holds locally ---
class Iris(Dataset):
  sepal_length = Float()
  sepal_width = Float()
  petal_length = Float()
  petal_width = Float()
  species = Integer()               # class label (stored as int64)

# --- The model: exactly one FederatedModel subclass per plan ---
class IrisClassifier(FederatedModel):
  def __init__(self):
    # Declare the training config (runs on the agent each round) by calling super().__init__.
    super().__init__(
      flow=Flow.Train(
        optimizer=Optimizer.Sgd(lr=0.01, momentum=0.9),
        # Hold out 20% of local data and run evaluate() after training each round.
        evaluate=TrainEvaluate(stage=EvalStage.AFTER_TRAIN, dataset_frac=0.2),
      ),
      batch_size=32,
    )
    self.fc1 = nn.Linear(4, 16)     # layers must be flat on the model (TorchScript)
    self.fc2 = nn.Linear(16, 3)
    self.metrics = MulticlassMetrics(num_classes=3)   # accumulator filled by evaluate()

  # Runs once per round, under no_grad, over the agent's full data: raw Iris -> training dict.
  def source(self, iris: Iris) -> Dict[str, torch.Tensor]:
    features = torch.stack([
      iris.sepal_length.tensor(), iris.sepal_width.tensor(),   # .tensor() -> [N] tensor per column
      iris.petal_length.tensor(), iris.petal_width.tensor(),
    ], dim=1)                                                # -> [N, 4]
    return {"features": features, "label": iris.species.tensor()}

  # Forward pass on one batch dict (the same keys source() returned, sliced to the batch).
  def forward(self, data: Dict[str, torch.Tensor]) -> torch.Tensor:
    return self.fc2(torch.relu(self.fc1(data["features"])))

  # Training loss for one batch; cross-entropy needs int64 targets.
  def loss(self, output: torch.Tensor, data: Dict[str, torch.Tensor]) -> torch.Tensor:
    return torch.nn.functional.cross_entropy(output, data["label"].long())

  # Called on the held-out split at the configured stage; feed predictions to the accumulator.
  def evaluate(self, output: torch.Tensor, data: Dict[str, torch.Tensor],
               ctx: EvalContext) -> None:
    self.metrics.update(output, data["label"].long(), ctx)

  # Restore weights received from the server at the start of a round.
  def load(self, state: AgentState) -> None:
    load_params(state.params)

  # Export trained weights + collected metrics back to the server at the end of a round.
  def dump(self) -> AgentState:
    return AgentState(params=dump_params(), metrics=self.metrics.collect())

# --- Server callbacks: module-level functions forming the FedAvg loop ---

# Compile time, in the tool: seed the first ServerState (None keeps model.pt's weights).
def init() -> ServerState:
  return ServerState(model_params=None, round=0)

# Start of each iteration: split ServerState into what agents get vs. server-only scratch.
def prepare(server_state: ServerState):
  return (
    AgentState(params=server_state.model_params, metrics=MetricsBundle(scalars={}, histograms={})),   # -> sent to agents
    InterState(round=server_state.round),                       # -> stays on server
  )

# Combine all agents' returned states into one AggrState.
def aggregate(agent_states: list[AgentState]) -> AggrState:
  # Merge per-agent metrics and get the sample-count weights for weighted averaging.
  metrics, weights = aggregate_metrics([s.metrics for s in agent_states])
  metrics += multiclass_metrics(metrics, 3)
  return AggrState(
    params=weighted_fedavg([s.params for s in agent_states], weights),   # FedAvg
    metrics=metrics,
  )

# End of each iteration: produce the next round's ServerState.
def finalize(aggr_state: AggrState, inter_state: InterState) -> ServerState:
  return ServerState(model_params=aggr_state.params, round=inter_state.round + 1)
```

What's happening:

- `source()` turns the raw `Iris` dataset into the `Dict[str, Tensor]` your model trains on. It runs **once per round** (before training), under `no_grad`, over the agent's full local data. `forward()`, `loss()`, and `evaluate()` all receive a batch sliced from that dict — not the `Iris` object.
- `forward()` / `loss()` are TorchScript-compiled and run every training batch. `evaluate()` runs on the held-out test split at the configured stage and feeds a `MulticlassMetrics` accumulator.
- `load()` / `dump()` move weights (and metrics) between the agent and the server. `dump_params()` returns the trainable weights; `load_params(...)` restores them.
- The constructor declares the training config — optimizer, batch size, evaluation — by calling `super().__init__(flow=..., batch_size=...)`.
- The server callbacks (`init` → `prepare` → `aggregate` → `finalize`) form the FedAvg loop: ship weights to agents, average the trained weights (weighted by sample count via `weighted_fedavg`), fold the averaged metrics into `AggrState`, and produce the next `ServerState`.

## Reading order

1. [Model](model.md) — the `FederatedModel`, `source()`, `forward`/`loss`/`evaluate` on `Dict[str, Tensor]`, TorchScript constraints.
2. [Datasets](datasets.md) — `Dataset` subclasses, column descriptors (`Float()`, `Integer()`, …), the column API used inside `source()`.
3. [Transforming data in `source()`](virtual-datasets.md) — filtering, joins, scaling, categorical encoding, building auxiliary tensors.
4. [Federate config](federate-config.md) — `Flow`, optimizers, batch size, local epochs, evaluation.
5. [Metrics](metrics.md) — the metrics accumulators and server-side aggregation helpers.
6. [Server callbacks](server-callbacks.md) — `init`, `prepare`, `aggregate`, `finalize`.
7. [GPU support](gpu.md) — `gpu`, CUDA, MPS.
8. [External weights](external-weights.md) — `torch.load(...)` in `__init__` baking pretrained / frozen weights into the scripted artifact.
9. [RL recipes](rl-recipes.md) — PPO, DPO, DRPO, KTO with auxiliary tensors built in `source()`.
10. [Pitfalls](pitfalls.md) — TorchScript flat layers, multi-dataset alignment, dtype casts.

Lookup reference: [SDK reference](sdk-reference.md) — every public `ifed` class/method with a one-line description and example.

## Training features

PyTorch-specific knobs in the model constructor / `Flow`:

- [Evaluation](../../features/evaluation.md) — hold out a test split and compute metrics at configurable stages.
- [Optimizers](../../features/optimizers.md) — `Optimizer.Sgd` / `Adam` / `AdamW`.
- [Multi-epoch local training](../../features/multi-epoch.md) — `local_epochs=N` to trade communication for compute.
- [Reinforcement learning](../../features/reinforcement-learning.md) — PPO, DPO, DRPO, KTO with auxiliary tensors and auto-detected frozen reference policies.
- [Text tokenization](sdk-reference.md#tokenizer) — `ifed.Tokenizer.from_file` + `StringColumn.tokenize` for native (no-Python) HuggingFace tokenization; see the [pytorch-text-classification example](../../examples/README.md#pytorch).

## See also

- [SDK reference](sdk-reference.md) — every public `ifed` class/method.
- [Concepts](../../concepts.md) — federated lifecycle.
- [Examples](../../examples/README.md) — runnable PyTorch plans.
- [Troubleshooting](../troubleshooting.md) — error categories and remediation.
