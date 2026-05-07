# GPU Training

[IFED](../../README.md) / [Examples](../../docs/examples/README.md) / GPU Training

Runs the Iris classifier on **GPU hardware** (CUDA on Linux, MPS/Metal on macOS).
The plan is identical to the basic Iris example — the only difference is
`require: { gpu: true }` in `task.yaml`.

## Setup

Run `ifed task init .` to install the IFED PyTorch environment from your default
server (prod). Use `ifed task init . --server stgn` to target staging instead.

The tool installs a server-defined set of allowed PyTorch packages into a shared
venv at `~/.ifed/pytorch/venv`. Your `<task>/.venv` is a symlink to it for IDE
auto-detection. Switching between prod and stgn re-initializes the shared venv.

`pyproject.toml` exists only for IDE auto-detection. Dependencies are managed
by the tool via the server's catalog — do not add a `[project.dependencies]`
section here.

## What This Demonstrates

- **GPU requirement**: `require.gpu: true` in `task.yaml` restricts the task to GPU-capable agents
- **Automatic device placement**: the C++ training loop moves model and batch tensors to the GPU
- **Cross-platform GPU**: works with both CUDA (Linux) and MPS (macOS) backends

## Prerequisites

This example requires a machine with GPU hardware:
- **Linux**: NVIDIA GPU with CUDA drivers, and `IFED_ALLOW_PYTORCH_CUDA=true` set at agent startup
- **macOS (Apple Silicon)**: MPS works out of the box with the standard libtorch

## How GPU Works in IFED

GPU support is transparent to the plan author — the same `plan.py` works on
both CPU and GPU. Device selection happens at the C++ training loop level:

```
task.yaml: require.gpu = true
    ↓
Agent matches requirement (has GPU capability)
    ↓
C++ bridge detects device:
  - CUDA available? → use "cuda"
  - MPS available?  → use "mps"
  - Neither?        → fail (gpu was required)
    ↓
Training loop:
  - model.to(device)
  - batch.to(device) for each batch
  - save_safetensors() calls .cpu() before serialization
```

## GPU Requirement Options

The `require.gpu` field in `task.yaml` has three modes:

| Value | Behavior |
|-------|----------|
| `true` | **Force GPU** — only assign to agents with GPU; fail if unavailable |
| `false` | **Force CPU** — never use GPU even if available |
| *(omitted)* | **Auto-detect** — use GPU if available, fall back to CPU |

Additional GPU-related requirements:
```yaml
require:
  gpu: true
  gpuMemoryMb: 8192    # minimum 8 GB VRAM
  gpuName: ["A100"]     # specific GPU model
```

## Sandbox GPU Access

When running in sandbox mode:
- **Linux**: NVIDIA devices (`/dev/nvidia*`) and driver libraries are mounted into the sandbox
- **macOS**: The sandbox profile allows IOKit and Metal framework access for MPS

## Environment Variables

| Variable | Description |
|----------|-------------|
| `IFED_ALLOW_PYTORCH_CUDA` | Set to `true` to download CUDA-enabled libtorch on Linux |
| `LIBTORCH_VARIANT` | Gradle build property: `"cpu"` (default) or `"cuda"` |

## Running

```bash
# Local smoke test (runs on CPU regardless of task.yaml requirements)
ifed task test .

# Simulation — requires GPU hardware on the machine
ifed task run .
```

> **Note**: `ifed task test` runs the `test()` function directly in Python,
> which does not enforce the `require.gpu` constraint. The GPU requirement
> is only enforced when running with real or simulated agents.

## See also

- [GPU support](../../docs/tasks/pytorch/gpu.md) — CUDA / MPS, `IFED_ALLOW_PYTORCH_CUDA`.
- [task.yaml](../../docs/tasks/task-yaml.md) — `require.gpu` field.
- [pytorch-iris-classification](../pytorch-iris-classification/) — same plan, no GPU.
