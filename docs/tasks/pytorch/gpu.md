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
    server="https://ifed.example.org", population="/hive", cardinality=2, gpu=True,
)
```

| `gpu` | Requested execution |
|---|---|
| `None` (default) | Use an available GPU, otherwise CPU |
| `True` | Require GPU-capable agents |
| `False` | Use CPU |

The agent platform determines CUDA or MPS. `gpu_memory_mb` and other [datastore requirements](reference/execution.md#federateddatastore) further restrict eligible agents. Do not pass a non-default `device=` for remote submission.

Set `gpu_device="cuda"` or `gpu_device="mps"` on `FederatedDatastore` to require
that backend. This implies GPU execution, excludes agents with a different or
unknown backend, and conflicts with `gpu=False`. SDK argument parsing exposes
the same setting as `--gpu-device`.

## Dtype compatibility and CPU fallback

Before uploading or creating a remote task, the SDK validates compiled model
parameter and buffer dtypes against the requested backend. Generic GPU tasks use
the common CUDA/MPS contract; IFED does not silently narrow them to CUDA.
`complex128` requires CPU or CUDA. Collection-only plans stay on CPU.

MPS execution converts `float64` model parameters, buffers, and source outputs to
`float32` by default, after CPU preprocessing. CPU/CUDA execution and stored data
retain their original precision. Parameter and gradient exports retain the plan's
declared dtype so mixed-device aggregation stays compatible; widening the exported
values does not recover lost precision. To avoid conversion, use `gpu=False` or
`gpu_device="cuda"` remotely, or `device="cpu"` / `device="cuda"` locally.

Successful agent submissions carry structured conversion warnings. The server
aggregates warnings from accepted contributions, and the SDK displays them in
yellow with affected public fields and an avoidance hint. Failed or declined
contributions do not report warnings. Agent failures appear separately in red.
`task.warnings()` returns aggregated warnings for a remote task.

Local `device="auto"` and remote `gpu=None` permit CPU fallback for remaining
unsupported MPS dtypes. A known MPS double-precision error arising from tensors
created dynamically during training or evaluation triggers one fresh CPU attempt
using the original model and input state. Other execution failures retain their
normal failure behavior.

Explicit local `device="mps"` or `device="cuda"`, remote `gpu=True`, and an
explicit remote `gpu_device` prohibit CPU fallback. A missing required GPU fails
instead of silently selecting CPU. MPS dtype failures report the reason and,
when known, public parameter, buffer, or source names with dtype and shape.

Pre-publication checks cover known model tensor dtypes. They cannot prove
compatibility of every operation or tensor constructed from private data at
runtime, so runtime checks still apply. No parameter values or raw native error
messages are included in remote diagnostics.

## Preprocessing stays on CPU

`Source` and `Mapper` run on CPU dataset views, with model parameters and registered buffers on CPU during preprocessing. Put trainable layers in `net=`. Fixed preprocessing tensors can be registered buffers:

```python
self.register_buffer("scale", torch.tensor([[2.0]]))
```

This is a constructor fragment for a source object. Frozen preprocessing layers also run on CPU. After preprocessing, training and evaluation move the model to the selected device and transfer each network batch there. Collection-only execution stays on CPU. Local `plan.loss()` follows the same order on every call, including when switching devices. See [preprocessing](virtual-datasets.md) for a source example.

IFED transfers network batches to the selected device. If custom code creates tensors during `forward` or loss computation, derive their device from the inputs rather than assuming CPU.

## Traced network portability

Task writers are responsible for a traced network's device compatibility. IFED
moves model parameters, registered buffers and batches to the selected device;
it does not rewrite device choices captured by `torch.jit.trace`.

For example, this code reads `x.device` in Python during tracing:

```python
def forward(self, x):
    return x + torch.ones(x.shape, device=x.device)
```

Tracing it with CPU inputs captures a CPU device constant. Moving the traced
model to MPS or CUDA does not change that constant, so the addition can fail
with a device mismatch. Tracing on a GPU can likewise produce a graph that
cannot run on CPU. Calling `.cpu()` before saving moves weights and buffers,
but does not make captured device choices portable.

Prefer `torch.jit.script` when the network supports it: scripting can preserve
device selection from the runtime input. When tracing, use tensor operations
that inherit the input's device, such as `ones_like` or `zeros_like`, where they
express the intended computation:

```python
def forward(self, x):
    return x + torch.ones_like(x)
```

Test the traced network on every intended backend, including backward execution
for training. If its graph contains fixed device choices, trace for the intended
backend and select compatible agents. For CPU-only remote execution, set
`gpu=False` on `FederatedDatastore`; `gpu=True` requires a GPU but does not
distinguish CUDA from MPS. The [text session example](../../../examples/pytorch-text-session/README.md)
traces for the chosen local device and restricts remote runs to CPU.

For agent installation and native GPU setup, see [developer documentation](../../dev/pytorch-engine.md#gpu-detection). The [training example](../../../examples/pytorch-builder/README.md) exposes local `--device` and remote `--gpu` options.
