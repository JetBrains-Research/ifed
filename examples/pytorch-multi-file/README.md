# Multi-File PyTorch Plan

Demonstrates that a PyTorch plan can be split across multiple `.py` files
in the same directory. The framework loads `plan.py` as the entry point
and adds the plan directory to `sys.path` at both compile time and
agent runtime, so sibling-file imports work transparently.

## Layout

```
pytorch-multi-file/
├── plan.py        # entry point — server callbacks (init / prepare / aggregate / finalize) + test()
├── model.py       # FederatedModel with source / forward / loss
├── datasets.py    # Dataset subclasses (none here: data is generated)
├── task.yaml
├── simulation.yaml
└── type           # PYTORCH
```

`plan.py` does:

```python
from model import AgentState, BinaryClassifier
```

Both modules live next to `plan.py` and are imported as plain Python
modules. No package, no `__init__.py`, no `sys.path` configuration in
the plan itself.

## Why split a plan?

For small plans, a single `plan.py` is fine. Multi-file becomes useful
when:

- The model architecture is complex (transformer blocks, multi-head
  attention, etc.) and benefits from its own file.
- Several plans share dataset definitions — extract them to a sibling
  module and import the same `datasets.py` shape from each plan.
- Server-side logic and agent-side logic each grow large enough that
  reading them in one file becomes painful.

## Running

```bash
ifed task play .          # eager smoke test (runs plan.py:test())
ifed task run .           # simulate locally
ifed task run . --server stgn   # run against staging
```

The model's `source()` generates 128 binary-labelled 4-dim records per
agent; the model is a 2-layer MLP. Two agents per iteration, two
iterations, FedAvg aggregation.
