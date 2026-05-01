# GPU acceleration

[IFED](../../README.md) / [Docs](../README.md) / [Features](../../README.md#features) / GPU acceleration

Run training on a GPU instead of CPU. **CUDA** on Linux x86_64 (opt-in via `IFED_ALLOW_PYTORCH_CUDA=true`); **MPS/Metal** on macOS Apple Silicon (works out of the box). PyTorch only.

## How to use

In `task.yaml`:

```yaml
require:
  gpu: true       # force GPU (CUDA on Linux, MPS on macOS); fail if unavailable
# require:
#   gpu: false    # force CPU even on GPU-capable agents
# (omit) auto-detect: GPU if available, else CPU (default)
```

On a Linux agent, opt into the CUDA-enabled libtorch variant:

```bash
IFED_ALLOW_PYTORCH_CUDA=true ifed agent http://localhost:8080 ./my-store
```

The flag is read once at agent startup. macOS Apple Silicon detects MPS automatically — the standard libtorch download includes MPS support.

The agent reports its detected device at startup; the assigner uses `require.gpu` to filter eligible agents. Plan code is unchanged — datasets are materialized as CPU safetensors and transferred to the device per-batch during training.

## Example

[pytorch-gpu](../../examples/pytorch-gpu/README.md) — `require.gpu: true` task.

## Reference

- [GPU support](../tasks/pytorch/gpu.md) — backends, data flow, agent setup.
- [task.yaml: require.gpu](../tasks/task-yaml.md#requiregpu).
- [`ifed agent`: GPU agents](../cli/agent.md#gpu-agents).
- [Internals](../dev/pytorch-engine.md) — sandbox device mounts, libtorch variants.

## See also

- [Running tasks](../tasks/running.md) — GPU works in simulation and remote modes.
- [Reinforcement learning](reinforcement-learning.md) — RL training benefits the most from GPU.
