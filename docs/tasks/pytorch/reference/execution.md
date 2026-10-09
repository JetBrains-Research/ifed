# Execution API

[PyTorch](../README.md) / [Reference](../sdk-reference.md) / Execution

Usage guides: [run a task](../running.md), [sessions](../sessions.md), [data](../datasets.md).

## `submit`

```python
submit(plan, datastore, *, attach_to=None, iterations=1,
       metrics=None, metrics_project=None, keep=False,
       cancel_on_exit=True, device="auto", progress="auto")
```

Returns a local or remote task handle. Remote creation compiles/uploads and starts the task; local execution starts on `wait()` or `result()`.

| Option | Contract |
|---|---|
| `attach_to` | Existing remote task ID. Uses the supplied local plan and the datastore's server. No new task or plan upload. |
| `iterations` | Positive iteration count for new tasks. |
| `metrics`, `metrics_project` | Remote reporting backend (`"trackio"` or `"stdout"`) and optional project; unavailable for local datastores. See [training metrics backends](../../metrics-backends.md). These do not replace builder metric registration. |
| `keep` | Retain local scratch files on close. |
| `cancel_on_exit` | Cancel unfinished remote work when closing the handle; independent of `keep`. |
| `device` | Local `auto`, `cpu`, `mps` or `cuda`. Remote creation uses datastore hardware requirements instead. |
| `progress` | `"auto"`: terminal/Jupyter display; `True`: also plain output in scripts; `False`: disabled. |

Creation options do not reconfigure an attached task. Attachment requires the original server, retained state and a compatible local plan. Compatibility is not automatically checked.

## `session`

```python
session(plan, datastore, *, attach_to=None, metrics=None,
        metrics_project=None, keep=False, cancel_on_exit=True,
        device="auto", progress="auto")
```

Returns a session handle. It has no iteration count; call `step()` to request work. `attach_to` must identify a session task, while `submit` must identify a managed task.

## Task handles

| Member | Contract |
|---|---|
| `task_id`, `url`, `metrics_url` | Identity and optional links. Local identity is `"local"`; links are `None`. |
| `work_dir` | Local scratch directory; may be `None` before local execution. |
| `result()` | Execute/wait and return decoded final state. Remote failures raise `TaskFailed`. No timeout argument. |
| `wait()` | Execute a local task and return its handle. |
| Remote `wait(timeout=None, poll=2.0)` | Wait for completion; timeout stops waiting, not the task. |
| Remote `status()` | Fetch a status dictionary. |
| Remote `progress()`, `errors()` | Fetch status and return progress text or failure counts. |
| Remote `cancel(force=False)` | Request whole-task cancellation; returns driver status. Local cancellation is unsupported. |
| `close()` | Clean scratch files and apply remote cancellation policy. Also called by context exit. |

Use normal Python for saving results. There is no export callback or handle `export()` method.

## Session handles and Future

`step(state=None)` starts a local iteration. Remote `step(state=None, *, cardinality=None, poll=2.0)` can also override cardinality for that iteration. Only one step may run per handle.

Each returns a `concurrent.futures.Future` containing that iteration's state or exception. A remote Future specializes `cancel()` to wait for confirmed iteration cancellation. `True` means cancelled; `.result()` then raises `CancelledError`. Completion or other failure can win the race and make cancellation return `False`. A local running Future cannot be cancelled.

`future.result(timeout=None)` waits for that Future; timeout does not stop work. `session.result()` waits for the latest Future and exposes its outcome, or returns initial state if no step exists. After a failed step, a new default step uses the last successful state. Keep explicit input state unchanged until the Future finishes.

Sessions expose `iteration`; remote sessions also provide `history(start=1, limit=100)` as raw records. Remote `session.wait()` is invalid: a session has no automatic final iteration. Use the Future or `session.result()`.

Local close waits for active work. By default, normal remote close finishes an idle session whose last step succeeded, returning that step's state as the final task result. Closing with active, failed, cancelled, or no steps cancels the task; exceptional context exit also cancels. `cancel_on_exit=False` leaves it running. Attached sessions follow existing latest work without requesting another iteration. Closed sessions reject new steps.

## `Plan`

`Plan(model, init, prepare, aggregate, finalize, input_dir=None, agent_schema=None)` holds computation code. All callbacks are required for an explicit plan; builders supply them. See [custom models](../custom-models.md).

`plan.name` identifies the model. `plan.init_state` computes and caches the initial state, filling a standard `params=None` slot with the builder network's initial weights for inspection/scoring. It does not submit a task.

`plan.loss(params, dataset, *, batch_size=None, device="cpu") -> float` scores a training builder's loss on local data without contacting agents. Pass a `BuiltInDataset`, `ParquetDataset`, or one of each required dataset in a list. It uses eval mode and all supplied source rows, with a row-weighted mean; this can differ from training loss, which spans changing weights and may use a holdout. `batch_size=None` follows the plan's batch size. Evaluation and collection plans have no loss to score.

For repeated scoring on data that fits in memory, load a null-free validation file once with the existing dataset constructor:

```python
import pyarrow.parquet as pq

table = pq.read_table("validation.parquet")
data = Iris.from_columns(**table.to_pydict())

for state in states:
    loss = plan.loss(state.params, data)
```

This retains the decoded data in memory and avoids repeated file reads. Tensor materialization and preprocessing still run for each score. Read the file again to pick up changes; there is no automatic dataset cache.

## `LocalDatastore`

`LocalDatastore(*, datasets=[])` accepts `BuiltInDataset` and `ParquetDataset` entries. List each dataset once per simulated agent; multiple dataset types must have equal numbers of entries. The nth entry of each type belongs to the nth agent. Prefer the typed [Dataset constructors](datasets.md#naming-the-data-a-script-runs-on).

## `FederatedDatastore`

Keyword-only fields:

| Field | Default | Meaning |
|---|---|---|
| `server` | `"prod"` | Alias or server URL. |
| `population` | `"/"` | Agent population. |
| `cardinality` | `1` | Agents per iteration; at least 1. |
| `assign_delta` | `0` | Iterations an agent sits out after contributing. |
| `datasets` | `None` | Infer requirements from the plan, or supply `FederatedDataset` entries. |
| `version` | `None` | Agent version requirement. |
| `cpu_count`, `memory_mb`, `disk_available_mb` | `None` | Minimum resources. |
| `gpu`, `gpu_memory_mb`, `gpu_name` | `None` | GPU policy and requirements. |
| `gpu_device` | `None` | Require `"cuda"` or `"mps"`; implies GPU execution and conflicts with `gpu=False`. |
| `sandbox_heap_mb` | `None` | Minimum sandbox heap. |
| `platform`, `arch` | `None` | Platform/architecture filters. |
| `engine_version` | `None` | Agent ABI version ranges; auto-pinned from the installed ABI when omitted. |
| `runtime_version` | `"*"` | Agent runtime requirement. |

`FederatedDataset(name, min_count=1, slice=None, version=None, alias=None)` describes remote data requirements. See [data constructors](datasets.md) for typed forms and local dataset descriptors.

## Exceptions

`ifed.DriverError` reports remote API/authentication failures. `ifed.TaskFailed` reports task/iteration failure. Time-limited waits raise `TimeoutError`; cancelled iteration futures raise `concurrent.futures.CancelledError`. Argument errors can occur before a handle or Future is returned.

If remote submission fails after a task ID is received, the exception carries `task_id` and `server` for recovery. See [attachment](../running.md#attach-later).
