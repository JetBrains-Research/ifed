# Sandbox

[IFED](../../README.md) / [Docs](../README.md) / [Dev](README.md) / Sandbox

The sandbox spawns isolated worker processes that execute plan code (PyTorch model, Kotlin DSL). The executor and agent talk to workers over a protobuf gRPC service.

## Layers

[`engine/sandbox/`](../../engine/sandbox/) is divided as follows:

- `api/` — protobuf definitions: `SandboxEngine.proto` defines the RPC surface (init/prepare/aggregate/finalize/federate).
- `pool/` — worker pool. Maintains a warm pool, recycles workers, enforces concurrency limits.
- `isolation/` — OS-level isolation profiles. macOS uses `sandbox_init` / `sandbox-exec` (the macOS sandbox profile lang). Linux uses seccomp + user/mount namespaces.
- `server/proxy/` — server-side `ServerEngine` proxy that forwards calls into the sandbox.
- `agent/proxy/` — agent-side `AgentEngine` proxy.

## Worker lifecycle

1. The pool spawns a worker as a child JVM (or native binary, for PyTorch C++ bridge), passing the embedded JAR as classpath.
2. The worker boots, opens its gRPC port, registers with the parent.
3. Calls flow over gRPC. Each call is one-shot: a fresh worker for `prepare`, another for `federate`, etc. (configurable).
4. On error or quota breach, the pool kills and respawns the worker.

## macOS sandbox profile

The macOS profile allows: filesystem reads under the work dir; outbound network (artifact storage); IOKit and Metal framework access (for MPS GPU). Denies: `/etc`, `/Users` writes, arbitrary fork/exec.

## Linux isolation

User namespaces + bind mounts confine the worker. When `IFED_ALLOW_PYTORCH_CUDA=true`, `IsolationConfig.gpuEnabled` causes the sandbox to mount `/dev/nvidia*` devices and NVIDIA driver library paths into the worker. Without this, the worker sees no GPU even if the host has one.

## Memory budgets

`IsolationConfig.memoryLimitMb` is the only memory configuration setting. The
worker derives its JVM heap as one quarter of that total, direct memory as one
sixteenth, and materialization as half of the heap. This split applies to both
agent and server workers and leaves headroom for native allocations within the
total. Existing callers therefore receive a smaller JVM heap than before.

Linux enforces the total through a delegated cgroup's `memory.max`; macOS and
Linux without delegation enforce only the JVM heap/direct limits. Agent
diagnostics expose that distinction through `sandboxMemoryLimitEnforced`.
See [agent configuration](agent-sdk.md#configuration) for the total-budget default,
and the scope of dataset memory estimates.

## GPU access

- **CUDA (Linux)** — gated by `IFED_ALLOW_PYTORCH_CUDA=true`. Mounts NVIDIA devices into the worker.
- **MPS (macOS)** — the sandbox profile allows IOKit and Metal framework access.

## Sandbox engine RPC

`SandboxEngine` (the gRPC service) is the boundary. Server-side: `engine/sandbox/server/proxy/` packages the request, sends it to a worker. Worker-side: dispatches into the appropriate engine type (`KotlinServerEngine` / `PytorchServerEngine`).

## Failure modes

When the worker process crashes or its gRPC channel breaks, the proxy throws a `StatusException` / `StatusRuntimeException`. The agent's [`ErrorClassifier`](error-reporting.md) categorizes these as `SANDBOX_FAILURE` (or `TIMEOUT` if the failure is `DEADLINE_EXCEEDED`). If the worker's cgroup records an OOM kill, the pool instead raises `WorkerMemoryLimitException`, which classifies as `OUT_OF_MEMORY`. Workers exit on JVM heap exhaustion and are recycled after transport failure.

## See also

- [Engine factories](engine-factories.md) — `SandboxServerEngineFactory` is what dispatches into here.
- [PyTorch engine](pytorch-engine.md) — what runs inside the sandbox for `PYTORCH`.
- [Error reporting](error-reporting.md) — `SANDBOX_FAILURE` category.
