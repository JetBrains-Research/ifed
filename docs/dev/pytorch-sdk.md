# PyTorch SDK execution and progress

[Docs](../README.md) / [Platform developers](README.md) / PyTorch SDK

The user contracts are documented in [execution](../tasks/pytorch/reference/execution.md). This page explains their implementation.

## Plan and handle ownership

[`task.py`](../../engine/pytorch/python/sdk/src/ifed/task.py) defines plans, datastores and local handles. Plans cache their initial state; handles own execution and scratch-file cleanup. `cancel_on_exit` controls remote cancellation independently of `keep`, which controls scratch files.

Local task execution is lazy until wait/result. Local sessions reuse a compiled player run and restore the previous state after a failed step. A process-wide execution lock serializes local work because compilation/runtime setup uses process state, including the working directory.

[`_steps.py`](../../engine/pytorch/python/sdk/src/ifed/_steps.py) starts a worker per iteration and retains one Future per outcome, rejecting overlap and steps after close. `RemoteFuture.cancel` sets a request event and waits for the worker to observe the remote outcome; it reports cancellation only after confirmation. Local running Futures cannot be interrupted.

## Remote submission and attachment

[`remote/_client.py`](../../engine/pytorch/python/sdk/src/ifed/remote/_client.py) validates requirements, compiles, uploads [agent/server bundles](../../engine/pytorch/python/sdk/src/ifed/remote/_bundle.py), and creates a driver task. `iterations=0` identifies a client-driven session. Engine ABI requirements default to the installed agent ABI major range; runtime metadata also records Python and PyTorch versions.

[`remote/_task.py`](../../engine/pytorch/python/sdk/src/ifed/remote/_task.py) polls managed tasks, downloads/decodes results and drives session iterations. A successful session outcome advances the continuation reference. A failed accepted iteration consumes its number without replacing the last successful state. Source checksum checks detect competing clients supplying a different state.

Attachment queries driver metadata and uses the supplied local plan's state annotation for decoding. It does not download or recompile a plan, and does not rerun initialization. For sessions, `currentStatePath` is the continuation path; `currentState` is the signed download reference. The latest accepted iteration is restored separately from the last successful state so pending and failed work are not mistaken for an unstarted session. See [client-driven tasks](client-driven-tasks.md) for the HTTP contract.

Errors after creation preserve task ID/server recovery information. Attachment does not currently verify full local/remote plan equivalence.

Normal default-policy session close rejects new local steps, requests `:finish` with its latest
successful iteration number, and waits up to 30 seconds for confirmed task completion. Active or
unsuccessful work and exceptional context exit use cancellation. `cancel_on_exit=False` detaches.
A finish conflict is surfaced without falling back to cancellation.

## Progress lifecycle

[`_progress.py`](../../engine/pytorch/python/sdk/src/ifed/_progress.py) receives snapshots from compilation, execution and existing status polling. Rendering does not create a second remote status-polling loop. Sessions update from active step workers, even after a Future wait times out.

- Terminal rendering uses Rich. One live display owns a terminal; concurrent handles fall back to changed-state lines while another owns it.
- Submission/attachment allows a short handoff (100 ms) so an immediate wait/result can reuse the display. Result download and final summary share that display.
- Successful session steps release a transient terminal display; closing the session leaves one final summary. Failed steps retain their summaries. Notebook steps keep updating the same display ID.
- A UI timer animates phase transitions between confirmed snapshots. Missing phases within an iteration are shown briefly; whole missed iterations are not replayed. Transition duration is approximately 120 ms per phase, capped at 600 ms. Federation reaches its confirmed contribution count before advancing.
- Failure, cancellation and wait timeout bypass successful transition animation. Animation never changes execution state or causes new polling.
- Jupyter reuses a display ID created for the handle. Notebook/plain renderers update on snapshots rather than terminal animation ticks. Passive rich representations use cached state.
- Renderer failures disable rendering without failing the computation. SDK diagnostics use Python logging; progress uses stderr in terminals.

## Verification

Focused tests live in [SDK tests](../../engine/pytorch/python/sdk/tests): `test_task.py` for local execution/Futures, `test_remote_submit.py` for wire behavior and attachment, `test_progress.py` for rendering/lifetime, and `test_bundle_self_contained.py` for packaging. The [Python workspace](../../engine/pytorch/python/README.md) gives the test command and bridge environment.
