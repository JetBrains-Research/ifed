# GPU execution

[Docs](../README.md) / [Features](../../README.md#features) / GPU

PyTorch tasks can execute networks on CUDA or Apple Silicon MPS. Choose a local device with `submit(..., device=...)`, or select remote agents with `FederatedDatastore(gpu=...)`.

- [Device guide](../tasks/pytorch/gpu.md) — local/remote settings and preprocessing constraints.
- [Training example](../../examples/pytorch-builder/README.md) — command-line device options.
- [Agent setup](../dev/pytorch-engine.md#gpu-detection) — native builds and GPU detection.
