# Manage dependencies

[Docs](../../README.md) / [PyTorch](README.md) / Dependencies

Your script runs in a normal Python environment. Put its dependencies in `pyproject.toml` and let `uv` create the environment.

## Install the SDK

The scaffold pins the SDK version and configures its package index:

```toml
[project]
name = "my-task"
version = "1.0.0"
requires-python = ">=3.10,<3.14"
dependencies = ["ifed-sdk==6.0.0"]

[[tool.uv.index]]
name = "jetbrains_fed"
url = "https://packages.jetbrains.team/pypi/p/fed/python/simple/"
```

For an unpublished version, use the [local SDK setup](../../dev/pytorch-local-sdk.md). Run `uv sync` for your editor, or `uv run python plan.py` to prepare the environment and run the script. The SDK already pins a compatible PyTorch version.

## Add packages for your script

Use `uv add package-name` for packages you need while constructing a model, loading local data or plotting results. For example, a script can use Transformers to construct a network and pass a [traced network](../../../examples/pytorch-text-session/README.md) to the builder.

Installing a package locally does not install it on agents. Agent computation must use supported tensor and IFED column operations; arbitrary Python packages cannot run inside a source or loss function.

## Server callbacks

Keep callback helpers importable at module scope. In particular, import `ifed` names at the top of the file rather than inside callbacks. Submission checks callback packaging before creating the task, but cannot exercise every data-dependent path.

The remote executor supplies its own Python runtime. Your `pyproject.toml` is not a request to install arbitrary packages there. Use supported runtime packages for callback execution, and avoid callbacks that depend on external files or native extensions present only on your machine. See [callback constraints](server-callbacks.md#callback-constraints); packaging details belong in [engine development](../../dev/pytorch-engine.md#server-callbacks-and-state).
