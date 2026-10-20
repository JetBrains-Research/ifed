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
ifed login --server https://ifed.example.org
```

The SDK uses the saved credentials and refreshes them automatically. It never opens an interactive login prompt. See [login](../../cli/login.md) for account and CI setup.

The scaffold accepts remote settings as script arguments:

```bash
uv run python plan.py --server https://ifed.example.org --population /hive --cardinality 2 --iterations 5
```

This requires two available agents in `/hive` with compatible Iris data. Use the population provided by your deployment; [`ifed browse`](../../cli/browse.md) helps check availability. Set `IFED_SERVER` to use the same URL across commands. Run `uv run python plan.py --help` for all scaffold options.

In your own script, the corresponding setup is:

```python
store = ifed.FederatedDatastore(server="https://ifed.example.org", population="/hive", cardinality=2)
with ifed.submit(plan, store, iterations=5) as task:
    print("Task:", task.task_id)
    state = task.result()
```

Here `plan` is the result of your builder. `state` is the final iteration's result. Save weights with `torch.save(state.params, "model.pt")`, or process metrics and custom results using ordinary Python.

To publish metrics across remote iterations, set `metrics="trackio"` on `submit()` or `session()`, emit values from a server callback, and open `task.metrics_url` when available. You can also export returned metrics to TensorBoard files locally. See [training metrics backends](../metrics-backends.md) for both paths.

## Share command-line options

Use `ifed.cli.run()` to add SDK options and shared error handling to your script:

```python
import argparse
import ifed

parser = argparse.ArgumentParser()
parser.add_argument("--optimizer", default="adamw")
parser.set_defaults(iterations=3, population="/hive")

def main(args):
    store = ifed.FederatedDatastore(**args.ifed.datastore)
    with ifed.submit(build(args.optimizer), store, **args.ifed.submit) as task:
        state = task.result()

if __name__ == "__main__":
    raise SystemExit(ifed.cli.run(main, parser=parser))
```

Here `build(optimizer)` is your plan builder. Your arguments remain at `args.optimizer`;
SDK arguments are mappings under `args.ifed.datastore`, `args.ifed.submit`, and
`args.ifed.session`. Read or change individual values as attributes, such as
`args.ifed.datastore.server`; each group also supports `**kwargs` unpacking.
The SDK includes type stubs for editor completion. The names `ifed` and `debug` are reserved.
Use `parser.set_defaults()` to change an
SDK option's default, rather than registering it yourself.

Options follow the SDK names: `--attach-to`, `--assign-delta`, `--platform`. Boolean options
have positive and negative forms, such as `--gpu` / `--no-gpu` and
`--cancel-on-exit` / `--no-cancel-on-exit`. Use `--progress auto`, `true`, or `false`.
Lists take space-separated values, for example `--engine-version '3.*' '4.*'`.
Dataset requirements use JSON objects: `--datasets '{"name":"Iris","min_count":30}'`.

Cardinality defaults to **1**. The CLI default for `args.ifed.datastore.server` is `None`,
selecting local execution. Explicit `local` also
normalizes to `None`. Other defaults come from the SDK signatures. Explicit CLI values
override `IFED_SERVER` and `IFED_POPULATION`, which override configured defaults.
New CLI-compatible SDK parameters appear automatically. Run your script with `--help`
to see the available options.

For local execution, construct a `LocalDatastore` when
`args.ifed.datastore.server is None`. The scaffold shows this
branch. Its synthetic-data example deliberately repeats its data according to cardinality;
the parser never changes local dataset assignments.

Sessions accept `**args.ifed.session`. Their iteration loop stays in your script, which
can read `args.ifed.submit.iterations` as its limit. Result saving and decisions such
as whether to wait also remain in your script.

`run` calls your function with parsed arguments and returns its exit code (`None` means
success). Failures print a red `Error:` message on stderr and return 1; interruption
returns 130, and argument errors exit with 2. Redirected output is plain text.
Connection errors identify the inaccessible server, including the artifact server when
applicable, without printing URL credentials or query parameters.

Pass `--debug` to preserve the original exception and full traceback. Its value is
`args.ifed.debug`; it is never forwarded to `submit`, `session`, or the datastore.
For errors your script catches itself, use `ifed.cli.print_error(error,
debug=args.ifed.debug)`. Parsing alone with `ifed.cli.parse_args()` does not install
error handling. Direct SDK calls still raise exceptions normally.

## Progress

By default, IFED updates a terminal bar or a Jupyter display while submitting, waiting or retrieving results. Terminal output shows the iteration, active phase and contribution count; the task link opens its workflow. The percentage describes workflow progress, not estimated time remaining.

Set `progress=False` on `submit` or `session` to disable the display. Set `progress=True` to also print status changes in noninteractive scripts. Use `task.result()` to wait and download under one display; a separate `wait()` is optional.

Reported agent failures appear in yellow below the task link; in notebooks, expand **Warnings** to see the categories and counts. Counts cover the current iteration while running and the whole task when it finishes. Other agents may still complete the task successfully.

Task execution errors still raise Python exceptions. Remote `task.status()` and `task.errors()` expose status and agent failure counts for diagnostics; see [troubleshooting](../troubleshooting.md).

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
