# Python Dependencies

[IFED](../../../README.md) / [Docs](../../README.md) / [Task writers](../README.md) / [PyTorch](README.md) / Dependencies

## pyproject.toml

Your task's `pyproject.toml` lists the Python packages your `plan.py` imports:

```toml
[project]
name = "my_task"
requires-python = ">=3.10"
dependencies = [
    "torch==2.11.0",
]
```

Packages that match the server's catalog must use the exact pinned version (`==`). Run `ifed task sync` to update pins when switching servers.

## Adding extra packages

```toml
dependencies = [
    "torch==2.11.0",
    "tabulate>=0.9",
]
```

Packages not in the server catalog are installed into a per-task environment on the executor. Only binary wheels are accepted.

## Syncing

```bash
ifed task sync my_task              # default server (prod)
ifed task sync my_task --server stgn
```

Updates catalog version pins in your `pyproject.toml` and rebuilds the local `.venv`.
