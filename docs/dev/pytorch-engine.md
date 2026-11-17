# PyTorch engine

[Docs](../README.md) / [Platform developers](README.md) / PyTorch engine

This page describes how the Python SDK, server runtime and native agent execute a plan. Task authors should start with the [PyTorch guides](../tasks/pytorch/README.md).

## Authoring and compilation

The mainstream entry point is an explicit Python `Plan`, usually created by a builder. A script constructs it and calls `submit` or `session`; Kotlin CLI directory discovery does not own this path.

1. [Builders](../../engine/pytorch/python/sdk/src/ifed/builder/__init__.py) assemble a `FederatedModel` around a network, source, loss/evaluation functions and strategy. They derive dataset bindings, metric registration and `AgentSchema` from these components.
2. [Compiler](../../engine/pytorch/python/sdk/src/ifed/compiler/compiler.py) accepts the model and callbacks explicitly. It resolves/binds the agent schema and bundles the callbacks.
3. [Analysis](../../engine/pytorch/python/sdk/src/ifed/compiler/analyze.py) reads flow, model methods, datasets and state annotations. [Transpilation](../../engine/pytorch/python/sdk/src/ifed/compiler/transpile.py) generates the module used by TorchScript, including dataset-view access.
4. The compiler scripts and saves the agent model, writes JSON configuration, builds a [state codec](../../engine/pytorch/python/sdk/src/ifed/compiler/codec.py), and serializes the initial state.

The output directory contains `agent/model.pt`, `agent/config.json`, `server/callbacks.pkl`, `server/state_codec.pt` and, when supplied, `init_state.pt`. Compiler output directories are recreated during compilation, so use a dedicated build directory.

[FederateConfigJson.kt](../../engine/pytorch/common/src/main/kotlin/FederateConfigJson.kt) represents the agent configuration on the JVM side. It is a runtime configuration contract, not a user task YAML format.

## Server callbacks and state

[`_serverplan.py`](../../engine/pytorch/python/sdk/src/ifed/_serverplan.py) wraps callbacks with file-based adapters and delegates serialization to [ifed-server-abi](../../engine/pytorch/python/abi/server/src/ifed_server_abi/__init__.py). The runtime reference set is currently `cloudpickle`, `ifed_server_abi`, `numpy` and `torch`; other captured Python code is bundled by value where supported. This does not turn arbitrary native dependencies or external files into deployable assets.

Direct call-time SDK imports in callbacks are rejected. A [dry run](../../engine/pytorch/python/sdk/src/ifed/_dryrun.py) exercises the bundle on synthetic state in a subprocess without the SDK import path. It has a 30-second timeout and covers only paths reached by that state. `Compiler(verify=False)` skips this additional exercise, not the runtime requirements.

The serializer rejects captured `ifed.remote` objects, including when verification is disabled. SDK helpers imported at module scope can be called by name (`from ifed import X`) or through static module attributes (`import ifed; ifed.X`). Attribute discovery includes nested functions and class bodies, closure references, import aliases, and literal `getattr` calls. Only the referenced SDK attributes are serialized, leaving unrelated client state and runtime locks out of the bundle.

Dynamic SDK module access and SDK modules stored in defaults, class or instance attributes, or containers are rejected because their required attributes cannot be determined. User helper modules that capture SDK modules must be imported by helper name (`from helpers import pool`) so their functions can be inspected. Packaging failures identify the callback phase, source location, and captured dependency; see the [callback constraints](../tasks/pytorch/server-callbacks.md#callback-constraints).

[`_wire.py`](../../engine/pytorch/python/sdk/src/ifed/_wire.py) and the codec define typed state conversion. The server uses [PytorchServerEngine](../../engine/pytorch/server/src/main/kotlin/PytorchServerEngine.kt) and [PytorchServerBridge](../../engine/pytorch/server/src/main/kotlin/PytorchServerBridge.kt) to invoke prepare, aggregate and finalize through embedded CPython. Initialization for the Python submission path is evaluated locally and uploaded as initial state.

Agent input/output state is distinct from server-only intermediate state. See the [callback state flow](../tasks/pytorch/server-callbacks.md#state-flow) for the author contract. Built-in aggregation validates agent contributions against the declared [schema](../../engine/pytorch/python/sdk/src/ifed/agent_schema.py), and skips invalid contributions according to the strategy's budget.

## Native agent execution

[PytorchAgentEngine](../../engine/pytorch/agent/src/main/kotlin/PytorchAgentEngine.kt) materializes datasets, extracts the agent bundle and invokes the [LibtorchBridge](../../engine/pytorch/agent/src/main/kotlin/LibtorchBridge.kt). The C++ [training loop](../../engine/pytorch/agent/src/main/cpp/training_loop.cpp):

1. Loads the scripted model, selects the device and loads incoming agent state.
2. Opens CPU dataset views and calls `source` once, then releases the engine's dataset references. Unused columns and null masks can be freed before training; source outputs and model attributes retain any shared storage they still reference.
3. Validates source row dimensions, counts and training/evaluation partition sizes. Training/evaluation slice named tensors into batches and transfer batches to the execution device; collect flow proceeds to the contribution without forward/backward training.
4. Calls `dump` and serializes the outgoing state, excluding frozen parameters from parameter updates.

Training and evaluation require a nonempty source dictionary of tensors with a
leading row dimension, equal row counts, and at least one row. Violations report
`SOURCE_EMPTY`, `SOURCE_RANK_INVALID`, or `SOURCE_ROW_COUNT_MISMATCH` at
`SOURCE_PREPARATION`, before optimizer creation. Configured holdout evaluation
requires nonempty training and holdout partitions; otherwise the agent reports
`INSUFFICIENT_ROWS_FOR_HOLDOUT`. These reports include bounded public source-field
names, types and shapes, without tensor values. Empty collection output remains
valid and proceeds to `dump()`.

The native configuration reader accepts only positive integer batch sizes or `-1`
(the SDK's `batch_size=None`), and training epochs in `1..INT_MAX`. Gradient-only
training requires exactly one epoch. Invalid settings report
`INVALID_CONFIGURATION`. Batch indexes use 64-bit arithmetic and advance to the
clipped batch end, preventing overflow with large batch sizes.

Evaluation and training with shuffling disabled copy non-contiguous dense tensors
and device transfers directly from a row slice. Dense batch fields retain independent
contiguous storage, preserving source data and other fields when model code modifies
a batch in place. Contiguous CPU tensors, non-strided layouts such as sparse tensors,
and shuffled training retain indexed gathers.

An agent with an empty source reports a failed attempt and does not contribute or
retry that iteration. The iteration continues accepting other eligible agents
until it has enough contributions; an empty source does not by itself terminate
the task or guarantee that a replacement agent is available.

Models load on CPU and run source preprocessing there, including registered buffers and frozen layers. Training and evaluation then move the model to the selected execution device before creating the optimizer; dataset outputs remain on CPU and transfer per batch. Collection-only execution stays on CPU. Local loss scoring resets its cached model to CPU before every source call and follows the same device order.

Native training progress is selected per call: JVM agents retain heartbeat and epoch logs, while the Python SDK disables these lines and uses its own progress renderer. Neither the SDK nor the native library redirects process stdout or changes its buffering; explicit user-code prints and unrelated thread/process output remain visible. Structured failure diagnostics are independent of progress output.

The local Python player uses the same native agent ABI. It is not an eager Python approximation of the training loop. Its orchestration and server phases run locally, without remote service assignment or artifact transport.

On the JVM agent, `TaskExecutor.execute` returns an owned `TaskResult`. Callers must
use `execute(...).use { result -> ... }` and keep that scope open through proposal,
upload and submission. Each execution owns a unique attempt directory; closing
the result removes the entire directory without following symlinks. Execution
failure and cancellation clean the directory before propagating the error.
Cleanup errors are suppressed behind an existing failure; after a completed
submission they are logged without reporting a new task failure. Forced agent
termination bypasses these scopes and requires separate recovery.

Both JVM engines register each dataset reader in a `ResourceScope` immediately
after acquisition. The scope closes readers in reverse order, including when a
later version fails to open, and attempts every close even if one throws.

The ABI manifest `engine/pytorch/agent/native-api.json` is authoritative.
After changing it, run `python3 engine/pytorch/agent/generate_bindings.py` to generate
both the C header (`training_loop.h`) and ctypes declarations. The generator reads
JSON, without parsing C/C++ source. Native and wheel builds reject stale generated
files. JNI declarations
live in `NativeBridge.java`; CMake generates their JNI header with `javac -h` and
compiles the implementation against it.

Both loaders check a contract fingerprint and the native PyTorch version before
training or device detection. The JVM fingerprint covers both the C interface and
Java declarations. Python selects the exact supported OS/architecture filename
under `IFED_BRIDGE_PATH` or the wheel's `_native` directory. Old libraries without
the discovery exports and incompatible contracts fail at loading. Rebuild the
native libraries and agent ABI wheel together when the interface changes.

Source/editable Python installs require an explicit `IFED_BRIDGE_PATH`; they
reject the legacy source-tree `ifed_agent_abi/_native` payload before attempting
to load it. From the repository root, run
`make -C engine/pytorch/python build-native`, then set the override to the absolute
`engine/pytorch/agent/build/native-libs` path for direct pytest and IDE runs.
`make -C engine/pytorch/python test` sets the override but does not rebuild the
bridge. Rebuild after changing native sources or upgrading Torch. Any legacy
source `_native` directory can be removed; builds leave it untouched. Wheel
builds exclude that source payload and include only the selected build library.
Installed wheels continue to load their bundle without an override. The ABI and
Torch version checks run after `dlopen`, so an explicit override must point at a
bridge built against the active Torch version.

The exact `torch` dependency in `engine/pytorch/python/abi/agent/pyproject.toml`
owns the PyTorch build version. Gradle derives libtorch downloads and native
compatibility metadata from it; Docker builders install that same version.
Update the SDK and executor pyprojects to match when upgrading PyTorch.
Gradle configuration and wheel build targets reject conflicting pins before
building. Run `make -C engine/pytorch/python check-torch-versions` to check them
independently. Examples inherit Torch through the SDK rather than pinning it again.

JNI entry points preserve pending Java exceptions and release UTF buffers and
stage observers on every exit. Unexpected C++ allocation failures become
`OutOfMemoryError`; other C++ failures become `IllegalStateException` with fixed
messages. Run `./gradlew :engine:pytorch:agent:testJniBoundary` for injected JNI
failure checks; these also run with the agent module's native test tier.

The low-level Python `agent.train` accepts six arguments; the unused `cache_dir`
parameter has been removed.

Tokenization uses an [IFED-owned Rust FFI wrapper](../../engine/pytorch/agent/src/main/rust/src/lib.rs) around Hugging Face's `tokenizers` crate, pinned by Cargo. Invalid configuration, invalid UTF-8 and encoding failures return fixed status codes that C++ converts into exceptions without dependency error text or input values. Rust unwind panics are caught at the FFI boundary; allocator aborts and segmentation faults still require process isolation. Rust's standard panic hook remains active, so caught unexpected panics can still write diagnostic text to local stderr.

Run the wrapper tests with `make -C engine/pytorch/python test-tokenizers`. The SDK tokenizer tests also exercise malformed inputs in subprocesses and verify that subsequent tokenization succeeds.

Native datasets require dense CPU tensors with a row dimension and equal row counts across numeric and string columns. Numeric dtypes match the safetensors reader; categorical metadata requires `int64` columns, including vector-valued columns. Column names cannot overlap between numeric and string storage. Null masks and filter masks must be one-dimensional CPU boolean tensors matching the row count. Construction makes non-contiguous inputs contiguous; integer join keys must be one-dimensional `int64` tensors.

String columns carry their row null masks independently of the dataset. Dataset
construction attaches supplied string masks to new views of the byte storage and
retains masks from existing string views when none are supplied. Materializers
continue to encode nulls and empty strings as zero bytes; the mask distinguishes
them. Python in-memory string columns accept `None` and emit the same null masks
as Parquet and JVM materialization. `StringColumn.get()` now returns `Optional[str]`, so task code must check for
`None` before using string operations, and existing TorchScript plans using this
method must be recompiled. Null masks survive hashing and categorical conversion;
null tokenization rows skip encoding and remain padding with zero attention.

Join and filter boundaries recheck shared tensor metadata and storage bounds. String reads also verify that the shared byte buffer still covers its original extent. Concurrent mutation during an operation remains unsupported. These checks produce fixed validation messages without field names or data values. Run `make -C engine/pytorch/python test-dataset-sanitizers` for the native boundary harness under ASan/UBSan; prebuilt libtorch and Rust dependencies are not instrumented by this target.

## GPU detection

Startup diagnostics first run Kotlin and an explicitly CPU-bound PyTorch probe.
If CPU PyTorch works, a fresh worker detects CUDA or MPS and trains explicitly on
that device. The probes run sequentially in a one-worker diagnostic pool; both
processes are stopped after probing. Each probe has its own 120-second deadline.
A GPU detection error, allocation failure, timeout, or worker crash leaves the
CPU result intact and advertises GPU as unavailable. Caller cancellation still
cancels diagnostics.

The PyTorch diagnostic trains a fixed one-record dataset (`x=1`, `y=2`) for one
SGD step at learning rate 0.01. Before exporting state, its scripted `dump()`
checks weight 1.02 and bias 0.02 within floating-point tolerance. Unchanged,
incorrect, and non-finite values fail the probe. Diagnostics therefore exercise
forward, backward, optimizer update, and state export on the selected device.

The reported PyTorch engine capability represents CPU availability; GPU fields
represent the independently tested accelerator. Automatic tasks use CPU when no
verified GPU device is available. Requirements select the permitted execution
mode; see the [task device guide](../tasks/pytorch/gpu.md).

Apple Silicon's standard native distribution supports MPS. Linux CUDA requires an appropriate CUDA libtorch build and the agent's `IFED_ALLOW_PYTORCH_CUDA=true` configuration. Sandbox GPU access also needs device/library permissions; see [sandbox](sandbox.md) and [agent CLI](../cli/agent.md).

## Agent dependency bootstrap

The agent requests the native dependency version bundled in `bridge-version.txt`.
A missing requested artifact or transient download failure leaves bootstrap pending;
local dataset collection continues and the runtime retries with backoff. Each attempt
fetches a fresh manifest so expired download access can be renewed. Invalid manifests,
checksum mismatches, and invalid packages fail initial creation with a typed dependency
reason. Cancellation propagates without marking the engine ready. Engine diagnostics
run only after dependency installation succeeds.

`DependencyResolver.resolveAll()` returns a `DependencyInstallation` with the worker's
dependency and library directories. Under `<cacheDir>/dependencies-v2`, packages live
at `packages/<name>/<sha256>`. Downloads and extraction use unique staging directories;
the storage layer verifies the archive checksum, and the resolver checks required
platform bridge/libtorch files before atomically publishing the package. Installers
coordinate through an OS file lock and a JVM mutex. A subsequent installer removes
abandoned staging directories while holding that lock.

Each agent gets a separate `views/<id>/{deps,lib}` tree of links to its selected packages.
The complete view is published atomically and stays fixed for that agent's lifetime;
workers also have read-only access to the package directory. New installations never
replace files beneath existing workers. Closing the agent removes its view after
closing the worker pool. Completed packages remain cached; views left by a killed agent
are not automatically reclaimed. Do not remove cached packages while agents are using them.
The old `<cacheDir>/deps` and `<cacheDir>/lib` layout is left untouched and is not used as
a fallback for the requested build.

`IFED_BRIDGE_PATH` uses a private view pointing at the developer's existing build directory
and skips remote resolution. That source directory remains developer-managed rather than
immutable; stop agents before rebuilding or removing its libraries.

## Build variants

Native builds use `LIBTORCH_VARIANT` (Gradle property or environment), with CPU as the default and CUDA available on supported Linux targets. [Local SDK setup](pytorch-local-sdk.md) builds host wheels. See [build prerequisites](build.md) and the [agent build](../../engine/pytorch/agent/build.gradle.kts) for native resolution and packaging.

## Local development

The [Python workspace](../../engine/pytorch/python/README.md) owns SDK/ABI builds and tests. For an explicit compiler call, use `Compiler(output_dir=..., input_dir=...).compile(model=..., init=..., prepare=..., aggregate=..., finalize=...)`. It returns artifact paths; ordinary user scripts should let `submit`/`session` invoke it.

Low-level `play_plan(plan, ...)` and `run_plan(plan, ...)` in [the player](../../engine/pytorch/python/sdk/src/ifed/player/__init__.py) execute explicit plans. Legacy directory-oriented helpers remain implementation compatibility surfaces; new documentation and examples use explicit plans. Do not recreate directory discovery in the submission path.

## Incoming agent state limits

The executor limits each agent-state download to 16 GiB while streaming from
artifact storage. Exceeding the limit removes the partial file and fails the
aggregation without retrying. This is an executor download limit; it does not
limit direct uploads to GCS or other artifact-storage backends.

Before decoding an agent state, the PyTorch server engine streams its ZIP
contents into a regenerated archive with a 16 GiB total unpacked-byte limit.
This covers both TorchScript archives and the ZIP payload inside IFED states.
It counts actual decompressed bytes across all entries, including strings and
tensor data, rather than trusting archive size metadata. Plain CPKL states are
bounded by their byte size. Temporary checked copies are removed after the phase,
including on failure. Regenerating the archive avoids handing unchecked ZIP data
to PyTorch and uses a 64 KiB copy buffer. IFED payloads also need a temporary copy
without their eight-byte header so Java can read PyTorch's ZIP64 offsets.

These are per-submission byte limits, not a round-wide disk budget or a bound on
decoded Python/PyTorch memory. Linux production workers use a cgroup memory limit
(`IFED_SANDBOX_MEMORY_LIMIT_MB`) that includes native allocations. macOS and Linux
without delegated cgroups only set JVM limits, which do not bound PyTorch memory.
Direct SDK/local Python execution does not pass through these server checks.
The SDK validates incoming field types but does not impose container-element or
string-specific budgets.


## Related implementation

[SDK execution and progress](pytorch-sdk.md) covers client ownership, attachment and rendering. [Engine factories](engine-factories.md) and [sandbox](sandbox.md) cover process isolation.
