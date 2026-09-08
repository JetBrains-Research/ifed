# Python Dependencies

[IFED](../../../README.md) / [Docs](../../README.md) / [Task writers](../README.md) / [PyTorch](README.md) / Dependencies

## pyproject.toml

Your task's `pyproject.toml` lists the Python packages your `plan.py` imports:

```toml
[project]
name = "my_task"
requires-python = ">=3.10,<3.14"
dependencies = [
    "torch==2.14.0",
]
```

Packages that match the selected IFED catalog must use the exact pinned version (`==`). `ifed task run` validates those pins before compiling the plan.

Python 3.14 is excluded on purpose: IFED compiles plans with TorchScript, and PyTorch 2.14 reports it as unsupported there.

## Adding extra packages

```toml
dependencies = [
    "torch==2.14.0",
    "tabulate>=0.9",
]
```

Packages not in the server catalog are installed into a per-task environment on the executor. Only binary wheels are accepted.

## Local IDE environment

```bash
cd my_task
uv sync
```

This creates the same task-local `.venv` that `ifed task run` creates or reuses before compiling the plan.
