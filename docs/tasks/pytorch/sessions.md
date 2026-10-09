# Sessions and notebooks

[Docs](../../README.md) / [PyTorch](README.md) / Sessions

A session lets your Python code run one iteration at a time, inspect its state, and decide whether to continue. Use `submit` when the iteration count is known in advance.

## Step through a plan

In the [quickstart project](quickstart.md), save this as `session_demo.py` and run `uv run python session_demo.py`:

```python
import ifed
from plan import build, datastore, parse_args

plan = build()
store = datastore(parse_args([]))
with ifed.session(plan, store) as run:
    initial = run.result()
    for _ in range(3):
        state = run.step().result()
        print(state.round, state.metrics.overall("loss"))
```

`step()` starts one iteration in the background and returns a `concurrent.futures.Future`. Its `result()` waits for that iteration's state. Only one step may run at a time in a session.

With no argument, `step()` starts from the initial state, then from the last successful state. Pass `step(state)` to supply an explicit input. Do not mutate that input until the Future finishes.

`run.result()` retrieves the latest step's outcome, waiting if necessary. Before any step, it returns the initial state without starting an iteration. It does not hide a failed latest step by returning an older successful result.

## Handle failures and timeouts

Iteration failures are stored in the Future and raised by `future.result()` or `run.result()`. Invalid calls, such as starting a second concurrent step, can fail directly in `step()`.

After a failed iteration, another `step()` can continue from the last successful state, or the initial state if no iteration succeeded. This is an explicit new attempt; IFED does not silently rerun the failed step. Each Future retains its own outcome.

`future.result(timeout=60)` raises `TimeoutError` if the wait expires. The iteration continues, and a later `future.result()` can retrieve it. The timeout does not cancel work, but leaving the session's `with` block applies its close policy.

## Cancel or close

| Action | Remote session | Local session |
|---|---|---|
| `future.cancel()` | Requests cancellation of that iteration and waits for confirmation | Returns `False`; running work cannot be interrupted |
| `run.cancel()` | Requests cancellation of the whole task | Not supported |
| `run.close()` | Finishes an idle session after a successful last step; otherwise cancels the task | Waits for active work and cleans scratch files |

A remote Future's `cancel()` returns `True` only if that iteration was cancelled; `result()` then raises `concurrent.futures.CancelledError`. If completion or another failure wins the race, `cancel()` returns `False` and the original outcome remains available.

Normal exit from the session's `with` block applies `close()`. After a successful last step, the remote task completes successfully with that step's state as its final result. An exception leaving the block cancels the task, even if the last step succeeded. Closing before any step, during an active step, or after a failed or cancelled last step also cancels the task. A recovered session can finish after a subsequent successful step.

Successful terminal steps update the live display without leaving separate summaries. Closing the session leaves one final `Completed` summary; application prints between steps remain visible. Session progress has no fixed total or overall percentage.

`cancel_on_exit=False` leaves remote work running when the handle closes. Closed sessions reject new steps. While the Python process remains alive, a Future from a detached session can still be awaited.

Graceful completion requires driver support for `POST /driver/v1/tasks/{task-id}:finish`. Deploy the driver before upgrading clients. A rejected finish request is reported and does not fall back to cancellation.

## Continue an existing session

Use the same local plan and original server:

```python
with ifed.session(plan, store, attach_to=task_id, cancel_on_exit=False) as run:
    state = run.result()
    state = run.step().result()
```

This follows the latest accepted iteration first, including one still running. If none has started, `result()` returns the saved initial state. If the latest iteration failed, it raises that failure; handle it before choosing whether to start another step. Attachment itself never starts an iteration.

See [attachment requirements](running.md#attach-later) and the [text/session example](../../../examples/pytorch-text-session/README.md).

## Use a notebook

The same API works across cells. In one cell, build `plan` and `store`, then open a handle:

```python
run = ifed.session(plan, store)
```

In another cell:

```python
state = run.step().result()
state.metrics
```

Repeat the second cell for another iteration. Call `run.close()` when done. IFED reuses one progress display across the session. For a remote task that should survive closing the notebook, open with `cancel_on_exit=False`, save `run.task_id`, and attach later.

The [notebook example](../../../examples/pytorch-notebook/README.md) demonstrates the notebook environment. The [client optimizer example](../../../examples/pytorch-client-optimizer/README.md) demonstrates updating state between iterations.
