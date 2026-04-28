# Monitoring

[IFED](../../README.md) / [Docs](../README.md) / [Deploy](README.md) / Monitoring

## Service logs

Service stdout flows into GCP Cloud Logging via the standard GKE logging agent.

Staging combined view: [https://cloudlogging.app.goo.gl/3yDX9AhbQQpWXDPG8](https://cloudlogging.app.goo.gl/3yDX9AhbQQpWXDPG8)

## Agent task logs

Agents that run with `--share-log` forward their task-scoped logs to the assigner, which re-emits them as JSON on its `agent.logs` logger. They land in Cloud Logging with payload key `jsonPayload.logger_name="agent.logs"`.

Query:

```text
jsonPayload.logger_name="agent.logs" AND jsonPayload.taskId="<task-id>"
```

The CLI wraps this:

```bash
ifed task logs <task-id>
```

See [log pipeline](../dev/log-pipeline.md).

## Metrics and traces

Tracked in [tech debt](../dev/tech-debt.md) — not yet wired.

## Temporal visibility

Open question — see [Temporal visibility](https://docs.temporal.io/self-hosted-guide/visibility) and the [tech-debt entry](../dev/tech-debt.md). Currently we rely on the Temporal UI for inspection.

## See also

- [Operations](operations.md) — DB access, log tailing.
- [Log pipeline](../dev/log-pipeline.md) — internals of `--share-log`.
- [`ifed task logs`](../cli/task.md#task-logs) — CLI wrapper.
