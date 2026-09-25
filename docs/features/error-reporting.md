# Error reporting

[IFED](../../README.md) / [Docs](../README.md) / [Features](../../README.md#features) / Error reporting

Three operability features: closed-enum error categorization (no PII, no stack traces), a live progress TUI during long runs, and central log streaming via `--share-log` + `task logs`.

## How to use

**Categorized errors.** Automatic. Every agent failure during `FEDERATE`, `PROPOSE`, `UPLOAD`, `SUBMIT` is classified into one of nine categories and reported once per iteration:

```
DATASET_UNAVAILABLE  ENGINE_CRASH  NETWORK  TIMEOUT  OUT_OF_MEMORY
SANDBOX_FAILURE  CHECKSUM_FAILED  INVALID_CONFIG  UNKNOWN
```

Counts surface in `ifed task status`, Kotlin `ifed task run`, and the Python remote task handle's `errors()` method.

**Live progress.** `task run` (including `task run --resume`) renders a Mordant-framed live panel by default — iteration progress, agent counts, error counts. Force single-line carriage-return output with `--plain` (also automatic when stdout is not a TTY):

```bash
ifed task run my_task --resume <task-id> --plain
```

**Log streaming.** Forward task-scoped agent logs to Cloud Logging:

```bash
ifed agent ./my-store --server stgn --share-log --share-log-key <gcp-api-key>
# ...later...
ifed task logs <task-id> --follow
```

Only logs emitted **during task execution** are forwarded; idle/polling logs are not. Sharing failures don't destabilize the agent (fire-and-forget).

## Example

Kotlin runs show this in `ifed task run`; Python scripts expose remote status through their task handles. For log streaming and remote-cluster errors, see [Tasks: running](../tasks/running.md).

## Reference

- [Internals](../dev/error-reporting.md) — `ErrorClassifier`, wire flow, `IterationErrorStats`/`TaskErrorStats`.
- [`ifed task`](../cli/task.md) — `status`, `run`, `logs`.
- [`ifed agent`: log sharing](../cli/agent.md#log-sharing) — `--share-log` flags.
- [Log pipeline](../dev/log-pipeline.md) — Logback appender, MDC scoping, ingest endpoint.
- [Troubleshooting](../tasks/troubleshooting.md) — remediation per category.

## See also

- [Running tasks](../tasks/running.md) — TUI vs `--plain` for `task run --wait`.
- [Troubleshooting](../tasks/troubleshooting.md) — what each error category means and how to fix it.
