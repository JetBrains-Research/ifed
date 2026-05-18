# Server-Side Adam Optimizer

[IFED](../../README.md) / [Examples](../../docs/examples/README.md) / Server-Side Adam Optimizer

Agents train locally with **vanilla SGD** (stateless). The server maintains
**Adam optimizer state** (first and second moment estimates) across iterations
and applies it to the pseudo-gradient during finalization. This is the
FedAdam approach from the [Adaptive Federated Optimization](https://arxiv.org/abs/2003.00295) paper.

## Why Server-Side Optimization?

Adaptive optimizers like Adam maintain per-parameter state (momentum, variance
estimates). In federated learning, agents are reconstructed each iteration —
any local optimizer state is lost. Moving the adaptive optimizer to the server
solves this: the server persists across all iterations and can maintain state
indefinitely.

## How It Works

1. **prepare**: sends current model params to agents; passes old params + Adam
   state (m, v) through `InterState`
2. **federate**: agents train locally with vanilla SGD (no state to lose)
3. **aggregate**: standard FedAvg — average agent params
4. **finalize**: compute pseudo-gradient `delta = old_params - avg_params`,
   apply Adam update using the server's persistent m/v buffers

```python
def finalize(aggr_state, inter_state):
  t = inter_state.round + 1
  for k in aggr_state.params:
    delta = inter_state.old_params[k] - aggr_state.params[k]
    new_m[k] = beta1 * inter_state.m[k] + (1 - beta1) * delta
    new_v[k] = beta2 * inter_state.v[k] + (1 - beta2) * delta ** 2
    m_hat = new_m[k] / (1 - beta1 ** t)
    v_hat = new_v[k] / (1 - beta2 ** t)
    new_params[k] = inter_state.old_params[k] - lr * m_hat / (v_hat.sqrt() + eps)
```

## Setup

Run `ifed task init .` to install the IFED PyTorch environment from your default
server (prod). Use `ifed task init . --server stgn` to target staging instead.

## Running

```bash
ifed task test .
ifed task run .
```

## See also

- [pytorch-fedsgd](../pytorch-fedsgd/README.md) — FedSGD variant (gradient collection, no local epochs).
- [pytorch-iris-classification](../pytorch-iris-classification/) — basic FedAvg with vanilla SGD.
- [Federate config](../../docs/tasks/pytorch/federate-config.md) — optimizer and training configuration.
