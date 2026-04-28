# PyTorch engine

[IFED](../../README.md) / [Docs](../README.md) / [Dev](README.md) / PyTorch engine

The PyTorch engine ([`engine/pytorch/`](../../engine/pytorch/)) compiles user `plan.py` files into TorchScript artifacts, runs server callbacks in embedded CPython, and runs agent training in a C++ libtorch loop via JNI.

## Plan compilation: `compile_plan.py`

[`engine/pytorch/common/src/main/resources/compile_plan.py`](../../engine/pytorch/common/src/main/resources/compile_plan.py) does the heavy lifting:

1. Imports the user's `plan.py`.
2. Finds the single `nn.Module` subclass and the `@staticmethod federate()` to extract `FederateConfig`.
3. **Inspects `forward(self, ...)` and `loss(self, ...)`** signatures via `inspect.signature` + `get_type_hints`. For each parameter typed with a `Dataset` subclass, records the dataset name in `forward_params` / `loss_params`.
4. **Rewrites the body** of `forward`/`loss`/`preprocess`: `data.field_name` (where `data: Iris`) is rewritten to unpack from a flat `Dict[str, Tensor]` argument that crosses the TorchScript boundary.
5. Runs `torch.jit.script` on the rewritten module. The output is a `.pt` file.
6. **Auto-detects frozen params** via `_detect_frozen_param_prefixes(model)` — scans `named_parameters()`, finds `requires_grad=False`, and emits `exclude_param_prefixes` (coalesced top-level prefixes) + an `exact_params` list. The C++ saver uses these to drop frozen weights before serialization.
7. Compiles virtual dataset builders (`make()` methods on `Dataset` subclasses) into separate scripted modules. Builder bodies are rewritten so `cls.X` / `self.X` references normalize to `self.X`, and `Foo.Record(...)` constructor calls are rewritten to NamedTuple calls.
8. Writes `config.json` (a `FederateConfigJson`) alongside the `.pt` file with all metadata: optimizer, batch size, datasets schemas, forward/loss/preprocess bindings, exclude_param_prefixes.

## Config types: `FederateConfigJson.kt`

[`engine/pytorch/common/src/main/kotlin/FederateConfigJson.kt`](../../engine/pytorch/common/src/main/kotlin/FederateConfigJson.kt) is a Jackson-typed Kotlin model of the JSON written by `compile_plan.py`. It replaces the old `Map<String, Any?>` shuffle. Both the tool (during plan create) and the agent (during federate) deserialize through the same types.

## C++ training loop: `training_loop.cpp`

[`engine/pytorch/agent/src/main/cpp/training_loop.cpp`](../../engine/pytorch/agent/src/main/cpp/training_loop.cpp) is the libtorch-based runner:

- Loads the scripted model (`torch::jit::load`).
- Iterates the configured `local_epochs` × `num_batches`.
- For each batch: slices the safetensors columns by index, builds a flat `Dict[str, Tensor]` per dataset, calls `model.run_method("forward", ...)`, then `model.run_method("loss", ...)`, backward, optimizer step.
- For RL: invokes `preprocess()` once per round under `torch::NoGradGuard`, materializes the context dataclass output (the `preprocess()` return type) as columns, slices them per batch alongside the data.
- Builders run record-by-record via `model.run_method("make", ...)` with `Optional` return — `IValue::isNone()` signals filter (transformer) or stop (generator).
- At save time, drops keys matching `exclude_param_prefixes` or in `exact_params`.

Device selection: model and batch tensors are moved to the target device (`cuda` / `mps` / `cpu`). Datasets stay as CPU safetensors on disk; per-batch transfer.

## Agent engine: `PytorchAgentEngine.kt`

[`engine/pytorch/agent/.../PytorchAgentEngine.kt`](../../engine/pytorch/agent/) ties it together on the agent side:

1. Materializes datasets as safetensors files in the work dir.
2. Runs builders (transformers/generators) by feeding records to the scripted `Builder` modules.
3. Calls into `LibtorchBridge` (JNI → `training_loop.cpp`) with the model `.pt`, the safetensors paths, and `config.json`.
4. Reads back the saved updated `state_dict` and returns it as the agent's `AgentState`.

## GPU detection

[`engine/pytorch/agent/src/main/kotlin/LibtorchBridge.kt`](../../engine/pytorch/agent/src/main/kotlin/LibtorchBridge.kt) calls into C++:

- `pytorch_gpu_device()` returns `"cuda"`, `"mps"`, or `"cpu"`.
- `pytorch_gpu_device_name()` returns a human-readable name.

The check runs a real forward+backward pass on the device to prove it works (not just `torch.cuda.is_available()`). The detection happens once at agent startup; `Requirements.gpu` in the task spec selects the actual device.

## Build variants

```bash
# CPU build (default)
./engine/pytorch/agent/deploy.sh linux-x86_64

# CUDA 12.4 build
./engine/pytorch/agent/deploy.sh linux-x86_64 --variant cuda
```

`LIBTORCH_VARIANT` (Gradle property or env var) is read by the build; `IFED_ALLOW_PYTORCH_CUDA=true` is read by the agent at runtime to opt into the CUDA libtorch download.

## See also

- [Engine factories](engine-factories.md) — Inproc vs Sandbox dispatch.
- [Sandbox](sandbox.md) — what wraps the worker process.
- [PyTorch model](../tasks/pytorch/model.md) — the user-facing surface.
- [GPU support (task-side)](../tasks/pytorch/gpu.md) — the user-facing flag.
