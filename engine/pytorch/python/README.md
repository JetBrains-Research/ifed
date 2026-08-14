# IFED PyTorch Python Packages

Three packages that implement the IFED PyTorch pipeline, developed together as a
[uv](https://docs.astral.sh/uv/) workspace.

| Package | pip name | import | Purpose |
|---------|----------|--------|---------|
| `sdk/` | `ifed-sdk` | `import ifed` | Everything client-side: plan types and DSL, compiler, server phases, agent runtime, local player |
| `abi/server/` | `ifed-server-abi` | `import ifed_server_abi` | Runtime ABI the executor loads a compiled server plan through |
| `abi/agent/` | `ifed-agent-abi` | `import ifed_agent_abi` | Ships the per-platform compiled C++ bridge |

Inside `ifed`:

| Module | Purpose |
|--------|---------|
| `ifed` | User-facing types and configuration DSL for task plans |
| `ifed.server` | `push_metrics` — live metrics from a server callback |
| `ifed.compiler` | Compiles `plan.py` into TorchScript artifacts + config JSON |
| `ifed.phases` | Runs server phases (prepare / aggregate / finalize) |
| `ifed.agent` | Agent-side training over the C++ libtorch bridge |
| `ifed.player` | Runs the full federated pipeline locally, end-to-end |

```
sdk ─ abi/agent     abi/server (standalone: no ifed, no torch declared)
```

`ifed-server-abi` is versioned independently of the shared `VERSION`, because the
executor pins it and the point of the split is that it moves rarely.

## Build & test

The packages form a uv workspace; one sync installs them all in editable mode:

```bash
uv sync --all-packages
uv run python -m pytest sdk/tests
```

Wheels are built via the `Makefile` (`make wheels`): platform-independent wheels
for `sdk`/`abi/server`, plus a per-platform `ifed-agent-abi` wheel carrying the compiled
C++ bridge.

## Compiling a plan

```bash
python -m ifed.compiler <plan_dir_or_file> <output_dir>
```

This writes `<output_dir>/agent/{model.pt,config.json}`, the server plan
(`<output_dir>/server/{callbacks.pkl,state_codec.pt}`), and — when the plan
defines `init` — `<output_dir>/init_state.pt`.

Task writers import only from `ifed`; the compiler and the phase runner inspect
plan objects structurally (duck-typed) rather than importing plan modules.
