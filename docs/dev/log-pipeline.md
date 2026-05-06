# Log pipeline

[IFED](../../README.md) / [Docs](../README.md) / [Dev](README.md) / Log pipeline

Agents can forward task-scoped logs to the server for centralized debugging. End-to-end flow: agent's Logback appender → `/assigner/log:ingest` (oauth-agent gated, same credential as the rest of the assigner API) → assigner re-emits as structured JSON → GCP Cloud Logging.

## Agent side: Logback MDC appender

When `--share-log` is enabled, the agent attaches a custom Logback appender that:

1. Filters by MDC: only events emitted while `MDC.get("taskId")` is set are captured. The agent's task execution loop wraps `federate` etc. in an MDC scope; idle/polling logs are not captured.
2. Buffers events in memory (small bounded queue).
3. Periodically flushes a JSON batch via `POST /assigner/v2/log:ingest`. The `Authorization: Bearer …` header is attached by `AssignerClient`'s `DefaultRequest` plugin from the agent's `credential` (same one used for `task:request`/`propose`/`submit`).
4. Is fire-and-forget — failures are swallowed. Local console output is unaffected.

The captured level can be lower than the console level. With `--share-log-level DEBUG --debug=false`, the console stays at INFO but the remote appender captures DEBUG. Implementation in [`agent/core/`](../../agent/core/).

## API gateway: oauth-agent

[`auth/agent/`](../../auth/agent/) validates the credential — JWT against the JB License Manager JWKS, or API key against GCP. The Traefik route for `/assigner/v2/log:ingest` references this middleware, so an unauthenticated POST returns 401 before hitting the assigner. See [auth](auth.md).

## Assigner side: re-emit as JSON

The assigner's `AssignerCore` exposes a logger named `agent.logs`:

```kotlin
private val agentLog: Logger = getLogger("agent.logs")
```

For each entry in an ingested batch, it re-emits a structured JSON event on `agent.logs` with the original level, message, MDC context (taskId, iterationId, agentId), and source agent identifier. The assigner's stdout is captured by the GCP Cloud Logging agent, which routes events to Cloud Logging based on the JSON payload.

## GCP Cloud Logging filter

In Cloud Logging, queries use:

```text
jsonPayload.logger_name="agent.logs" AND jsonPayload.taskId="<task-id>"
```

The CLI wraps this with the `ifed task logs <task-id>` command, which adds tail/limit/since filtering and prints events in a readable form. See [CLI: task](../cli/task.md#task-logs).

## Reliability

- Fire-and-forget at the agent: assigner unreachable, rejected logs, network blips → agent continues normally.
- Bounded queue: if the agent produces logs faster than the assigner accepts them, the queue drops the oldest entries (preserves the agent's heap).
- No retries beyond the queue: at-most-once delivery.

This is acceptable because the local agent retains a complete copy via the standard console appender; remote logs are for centralized observability, not the source of truth.

## See also

- [`ifed agent` log sharing](../cli/agent.md#log-sharing) — CLI flags.
- [`ifed task logs`](../cli/task.md#task-logs) — querying.
- [Auth](auth.md) — `oauth-apikey` forwardAuth.
