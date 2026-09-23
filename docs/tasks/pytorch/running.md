# Run and retrieve a task

[Docs](../../README.md) / [PyTorch](README.md) / Running

Build the plan in Python, select a datastore, and call `submit`. Use [sessions](sessions.md) when your script needs to decide what happens between iterations.

## Start locally

The [quickstart](quickstart.md) creates a script that runs without services:

```bash
uv run python plan.py
```

`LocalDatastore` runs the computation in your Python process. The first `task.wait()` or `task.result()` executes it. A local run checks your plan and data; it does not exercise remote agent discovery or network transfers.

## Select remote agents

Sign in once from a terminal:

```bash
ifed login
```

The SDK uses the saved credentials and refreshes them automatically. It never opens an interactive login prompt. See [login](../../cli/login.md) for account and CI setup.

The scaffold accepts remote settings as script arguments:

```bash
uv run python plan.py --server stgn --population /hive --cardinality 2 --iterations 5
```

This requires two available agents in `/hive` with compatible Iris data. Use the population provided by your deployment; [`ifed browse`](../../cli/browse.md) helps check availability. `prod`, `stgn` and explicit server URLs are supported. Run `uv run python plan.py --help` for all scaffold options.

In your own script, the corresponding setup is:

```python
store = ifed.FederatedDatastore(server="stgn", population="/hive", cardinality=2)
with ifed.submit(plan, store, iterations=5) as task:
    print("Task:", task.task_id)
    state = task.result()
```

Here `plan` is the result of your builder. `state` is the final iteration's result. Save weights with `torch.save(state.params, "model.pt")`, or process metrics and custom results using ordinary Python.

## Progress

By default, IFED updates a terminal bar or a Jupyter display while submitting, waiting or retrieving results. Terminal output shows the iteration, active phase and contribution count; the task link opens its workflow. The percentage describes workflow progress, not estimated time remaining.

Set `progress=False` on `submit` or `session` to disable the display. Set `progress=True` to also print status changes in noninteractive scripts. Use `task.result()` to wait and download under one display; a separate `wait()` is optional.

Execution errors still raise Python exceptions. Remote `task.status()` and `task.errors()` expose status and agent failure counts for diagnostics; see [troubleshooting](../troubleshooting.md).

## Stop waiting or leave work running

Remote `task.wait(timeout=60)` limits how long you wait. It raises `TimeoutError` without cancelling the task. `task.result()` itself has no timeout argument; call `wait(timeout=...)` first when you need one.

Closing a handle cancels unfinished remote work by default, including when an exception leaves a `with` block. To let the task continue after your script exits:

```python
with ifed.submit(plan, store, iterations=20, cancel_on_exit=False) as task:
    task_id = task.task_id
    print(task_id)
```

Keep the task ID and the plan code. `keep=True` retains local scratch files; it does not control remote cancellation. Explicit `task.cancel()` requests cancellation regardless of `cancel_on_exit`.

## Attach later

Rebuild the same local plan, select the original server, and supply its task ID:

```python
with ifed.submit(plan, store, attach_to=task_id, cancel_on_exit=False) as task:
    state = task.result()
```

Attachment waits for existing work; it does not create another task. Only the datastore's `server` matters for attachment. Creation settings such as `iterations`, population and metrics reporting do not change the existing task.

Keep the local plan compatible with the submitted one: it is used to decode results, while the remote task continues using its original plan. Local/remote plan compatibility is not automatically checked. Use `session(..., attach_to=...)` for tasks created with `session`.

If submission raises after the SDK receives a task ID, the exception carries `task_id` and `server` attributes for recovery. Check those before submitting again.

## Full simulation

Repository example launchers also support `./run.sh simulation`. This starts local services and agents, then runs the Python script against them. See [example setup](../../../examples/README.md). A simulator must remain running while its tasks execute.

Next: [sessions and notebooks](sessions.md), or the [execution reference](reference/execution.md).
