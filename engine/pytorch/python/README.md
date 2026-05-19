# IFED PyTorch Python Packages

Four standalone Python packages that implement the IFED PyTorch pipeline.

| Package | pip name | import | Purpose |
|---------|----------|--------|---------|
| `sdk/` | `ifed-pytorch-sdk` | `import ifed` | User-facing types and configuration DSL for task plans |
| `compiler/` | `ifed-pytorch-compiler` | `import ifed_compiler` | Compiles `plan.py` into TorchScript artifacts + config JSON |
| `runtime/server/` | `ifed-pytorch-server-runtime` | `import ifed_server` | Runs server phases (init / prepare / aggregate / finalize) |
| `runtime/agent/` | `ifed-pytorch-agent-runtime` | `import ifed_agent` | Python bindings over the C++ libtorch training loop (skeleton) |

No package declares a dependency on another. They are co-installed in the same
venv but remain independently buildable and testable.

## Build

Each package uses [Hatch](https://hatch.pypa.io/) as the build backend.
Requires Python ≥ 3.10 and PyTorch ≥ 2.0.

```bash
# Install all four in editable mode into a venv that already has torch
pip install -e sdk -e compiler -e runtime/server -e runtime/agent
```

Build wheels:

```bash
pip wheel --no-deps -w dist/ sdk compiler runtime/server runtime/agent
```

## Test

```bash
pip install pytest
pytest sdk/tests compiler/tests runtime/server/tests runtime/agent/tests
```

## Architecture

```
             ifed (SDK)
            ╱     |     ╲
     compiler  server-   agent-
               runtime   runtime
```

Task writers import only from `ifed`. The SDK's `federate()` function
discovers the other three packages at runtime (lazy import) and orchestrates
the honest production pipeline: compile → server phases → C++ training.
When the native packages are not installed it falls back to a pure-Python
eager loop.

The compiler and server-runtime inspect plan objects via duck-typing — they
never `from ifed import` anything. This keeps packages decoupled and
independently versionable.

## Playground

`playground/` contains a sample plan that exercises the SDK and compiler.

```bash
pip install -e sdk -e compiler -e playground

# Run in eager mode
python playground/plan.py

# Compile to TorchScript
python -m ifed_compiler playground/plan.py /tmp/model.pt /tmp/model_class.txt \
    --extract-config /tmp/config.json
```
