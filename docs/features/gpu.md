# GPU acceleration

[IFED](../../README.md) / [Docs](../README.md) / [Features](../../README.md#features) / GPU acceleration

Run training on a GPU instead of CPU. **CUDA** on Linux x86_64 (opt-in via `IFED_ALLOW_PYTORCH_CUDA=true`); **MPS/Metal** on macOS Apple Silicon (works out of the box). PyTorch only.

## How to use

For a local Python run, use `ifed.submit(plan, store, device="auto")` or explicitly
select `"cpu"`, `"mps"`, or `"cuda"`. For remote execution, set
`ifed.FederatedDatastore(..., gpu=True)` to require GPU agents, `False` for CPU,
or omit it for automatic selection.

On a Linux agent, opt into the CUDA-enabled libtorch variant:

```bash
ifed agent ./my-store --server http://localhost:8080 --with-cuda
```

The flag is read once at agent startup. macOS Apple Silicon detects MPS automatically — the standard libtorch download includes MPS support.

The agent reports its detected device at startup; the assigner uses `gpu` to filter eligible agents. Plan code is unchanged — datasets are materialized as CPU safetensors and transferred to the device per-batch during training.

## Example

[pytorch-builder](../../examples/pytorch-builder/README.md) — local `--device` and remote `--gpu`/`--no-gpu` options.

## Reference

- [GPU support](../tasks/pytorch/gpu.md) — backends, data flow, agent setup.
- [task.yaml: gpu](../tasks/task-yaml.md#gpu).
- [`ifed agent`: GPU agents](../cli/agent.md#gpu-agents).
- [Internals](../dev/pytorch-engine.md) — sandbox device mounts, libtorch variants.

## See also

- [Running tasks](../tasks/running.md) — GPU works in simulation and remote modes.
- [Reinforcement learning](reinforcement-learning.md) — RL training benefits the most from GPU.
