# Choose a device

[Docs](../../README.md) / [PyTorch](README.md) / Devices

Use CPU, CUDA or Apple Silicon's MPS for network execution. Device selection differs between local runs and remote agent selection.

## Local execution

Pass `device` to `submit` or `session`:

```python
with ifed.submit(plan, store, device="cpu") as task:
    state = task.result()
```

Here `store` is a `LocalDatastore`. Choices are `"auto"` (default), `"cpu"`, `"mps"` and `"cuda"`. Automatic selection prefers an available GPU and falls back to CPU. Explicit selection fails if unavailable. It is checked when a local task executes or a session first steps.

`plan.loss(..., device="cpu")` defaults to CPU and also supports explicit local device selection.

## Remote execution

Select suitable agents through the datastore:

```python
store = ifed.FederatedDatastore(
    server="stgn", population="/hive", cardinality=2, gpu=True,
)
```

| `gpu` | Requested execution |
|---|---|
| `None` (default) | Use an available GPU, otherwise CPU |
| `True` | Require GPU-capable agents |
| `False` | Use CPU |

The agent platform determines CUDA or MPS. `gpu_memory_mb` and other [datastore requirements](reference/execution.md#federateddatastore) further restrict eligible agents. Do not pass a non-default `device=` for remote submission.

## Preprocessing stays on CPU

`Source` and `Mapper` read CPU dataset views. Put trainable layers in `net=` and keep fixed preprocessing tensors as ordinary CPU attributes:

```python
self.scale = torch.tensor([[2.0]], device="cpu")
```

This is a constructor fragment for a source object. Registered buffers and parameters move with the model and can conflict with CPU dataset tensors. See [preprocessing](virtual-datasets.md) for a source example.

IFED transfers network batches to the selected device. If custom code creates tensors during `forward` or loss computation, derive their device from the inputs rather than assuming CPU.

For agent installation and native GPU setup, see [developer documentation](../../dev/pytorch-engine.md#gpu-detection). The [training example](../../../examples/pytorch-builder/README.md) exposes local `--device` and remote `--gpu` options.
