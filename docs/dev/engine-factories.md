# Engine factories

[IFED](../../README.md) / [Docs](../README.md) / [Dev](README.md) / Engine factories

An **engine** is a backend that compiles and executes a plan. Two factory strategies control how engines are instantiated, and three engine types implement the actual computation.

## Factories

| Factory                          | Module path                          | Behavior                                                      |
|----------------------------------|--------------------------------------|---------------------------------------------------------------|
| `InprocServerEngineFactory`      | [`engine/factory/inproc/`](../../engine/factory/) | Runs the engine in the same JVM process. No isolation.       |
| `SandboxServerEngineFactory`     | [`engine/factory/sandbox/`](../../engine/factory/) | Spawns isolated worker processes from an embedded JAR. Talks to them via protobuf RPC (`SandboxEngine` gRPC service). |

Same interface (`ServerEngineFactory`) — the choice is wired at service startup. In production, the executor uses the sandbox factory; tests and `task play` use inproc.

The agent has the same split: `InprocAgentEngineFactory` vs `SandboxAgentEngineFactory`.

## Engine types

| Type      | Module path                  | Mechanism                                                                |
|-----------|------------------------------|--------------------------------------------------------------------------|
| `KOTLIN`  | [`engine/kotlin/`](../../engine/kotlin/) | Reflection-based plan loading; dynamic protobuf serialization.       |
| `PYTORCH` | [`engine/pytorch/`](../../engine/pytorch/) | Python plan compiled to TorchScript (`.pt`); C++ libtorch training loop in a JNI bridge. |
| `TFF`     | [`engine/tff/`](../../engine/tff/)   | TensorFlow Federated plans via JNI.                                  |

Each plan declares its type via the `type` marker file (`KOTLIN` / `PYTORCH` / `TFF`).

## Sandbox protocol

The sandbox factory communicates with workers over a gRPC service defined in [`engine/sandbox/api/`](../../engine/sandbox/) — protobuf `SandboxEngine` service. Workers are spawned from an embedded JAR shipped inside the executor's runtime. See [sandbox](sandbox.md) for the layer breakdown (api / pool / isolation / proxies) and OS-level isolation profiles.

## See also

- [PyTorch engine](pytorch-engine.md) — internals of compile_plan / training_loop / LibtorchBridge.
- [Kotlin engine](kotlin-engine.md) — reflection-based loading.
- [Sandbox](sandbox.md) — process isolation.
- [Architecture](architecture.md) — where executor calls into the factory.
