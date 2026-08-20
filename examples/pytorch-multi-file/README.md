# Multi-File PyTorch Plan

Demonstrates that a PyTorch plan can be split across multiple `.py` files
in the same directory. The compiler loads every `.py` in the plan directory
and adds that directory to `sys.path`, so sibling-file imports like
`from model import ...` / `from datasets import ...` resolve transparently.
The server plan it emits carries the callbacks as a pickled bundle — no
sources travel to the server.

There is no required `plan.py`. The server callbacks
(`init` / `prepare` / `aggregate` / `finalize`) live in `server.py`,
the `FederatedModel` lives in `model.py`, and `Dataset` subclasses live in
`datasets.py`.

## Layout

```
pytorch-multi-file/
├── server.py        # server callbacks (init / prepare / aggregate / finalize) + __main__ (play mode)
├── model.py         # FederatedModel with source / forward / loss
├── datasets.py      # Dataset subclasses (none here: data is generated)
├── pyproject.toml   # Python dependencies (for IDE support)
├── task.yaml
├── simulation.yaml
├── Makefile
└── README.md
```

`server.py` does:

```python
from model import AgentState, BinaryClassifier
```

Both modules live next to `server.py` and are imported as plain Python
modules. No package, no `__init__.py`, no `sys.path` configuration in the
plan itself.

## Why split a plan?

For small plans, a single file is fine. Multi-file becomes useful when:

- The model architecture is complex (transformer blocks, multi-head
  attention, etc.) and benefits from its own file.
- Several plans share dataset definitions — extract them to a sibling
  module and import the same `datasets.py` shape from each plan.
- Server-side logic and agent-side logic each grow large enough that
  reading them in one file becomes painful.

## Running

```bash
ifed task play .                      # eager smoke test (runs the __main__ entry)
ifed task run . --server simulation   # simulate locally
ifed task run . --server stgn         # run against staging
```

`ifed task play .` (and `make play`) runs the `__main__` entry — the single
`.py` defining `if __name__ == "__main__"` (here, `server.py`).

The model's `source()` generates 128 binary-labelled 4-dim records per
agent; the model is a 2-layer MLP. Two agents per iteration, two
iterations, FedAvg aggregation.
