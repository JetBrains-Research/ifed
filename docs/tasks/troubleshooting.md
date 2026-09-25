# Troubleshooting

[IFED](../../README.md) / [Docs](../README.md) / [Tasks](README.md) / Troubleshooting

Start with the symptom and the change you can make. For a remote failure, keep the task ID and server so a platform maintainer can find the execution.

## Before submission

| Symptom | Try this |
|---|---|
| SDK version cannot be installed | Check the version in `pyproject.toml`. For an unpublished checkout, use [local SDK setup](../dev/pytorch-local-sdk.md). |
| Authentication required or expired credentials rejected | Run [`ifed login`](../cli/login.md) in a terminal, then retry. The Python SDK never prompts for login. |
| Model compilation fails | Run locally and inspect the first compilation error. Check [model compatibility](pytorch/model.md#model-compatibility) and [common mistakes](pytorch/pitfalls.md). |
| Parquet dtype mismatch | Match the file's field widths or cast them; see [data](pytorch/datasets.md#give-each-local-agent-its-own-data). |

## During a run

| Symptom | Try this |
|---|---|
| Waiting for agent contributions | Check population, cardinality, dataset names, row requirements and hardware filters with [`ifed browse`](../cli/browse.md). |
| Device mismatch | Keep preprocessing data and state on CPU; use [device selection](pytorch/gpu.md) for network execution. |
| Out of memory | Reduce batch size, input length or dataset slice; request suitable agent memory. If it persists, ask the operator to inspect worker limits. |
| Metric contribution skipped | Return all registered keys with finite values and consistent histogram boundaries; see [metrics](pytorch/metrics.md). |
| Wait timed out | Waiting stopped; work may still be running. Check [timeout and close behavior](pytorch/running.md#stop-waiting-or-leave-work-running) before resubmitting. |
| Session's latest result raises | Inspect the Future's error. A new step is an explicit attempt from the last successful state; see [sessions](pytorch/sessions.md#handle-failures-and-timeouts). |

## Categories

Agent failure reports include categories. These are clues, not a complete exception traceback.

| Category | Next action |
|---|---|
| `DATASET_UNAVAILABLE` | Check schema, version, minimum rows and dataset availability. |
| `ENGINE_CRASH` | Reproduce with local data; collect task and agent logs for the operator. |
| `NETWORK` / `TIMEOUT` | Check reachability; ask the operator to inspect storage and service health if repeated. |
| `OUT_OF_MEMORY` | Reduce workload or select agents with more memory. |
| `SANDBOX_FAILURE` | Ask the operator to check the agent runtime and sandbox. |
| `CHECKSUM_FAILED` | Report persistent download integrity failures with the task ID. |
| `INVALID_CONFIG` | Check Python builder/datastore arguments, or Kotlin task configuration. |
| `UNKNOWN` | Provide the task ID and available logs when reporting the failure. |

[Task status and logs](viewing-results.md#status-during-the-run) help identify where work stopped. Platform maintainers can continue with [error reporting](../dev/error-reporting.md) and [sandbox diagnostics](../dev/sandbox.md).
