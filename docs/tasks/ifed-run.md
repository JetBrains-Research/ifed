# Running scripts with `ifed run`

[IFED](../../README.md) / [Docs](../README.md) / [Task writers](README.md) / ifed run

`ifed run` wraps a **Python script that drives one or more interactive IFED tasks** from an
ordinary local loop. It resolves a single target for the script, injects it as `IFED_SERVER`,
and owns every task the script creates for the script's lifetime — cancelling anything still
open when the script exits or you press Ctrl-C.

This is the supervisor for the researcher-driven SDK lifecycle (see
[federated-client](../dev/federated-client.md)). It is **not** the same as
[`ifed task run`](running.md): `ifed task run` runs one folder-based plan to completion;
`ifed run` supervises an arbitrary Python program that may create many tasks.

```bash
ifed run [run-flags] <script> [script-args]
```

The first non-option token is the script path. Runner flags come before it; every remaining
argument is forwarded to the script unchanged, including arguments that start with `-`.

## Choosing a target

Exactly one target is used, in this order:

| How | When |
|---|---|
| `--server <url\|alias>` | Drive a running deployment. Aliases resolve like `ifed task run --server`. |
| `--simulate <simulation.yaml>` | Start and **own** a local IFED stack from an explicit spec. |
| *(nothing)* | Discover the nearest `simulation.yaml` upward from the script to the git root and simulate it. |

`--server` and `--simulate` are mutually exclusive. Whichever target is chosen, the resolved
endpoint is injected as `IFED_SERVER`; a pre-existing `IFED_SERVER` in your environment is
**never** inherited, so the script always talks to the target you named here.

Your script should take the injected endpoint and *not* start its own simulation. The typical
shape works both ways — plain `python` for an explicit `ifed.Simulation`, or `ifed run` for a
supervised one:

```python
with contextlib.ExitStack() as stack:
    endpoint = args.endpoint or os.environ.get("IFED_SERVER")
    if endpoint is None:
        endpoint = stack.enter_context(ifed.Simulation([...]))
    client = stack.enter_context(ifed.Client(server=endpoint))
    ...
```

Creating an `ifed.Simulation` while running under `ifed run` is an error — the runner already
owns the endpoint.

```bash
ifed run --simulate simulation.yaml main.py                    # owned local stack
ifed run --server http://localhost:55004 main.py --population /hive
ifed run examples/functional-regression/main.py                # discover simulation.yaml
```

## What you see

On an interactive terminal, `ifed run` shows a live panel: one overview row per task
(creation order, id, state, current round, and a `ready/submitted` round count) and a detail block for the
most-recently-changed task with a bounded, sanitized tail of the script's stdout/stderr. The
child's output is captured into that tail — escape sequences from the script cannot move the
supervisor's cursor.

With `--plain` (or when output is not a TTY, e.g. in CI or an IDE run console), the child's
stdout/stderr are forwarded byte-for-byte and the supervisor prints stable `[ifed] …` status
lines to stderr instead. Nothing is dropped in plain mode.

## Lifecycle and exit codes

The runner owns every task the script reports. On normal exit or the first Ctrl-C it runs a
fixed shutdown ladder: signal the child process tree, wait, cancel any tasks the script left
open, wait, escalate, then stop an owned simulation last. Exit codes:

| Code | Meaning |
|---|---|
| `0` | Child exited 0 and every task finished cleanly. |
| child's code | Child exited non-zero (preserved even if cleanup then failed). |
| `1` | Child exited 0 but left tasks unfinished, or cleanup failed. |
| `130` | Interrupted (Ctrl-C). |

## How the runner tracks tasks

The runner and the SDK share an acknowledged reporting channel over a loopback socket
(injected as `IFED_RUN_REPORT` + a one-time `IFED_RUN_TOKEN`). The SDK reports each
task/round lifecycle event and the runner acknowledges it, so the supervisor's list of "my
tasks and their state" is exact rather than inferred. If the script's `Client` is pointed at a
different endpoint than the runner resolved, the create is rejected (endpoint mismatch) before
a task is registered. When not launched by `ifed run`, the reporting channel is simply absent
and every reporting call is a no-op — the same script runs identically under plain `python`.

## See also

- [federated-client](../dev/federated-client.md) — the SDK lifecycle `ifed run` supervises.
- [examples/interactive-unbounded](../../examples/interactive-unbounded/README.md) — an
  unbounded task run under both plain `python` and `ifed run`.
- [Running tasks](running.md) — `ifed task run` / `ifed task play` for folder-based plans.
