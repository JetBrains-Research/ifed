# DRPO — Direct Reward Policy Optimization

[IFED](../../README.md) / [Examples](../../docs/examples/README.md) / DRPO — Direct Reward Policy Optimization

Federated DRPO example. Two agents each feed a rollout of
`(obs, action, reward)` experiences, train a linear policy with the
reward-weighted gradient + a KL-divergence penalty against a frozen
reference policy, and the server averages their policy weights each
round via FedAvg. The reference policy is held fixed across all
iterations.

## Setup

For editor support, run `uv sync` to create a user-managed `.venv`.

`ifed task run .` creates or reuses the task-local `.venv` for tool execution.
For local simulation, service files live under `~/.ifed/pytorch/env/sim/`.
Use `ifed task run . --server stgn` to run against staging.

Dependencies in `pyproject.toml` are checked against the target catalog when the task runs.

## What This Demonstrates

- **Reward-weighted gradient + KL penalty**:
  `-mean(log pi_theta(a|s) * r) + kl_coeff * mean(log pi_theta - log pi_ref)`
  — simpler than PPO (no clipped surrogate, no value baseline) but with
  RLHF-style regularization toward the reference.
- **Frozen reference model**: `self.ref_model = nn.Linear(...)` has
  `requires_grad_(False)` — IFED auto-excludes the frozen submodule
  from the federated state, so only trainable `policy.*` params travel
  between agent and server.
- **Reference log-probs in `source()`**: `source()` runs once per round
  (under `no_grad` in eval mode) before training. It computes the
  per-record reference log-prob (`ref_log_prob`) and returns it as an
  extra key in the data dict, so `loss()` reads it without re-running
  the reference policy.
- **Server callback wiring for ref weights**: `prepare()` stashes
  `ref_params` in `InterState`, `finalize()` re-attaches them to the
  averaged policy. This guarantees the ref is preserved verbatim across
  the federated round-trip even though aggregation only sees policy
  weights.

## How auxiliary tensors are computed

`source(self, exp)` transforms an agent's raw records into the tensor
dict that training consumes. It runs once per round, under `no_grad` in
eval mode, so it can use the current reference weights. DRPO uses it to
capture each record's reference log-prob:

```python
def source(self, exp: Experience) -> Dict[str, torch.Tensor]:
  obs = exp.obs.tensor()
  action = exp.action.tensor()
  dev = self.ref_model.weight.device
  ref_logits = self.ref_model(obs.to(dev))
  ref_log_probs = torch.nn.functional.log_softmax(ref_logits, dim=-1)
  ref_log_prob = ref_log_probs.gather(1, action.long().unsqueeze(1).to(dev)).squeeze(1)
  return {
    "obs": obs,
    "action": action,
    "reward": exp.reward.tensor(),
    "ref_log_prob": ref_log_prob.cpu(),
  }
```

`loss()` then reads `data['ref_log_prob']` alongside the model's forward
output — no second pass through `ref_model`, no separate preprocess step.
This is safe for DRPO because the reference is frozen by construction: the
server never updates `ref_model.*` (`finalize()` re-attaches the original
ref params to the averaged policy each round).

## Architecture

**Policy + Reference** — both single linear layers:

```
obs [B,4] -> Linear(4,2) -> logits [B,2]   (policy, trainable)
obs [B,4] -> Linear(4,2) -> logits [B,2]   (ref_model, frozen)
```

## Dataset

Each agent supplies `Experience` records:

```python
class Experience(Dataset):
  obs = Float(4)
  action = Integer()
  reward = Float()
```

- `obs` — 4-dim state vector
- `action` — discrete action in {0, 1}
- `reward` — `+1` if action matches `sign(sum(obs))`, else `-1`

For the eager test, play mode synthesizes these rows directly (see
[Running](#running)); a real task would point at a physical dataset.
A learnable policy converges toward "always take the action matching
sign(sum(obs))" — a trivial but non-randomly-satisfied policy.

## Configuration

| Parameter | Value | Why |
|-----------|-------|-----|
| `population` | `/hive` | Restricts to local agent-hive agents |
| `cardinality` | 2 | Two agents per round |
| `iterations` | 3 | Three federated rounds |
| `flow` | `Flow.Train` | Standard local-training flow |
| `optimizer` | Adam (lr=3e-3) | Standard policy-gradient optimizer |
| `local_epochs` | 2 | Two passes over the agent batch |
| `batch_size` | 32 | Set on `FederatedModel.__init__` |
| `kl_coeff` | 0.01 | KL penalty weight against `ref_model` |

The flow and batch size are passed to `super().__init__` in the model:

```python
super().__init__(
  flow=Flow.Train(optimizer=Optimizer.Adam(lr=3e-3), local_epochs=2),
  batch_size=32,
)
```

## Running

```bash
# Local smoke test (eager mode, no TorchScript compile)
ifed task play .

# Full simulation with hive agents (compiles plan, runs Temporal workflow)
ifed task run . --server simulation
```

Play mode feeds one synthetic rollout per agent via `play(...)`, passing
plain dicts (no `Record` construction):

```python
play(__file__, datasets=[
  {"Experience": make_experiences()},
  {"Experience": make_experiences()},
])
```

## Expected Output

`ifed task play .` prints the full `init -> prepare -> federate ->
aggregate -> finalize` cycle. After running, only the policy weights
(`policy.*`) change — the `ref_model.*` weights remain at their
`init()` values.

For a multi-iteration `ifed task run .`, the policy should learn to
prefer reward-positive actions while staying close to the reference.

## Extending

For a real DRPO workflow:
- Replace the synthetic rollout with a real dataset of transitions
  stepped from a Gym / Atari / custom environment.
- Initialize `ref_model` from a pretrained checkpoint inside `init()`
  instead of leaving it at random.
- Tune `kl_coeff` — too high and the policy stays glued to the ref;
  too low and the reward-weighted gradient can drift far from useful
  behavior.
- Swap `nn.Linear(4, 2)` for a deeper MLP — keep the `policy` /
  `ref_model` layers flat at the top level (no nested submodules) to
  satisfy the TorchScript compiler. See
  [pitfalls](../../docs/tasks/pytorch/pitfalls.md) on TorchScript
  limitations.

## See also

- [RL recipes](../../docs/tasks/pytorch/rl-recipes.md) — frozen reference + auxiliary tensors in `source()`.
- [Server callbacks](../../docs/tasks/pytorch/server-callbacks.md#threading-frozen-weights-through-interstate) — threading frozen weights through `InterState`.
- [pytorch-dpo](../pytorch-dpo/) — DPO counterpart.
- [Pitfalls](../../docs/tasks/pytorch/pitfalls.md) — flat-layers requirement.
