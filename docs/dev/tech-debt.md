# Tech debt

[IFED](../../README.md) / [Docs](../README.md) / [Dev](README.md) / Tech debt

Open work items, grouped by area. Items already resolved have been dropped from the historical list.

## Security and privacy

- Artifacts encryption.
- Artifacts compression.
- In Assigner API: auth/client token as JWT.
- Agent auth with JWT + JB tokens (see legacy impl).
  
## Observability

- Metrics.
- Traces.
- Setup [Temporal visibility](https://docs.temporal.io/self-hosted-guide/visibility).

## Correctness and resilience

- Handle cancels for tasks and assignments with proper cleanup.
- Run-as-new for Iterations to allow bigger populations.
- Make assign-to-submit timeout smarter (OR wait for a new agent protocol).
- Make DDoS protection: rate-limiting on assigner.
- Create heartbeat callback for execution engine aggregate function.
- Test the case when a client receives a non-zero state (current tests don't do it).
- Implement abort handling for the agent session: clean the agent state on it, send explicit unsubscribe signal to iteration workflow.
- Cleanup task work dir after completion.
- Cache plans locally in executor.
- Multi-level aggregation as in ODP.
- Read state size filter from a task (not globally).
- Sandbox workers fail to join their per-worker cgroup (`/sys/fs/cgroup/workers/ifed-worker-*`) on GKE COS — cgroup-v2 subtree delegation to the dropped uid (65534) doesn't grant `cgroup.procs` write — so the per-worker `IFED_SANDBOX_MEMORY_LIMIT_MB` / `PIDS_LIMIT` / CPU caps aren't enforced; only the pod-level k8s limit bounds a runaway agent. Surfaces as `WARN: failed to join cgroup` from `sandbox.sh.template`, passed through at DEBUG by `ProcessWorkerRuntime`. Fix the cgroup delegation in `agent/hive/entrypoint.sh` and `executor/server/entrypoint.sh` (enable `+memory +pids` in `cgroup.subtree_control` and make the per-worker dir writable by the worker uid), and add a startup check that fails loudly if the join doesn't take.

## API ergonomics

- Change `Sequence` to `Flow` in the aggregation/federate function.

## Build / runtime

- Use GraalVM for all the service images.
- [Replace JNI with WASM](https://jetbrains.team/blog/Using_Native_Libraries%2A_in_Java_Without_JNI%3A_The_GraalWasm_Approach) (currently blocked by TFF build fail).

## Dev experience

- Add a `--instances` flag to `ifed agent` — how many instances of the agent should be spawned (for testing purposes).

## See also

- [Architecture](architecture.md) — current state of services.
- [Contributing](../contributing/README.md) — how to pick one up.
