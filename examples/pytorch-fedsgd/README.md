# Server-Side Adam with FedSGD

[IFED](../../README.md) / [Examples](../../docs/examples/README.md) / Server-Side Adam with FedSGD

Agents compute **gradients only** (no local optimizer step). The server
averages the gradients and applies **Adam** during finalization. This is
the purest form of server-side adaptive optimization — the server receives
true gradients, not pseudo-gradients approximated from weight differences.

## FedSGD vs FedAvg

| | FedSGD (this example) | FedAvg ([pytorch-fedavg](../pytorch-fedavg/README.md)) |
|---|---|---|
| Agent sends | Gradients | Updated weights |
| Server computes | Adam on averaged gradients | Adam on pseudo-gradient (old − avg) |
| `local_epochs` | Must be 1 | Can be > 1 |
| Communication rounds | More (one batch per round) | Fewer (multiple epochs per round) |
| Gradient quality | Exact | Approximated |

**When to use FedSGD**: communication is cheap (simulation, datacenter FL),
or you need exact gradient aggregation for correctness.

**When to use FedAvg**: communication is expensive (cross-device FL),
and you want more local work per round.

## How It Works

1. **prepare**: sends current model params to agents; passes old params +
   Adam state (m, v) through `InterState`
2. **federate**: agents run one forward+backward pass, return accumulated
   gradients (no `optimizer.step()`)
3. **aggregate**: average the gradients across agents
4. **finalize**: apply server-side Adam to the averaged gradients

```python
@staticmethod
def federate() -> FederateConfig:
  return FederateConfig(
    flow=Flow.Train(optimizer=None),  # FedSGD: collect gradients
    batch_size=32,
  )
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

- [pytorch-fedavg](../pytorch-fedavg/README.md) — FedAvg variant with local SGD + server-side Adam.
- [pytorch-iris-classification](../pytorch-iris-classification/) — basic FedAvg without server-side optimizer.
- [Federate config](../../docs/tasks/pytorch/federate-config.md) — `optimizer=None` for FedSGD.
