# GPU support

[IFED](../../../README.md) / [Docs](../../README.md) / [Tasks](../README.md) / [PyTorch](README.md) / GPU support

The PyTorch engine runs on GPU via **CUDA** (Linux) or **MPS/Metal** (macOS Apple Silicon). GPU support is transparent to the plan — the same `plan.py` runs on CPU and GPU; only the agent and `task.yaml` change.

## Backends

| Platform        | Backend     | Setup required                                                  |
|-----------------|-------------|-----------------------------------------------------------------|
| Linux x86_64    | CUDA 12.4   | `IFED_ALLOW_PYTORCH_CUDA=true` on the agent (downloads CUDA libtorch). |
| macOS arm64     | MPS (Metal) | None — standard libtorch ships with MPS.                        |
| Other           | CPU only    | —                                                               |

## Selecting the device

`require.gpu` in `task.yaml` controls device selection:

```yaml
require:
  gpu: true     # force GPU; fails if unavailable
# require:
#   gpu: false  # force CPU even on GPU-capable agents
# (omit) auto-detect: GPU if available, else CPU (default)
```

The agent reports its detected device at startup. The assigner uses `require.gpu` to filter eligible agents.

## Linux agent setup

Set `IFED_ALLOW_PYTORCH_CUDA=true` to download the CUDA-enabled libtorch variant. Without this flag, Linux agents always use CPU-only libtorch even if a GPU is present:

```bash
IFED_ALLOW_PYTORCH_CUDA=true ifed agent http://localhost:8080 ./my-store
```

The flag is read once at agent startup. Restart the agent after changing it.

## macOS agent setup

None. Apple Silicon agents detect MPS automatically; the standard libtorch download includes MPS support.

## Data flow

1. Datasets are materialized as **CPU** safetensors on the agent's disk (one file per dataset).
2. The C++ training loop loads the model state dict and moves it to the target device.
3. Each batch is sliced from the CPU safetensors and transferred to the device per-batch during training.
4. After training, model weights are moved back to CPU before serialization.

You should not see device mismatch errors in `forward()`/`loss()` — by the time those run, both model and data are already on the target device.

## See also

- [Model](model.md) — TorchScript constraints (apply identically on CPU and GPU).
- [task.yaml](../task-yaml.md) — `require.gpu` field.
- [CLI: agent](../../cli/agent.md) — how to start an agent.
- Example: [`examples/pytorch-gpu/`](../../../examples/pytorch-gpu/README.md).
- Internals: [`docs/dev/pytorch-engine.md`](../../dev/pytorch-engine.md).
