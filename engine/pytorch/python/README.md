# IFED PyTorch Python Packages

Six packages that implement the IFED PyTorch pipeline, developed together as a
[uv](https://docs.astral.sh/uv/) workspace.

| Package | pip name | import | Purpose |
|---------|----------|--------|---------|
| `sdk/` | `ifed-sdk` | `import ifed` | User-facing types and configuration DSL for task plans |
| `compiler/` | `ifed-compiler` | `import ifed_compiler` | Compiles `plan.py` into TorchScript artifacts + config JSON |
| `server/` | `ifed-server` | `import ifed_server` | Runs server phases (init / prepare / aggregate / finalize) |
| `agent/` | `ifed-agent` | `import ifed_agent` | Agent-side training over the C++ libtorch bridge |
| `native/` | `ifed-native` | `import ifed_native` | Ships the per-platform compiled C++ bridge |
| `player/` | `ifed-player` | `import ifed_player` | Runs the full federated pipeline locally, end-to-end |

Dependency graph (`sdk`, `server`, and `native` are otherwise standalone):

```
player ─┬─ sdk
        ├─ compiler ─ native
        ├─ server
        └─ agent ──── native
```

## Build & test

The packages form a uv workspace; one sync installs them all in editable mode:

```bash
uv sync --all-packages
uv run python -m pytest sdk/tests compiler/tests server/tests
```

Wheels are built via the `Makefile` (`make wheels`): platform-independent wheels
for `sdk`/`compiler`/`server`/`agent`/`player`, plus a per-platform `ifed-native`
wheel carrying the compiled C++ bridge.

## Compiling a plan

```bash
python -m ifed_compiler <plan_dir_or_file> <output_dir>
```

This writes `<output_dir>/agent/{model.pt,config.json}`, the extracted server
plan, and — when the plan defines `init` — `<output_dir>/init_state.pt`.

Task writers import only from `ifed`; the compiler and server inspect plan
objects structurally (duck-typed) rather than importing the SDK, keeping the
packages decoupled and independently versionable.
