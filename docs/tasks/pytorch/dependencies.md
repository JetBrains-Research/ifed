# Python Dependencies

[IFED](../../../README.md) / [Docs](../../README.md) / [Task writers](../README.md) / [PyTorch](README.md) / Dependencies

## How it works

Your task's `pyproject.toml` declares what Python packages your `plan.py` needs. You only list packages you directly import — not everything available on the server.

When you scaffold a new task (`ifed task pytorch my_task`), it starts with `torch` pinned to the server's version:

```toml
[project]
name = "my_task"
requires-python = ">=3.10"
dependencies = [
    "torch==2.11.0",
]
```

The server has a **catalog** of pre-installed packages (torch, numpy, safetensors, jinja2, etc.). Your `pyproject.toml` doesn't need to list them all — only the ones your code imports. If a package in your pyproject matches a catalog entry, the version must match exactly.

## Adding extra dependencies

Add any PyPI package that your `plan.py` imports:

```toml
dependencies = [
    "torch==2.11.0",
    "tabulate>=0.9",
]
```

When your task runs on the server, IFED detects packages not in the catalog (extras) and builds a per-task Python environment with them installed. Catalog packages are inherited from the pre-installed base — only extras are downloaded.

Constraints:
- Only **binary wheels** are installed (`--only-binary :all:`). Source distributions are rejected. If a package has no wheel for the executor's platform, the task will fail.
- Extras are installed with `--no-deps`. Declare transitive dependencies explicitly if needed.

## Syncing with a server

`ifed task sync` reconciles your `pyproject.toml` with the server's catalog and rebuilds your local `.venv`:

```bash
# Sync with the default server (prod)
ifed task sync my_task

# Sync with staging
ifed task sync my_task --server stgn
```

This updates catalog pins in your `pyproject.toml` to match the server's versions, preserves your extras, and recreates `.venv`.

## Pre-run validation

`ifed task run --server <X>` checks your `pyproject.toml` against the server's catalog before submitting:
- A catalog package with the wrong version → error, suggests `ifed task sync`
- A catalog package missing from your pyproject → no problem (you don't need to list packages you don't import)
- A package not in the catalog → treated as an extra, triggers per-task environment

## How `.venv` works

Each task has a `.venv` directory that your IDE uses for autocompletion.

- **Cache venv** at `~/.ifed/pytorch/cache/<server>/` holds the full catalog. Shared across tasks targeting the same server.
- **Task `.venv`** inherits from the cache and adds your extras.
- **Tool venv** at `~/.ifed/pytorch/tool/` is used by the IFED compiler internally.
