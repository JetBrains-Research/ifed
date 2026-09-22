# GPU support

[IFED](../../../README.md) / [Docs](../../README.md) / [Tasks](../README.md) / [PyTorch](README.md) / GPU support

The PyTorch engine runs on GPU via **CUDA** (Linux) or **MPS/Metal** (macOS Apple Silicon). GPU support is transparent to the plan — the same `plan.py` runs on CPU and GPU; only the agent and `task.yaml` change.

## Backends

| Platform        | Backend     | Setup required                                                  |
|-----------------|-------------|-----------------------------------------------------------------|
| Linux x86_64    | CUDA 12.6   | `IFED_ALLOW_PYTORCH_CUDA=true` on the agent (downloads CUDA libtorch). |
| macOS arm64     | MPS (Metal) | None — standard libtorch ships with MPS.                        |
| Other           | CPU only    | —                                                               |

## Selecting the device

The top-level `gpu` field in `task.yaml` controls device selection:

```yaml
gpu: true     # force GPU; fails if unavailable
# gpu: false  # force CPU even on GPU-capable agents
# (omit) auto-detect: GPU if available, else CPU (default)
```

The agent reports its detected device at startup. The assigner uses `gpu` to filter eligible agents.

## Local execution

Use `device=` with `ifed.submit()` or `ifed.session()` and a `LocalDatastore`:

```python
with ifed.submit(plan, local_data, device="cpu") as task:
    state = task.wait().result()

with ifed.session(plan, local_data, device="mps") as session:
    state = session.step().result()
```

| Value | Behavior |
|-------|----------|
| `"auto"` (default) | Use CUDA, then MPS, otherwise CPU, as detected by the native runtime. |
| `"cpu"` | Always use CPU. |
| `"mps"` | Require Apple MPS. |
| `"cuda"` | Require NVIDIA CUDA. |

An unavailable explicit device fails before compilation; it never falls back to CPU.
Selection happens when the local task runs or the session first steps. The player
functions `play`, `play_plan`, `play_agent`, and `run_plan` accept the same option.
For remote runs, use `FederatedDatastore(gpu=...)`; a non-default `device=` is rejected.
This option selects model execution. Source preprocessing keeps the CPU-state
convention described below.

## Linux agent setup

Set `IFED_ALLOW_PYTORCH_CUDA=true` to download the CUDA-enabled libtorch variant. Without this flag, Linux agents always use CPU-only libtorch even if a GPU is present:

```bash
ifed agent ./my-store --server http://localhost:8080 --with-cuda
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

`ifed.Source` and `ifed.Mapper` read CPU dataset views. Keep their preprocessing tensor state as
ordinary CPU attributes, such as `self.scale = torch.tensor([[2.0]], device="cpu")`, and put
network layers in `net=`. Ordinary tensor attributes stay on CPU when the model moves to a GPU;
registered buffers and parameters move with it and can cause a device mismatch with the views.
See [CPU tensor state](sdk-reference.md#cpu-tensor-state) for a `build_train` example and
serialization details.

## See also

- [Model](model.md) — TorchScript constraints (apply identically on CPU and GPU).
- [task.yaml](../task-yaml.md) — `gpu` field.
- [CLI: agent](../../cli/agent.md) — how to start an agent.
- Example: [`examples/pytorch-builder/`](../../../examples/pytorch-builder/README.md).
- Internals: [`docs/dev/pytorch-engine.md`](../../dev/pytorch-engine.md).
