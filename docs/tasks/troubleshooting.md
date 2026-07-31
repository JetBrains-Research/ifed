# Troubleshooting

[IFED](../../README.md) / [Docs](../README.md) / [Tasks](README.md) / Troubleshooting

When a task fails, the CLI surfaces error counts grouped by `ErrorCategory`. Each category is a closed enum value reported by agents via `ErrorClassifier` — there are no free-form messages on the server side. This page maps each category to its likely cause and remediation.

For platform-side internals, see [error reporting](../dev/error-reporting.md).

## Categories

### `DATASET_UNAVAILABLE`

**What it means.** No stored dataset version on the agent matches the plan's record schema (or the count is below `minCount`).

**Likely causes.**

- The plan's record class fields don't match what the agent has stored.
- `task.yaml` pinned a `version` that doesn't exist locally.
- The agent has data but its schema lacks a field the plan needs.

**Remediation.**

- Verify the record class fields in `Plan.kt` / `plan.py` match what's been pushed.
- Drop the `version:` pin to use auto-resolution, or push a new version with the missing field.
- Use `ifed data list <store>` and `ifed data info <store>/<dataset>` to inspect the agent's local schemas.

### `ENGINE_CRASH`

**What it means.** The user-supplied plan code threw an unhandled exception during `federate()`.

**Likely causes.**

- A NaN/Inf gradient in the model.
- A TorchScript constraint violated at runtime (a shape mismatch the compiler couldn't catch).
- An assertion in user code.

**Remediation.**

- Re-run with `ifed task play <task>` to surface the error in eager mode.
- Inspect the agent's local logs (or share them via `--share-log`).

### `NETWORK`

**What it means.** Network-level error — can't reach the assigner or artifact storage.

**Remediation.**

- Verify the server `--server` selected is reachable — check that it is the one you meant, since it defaults to `prod`.
- Check the agent's outbound DNS / firewall rules.
- For deployed envs, check service health via the API gateway.

### `TIMEOUT`

**What it means.** A gRPC call exceeded its deadline. Most often a slow upload to artifact storage, a slow aggregate, or a stuck agent-to-server call.

**Remediation.**

- Check artifact storage health.
- For very large states, consider whether `iterations` and `cardinality` are reasonable.
- Look at the assigner's logs for `DEADLINE_EXCEEDED`.

### `OUT_OF_MEMORY`

**What it means.** The JVM (agent or server) hit OOM during the phase.

**Remediation.**

- Reduce `batch_size` in `FederateConfig`.
- For RL: lower `preprocess_context_size_limit_bytes` to fail fast, then engineer a smaller context.
- Increase the agent's heap via `JAVA_OPTS=-Xmx...`.
- For physical datasets, use `slice` to cap row count.

### `SANDBOX_FAILURE`

**What it means.** The sandbox worker process crashed or is unreachable. Indicates a bug in the engine or a sandbox configuration issue (e.g., on a platform where sandbox isolation isn't supported).

**Remediation.**

- Check the agent's local logs for the worker's stderr.
- For PyTorch: ensure libtorch dependencies are present (run the agent's diagnostic smoke test).
- File a bug if the sandbox profile is incorrect for your OS.

### `CHECKSUM_FAILED`

**What it means.** An artifact's stored checksum doesn't match its content. Usually a corrupted or partial download.

**Remediation.**

- Retry — this is often transient.
- If persistent, check artifact storage backend health.

### `INVALID_CONFIG`

**What it means.** A precondition in the plan or task spec was violated (e.g., `batch_size <= 0`, an `IllegalArgumentException` from `require()`).

**Remediation.**

- Review `task.yaml` and `simulation.yaml` for misconfiguration.
- Re-read `FederateConfig` constructor args for typos.

### `UNKNOWN`

**What it means.** Catch-all for anything `ErrorClassifier` couldn't categorize. The exception was real, but its shape didn't match any rule.

**Remediation.**

- Check agent logs (`ifed task logs <task-id>` or local stdout).
- File a bug with the exception type and class name — `UNKNOWN` is a hint that the classifier needs a new rule.

## See also

- [Error reporting](../dev/error-reporting.md) — internals and the `ErrorCategory` enum.
- [Running tasks](running.md) — `--plain` shows the error summary at the end.
- [CLI: task](../cli/task.md) — `task logs` for fetching agent logs.
- [Glossary](../glossary.md) — phase / category definitions.
