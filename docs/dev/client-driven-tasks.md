# Client-driven tasks

[IFED](../../README.md) / [Docs](../README.md) / [Dev](README.md) / Client-driven tasks

A **client-driven** federated task hands the iteration loop to an external client. The driver still
runs each iteration as a full `prepare → federate → aggregate → finalize` child workflow — the
server plan is always executed server-side, so raw per-agent contributions never leave the server.
What the client owns is *when* an iteration runs and *which* server state it starts from.

This page is the normative HTTP contract, because external clients write their own client code.

## Mode key

`FederatedTask.iterationCount == 0` on `POST /driver/v1/tasks`. There is no discriminator field and
no sentinel value. A task created with `iterationCount == 0`:

- runs nothing on creation — the task workflow parks waiting for iteration requests;
- must **not** carry `computation.sourceState` (rejected with 400) — every iteration supplies its own;
- reports `progress.totalIterations == 0`, i.e. an indeterminate total.

Every task carries a 24 h workflow execution timeout, in either mode, so a client-driven session is
capped at 24 h of wall clock and is then reclaimed — see [Session lifetime](#session-lifetime).

`iterationCount > 0` is the managed mode and is unchanged.

## Endpoints

| Method | Path                                          | Purpose                                     |
|--------|-----------------------------------------------|---------------------------------------------|
| `POST` | `/driver/v1/tasks`                            | Create the session (`iterationCount: 0`).   |
| `POST` | `/driver/v1/tasks/{id}/iterations`            | Request the next iteration.                 |
| `GET`  | `/driver/v1/tasks/{id}/iterations?from=&limit=` | Page the iteration history (`from` ≥ 1, `limit` 1..1000, default 100). |
| `GET`  | `/driver/v1/tasks/{id}/iterations/{n}`        | One iteration's status.                     |
| `POST` | `/driver/v1/tasks/{id}/iterations/{n}:cancel` | Cancel iteration `n`; the session survives. |
| `GET`  | `/driver/v1/tasks/{id}`                       | Task status, including the latest `iteration`. |
| `POST` | `/driver/v1/tasks/{id}:finish`                | Finish a successful idle session.          |
| `POST` | `/driver/v1/tasks/{id}:cancel`                | Cancel the session.                        |

### Finish a session

`POST /driver/v1/tasks/{id}:finish` accepts `{"afterIteration": 2}`, with `afterIteration` ≥ 1.
It returns `FederatedTaskStatus`. The session must be idle, its completed iteration must match,
and its latest iteration must have succeeded. Managed tasks, active sessions, stale cursors,
and unsuccessful latest iterations return `409`; missing or non-task IDs return `404`.

The workflow handles completion as an atomic Temporal update. Once accepted, it refuses further
iteration requests and returns the last successful state through its normal result path. Temporal
records the task as `COMPLETED`, with `cancelled: false` and a final `result` in task status. If the
response is still running while cleanup finishes, poll task status for confirmation. Repeating the
finish request with the same cursor after successful completion returns that final status.

Finish and a new iteration compete for the same idle session. If the iteration wins, finish
returns `409`; if finish wins, a new iteration is rejected. Clients must not translate a finish
conflict into cancellation of another client's work.

### Iteration request body

```json
{
  "afterIteration": 0,
  "sourceState": { "path": "uploads/<id>/result.state", "checksum": "<sha256>" },
  "cardinality": 8
}
```

- `afterIteration` — compare-and-set precondition, ≥ 0. `0` creates iteration 1.
- `sourceState` — **required**. Relative path (no leading `/`, no `..`) and a non-empty checksum.
  An empty checksum would make agents skip verification, so it is rejected with 400.
- `cardinality` — optional, ≥ 1. Defaults to the task's population cardinality.

### Response body

`FederatedIterationStatus`, for all three iteration endpoints:

```json
{
  "iterationNumber": 3,
  "storage": { "type": "Http", "endpoint": "..." },
  "sourceChecksum": "<sha256>",
  "targetState": { "path": "...", "checksum": "..." },
  "error": null
}
```

`targetState` is set iff the iteration completed successfully; `error` is set iff it failed. While
the iteration is in flight both are `null`.

`sourceChecksum` echoes the checksum of the `sourceState` that this iteration actually ran with, taken
from the spec the server accepted for that number — the caller's oracle for
[a lost create race](#the-afteriteration-state-machine). Only the checksum is echoed, never the whole
reference: it is all a caller needs to compare against what it uploaded, and it re-publishes no path.
It is `""` in the narrow window where a create has been accepted but the iteration has not started
and no record exists yet; compare it once the iteration appears in `GET .../iterations`.

`error` is a short cause string — the innermost failure message, or `"cancelled by client"`, or a
generic `"iteration failed"` when no cause message is available. It never carries Temporal's activity
wrapper detail (which would disclose the executor worker's host and pid), and it is never a stack
trace. Driver logs keep the full detail.

## Retrying a create

`POST /driver/v1/tasks` accepts an `Idempotency-Key` request header. The driver derives the task's
workflow id from a hash of the key, so a repeat of the same create — a retry after a `502`, a lost
response, or a `401` re-auth — answers with the task the first attempt made instead of starting a
second one. The response is the ordinary `FederatedTaskStatus`, and the task id in it is the same
every time.

- The key is the client's, opaque to the driver, and must be **one per logical create**: a new key
  means a new task. The Python SDK sends a fresh `uuid4` per `create_task` call.
- A key already used by a task that has *finished* is still refused a second run: the create answers
  with that task, not with a re-run of it.
- Without the header nothing is deduped — the driver cannot tell a retry from a new task, so a
  client that retries creates must send the header.
- A key never names another task: the id is a hash, so a caller cannot pick an id someone else owns.
- The driver does not compare bodies. The same key with a different spec answers with the first
  task and creates nothing, so reusing a key silently drops the second spec.
- Iteration creates need no key. `afterIteration` is their precondition and already dedupes them —
  see the state machine below.

## The `afterIteration` state machine

The server assigns the iteration number itself: `completedIteration + 1`. The client never chooses
it. `afterIteration` is only a precondition, evaluated against the workflow's cursor **before**
anything is signalled, so the outcome never depends on signal/query ordering.

| Condition                                                              | Result                                          |
|------------------------------------------------------------------------|-------------------------------------------------|
| `afterIteration > completedIteration`                                  | `409` — the client is ahead of the server.      |
| `afterIteration < completedIteration`                                  | `200` — replays the recorded status of `afterIteration + 1`. |
| `afterIteration == completedIteration`, an iteration already queued/in flight | `200` — attaches to it.                   |
| `afterIteration == completedIteration`, nothing in flight              | `200` — accepts and starts iteration `afterIteration + 1`. |
| accepted request lost a race with a concurrent one                     | `409` — nothing changed.                        |
| requesting a new iteration after the session has ended                | `409`; replaying a recorded iteration still returns `200`. |

A `200` guarantees the iteration **number** in the response — that iteration is accepted, in flight,
or already finished. It does **not** guarantee that *this* caller's `sourceState` is the spec that
runs: the number is the idempotency key and the first accepted spec for a given number wins. Two
concurrent creates with the same `afterIteration` therefore both see `200` for the same number while
only one spec is used. A retry of a create MUST resend an identical spec.

A caller confirms that *its own* spec ran by comparing the status's `sourceChecksum` against the
checksum it uploaded as `sourceState`: equal means this caller's state is what the iteration used, and
a mismatch means another caller's spec was accepted for that number — the loser of the race must
re-read the cursor and request the next number. The echo is `""` until the iteration appears in
history, so compare after re-reading `GET .../iterations/{n}` rather than on the create response.

A `409` always means nothing changed; the client should re-read the cursor and retry. A create issued
immediately after task creation may `409` too — the session may not have entered client-driven mode
yet, and a request that lands before it does is dropped. Just retry it.

The response carries `Location: /driver/v1/tasks/{id}/iterations/{n}` and status **200**, not 201 —
create and attach are indistinguishable to the client and the body is the oracle either way.

**A failed iteration consumes its number.** Numbers are never reused, so work directories never
collide and historical references stay valid. After iteration 4 fails, the next request still uses
`afterIteration: 4` and produces iteration 5.

### Obtaining the next `afterIteration`

`GET /driver/v1/tasks/{id}` reports the latest iteration as `FederatedTaskStatus.iteration`; the
client derives the precondition from it:

| `iteration`                                          | next `afterIteration`           |
|------------------------------------------------------|---------------------------------|
| absent (`null`)                                      | `0`                             |
| finished (`targetState` or `error` is set)            | `iteration.iterationNumber`     |
| in flight (`targetState` and `error` both `null`)     | `iteration.iterationNumber - 1` |

The same value is the `iterationNumber` of the last entry from `GET .../iterations`. Sending the
in-flight value attaches to the iteration already running instead of starting a new one.

The table holds for a client-driven session. On a managed task `FederatedTaskStatus.iteration` never
carries `targetState` (see [History retention](#history-retention)), so finished and in-flight are
indistinguishable there — read `GET .../iterations/{n}` if a managed task needs that distinction.

## Cancelling one iteration

IFED imposes **no waiting policy** on an iteration: there is no per-iteration deadline, and an
iteration waits indefinitely for its agents to contribute. Deciding when an iteration has waited long
enough is therefore the client's call, and

```
POST /driver/v1/tasks/{id}/iterations/{n}:cancel
```

is how the client acts on that decision — nothing else ever ends an iteration's wait. No request
body. `n` must be ≥ 1 (400 otherwise) and the task must exist (404 otherwise).

- Only the **in-flight** iteration can be cancelled. A request for any other number is ignored by the
  workflow; the response is then just the recorded status of `n`, or 404 if `n` never ran.
- **The session survives.** Only the iteration's child workflow is cancelled, never the session, so
  the task stays running and accepts a request for the next number immediately.
- A cancelled iteration is reported as finished with `error` set (`"cancelled by client"`) and no
  `targetState`, exactly like a failed one.
- **A cancelled iteration consumes its number.** `completedIteration` advances to `n`, no state is
  threaded forward, and the next request uses `afterIteration: n` and produces iteration `n + 1`.
- Cancellation is asynchronous: the returned status may still show the iteration in flight. Re-read
  `GET .../iterations/{n}` until `error` is set.
- This is not `POST /driver/v1/tasks/{id}:cancel`, which ends the whole session. The `:cancel` custom
  method is used here rather than `DELETE` because the iteration record is retained, not removed.

## Threading state between iterations

There is exactly one source of state per iteration: `sourceState`. "Continue from where the last
iteration left off" is expressed by passing back the `targetState` returned by the previous
iteration's status. "Continue unchanged" is the same operation — pass the same reference again.

To start from a state the client computed locally:

1. `GET /driver/v1/uploads?target=<name>` → an `ArtifactUploadResponse` with a signed upload URI and
   the server-side `path`.
2. `PUT` the bytes to `uploadUri`.
3. Compute the checksum client-side and send `{ path, checksum }` as `sourceState`.

The checksum is the client's responsibility; the server does not recompute it, and agents verify
against it.

## Signing and the access window

Every `targetState` returned by these endpoints is signed **per fetch**, against the task's
`accessTtl` (15 min by default). The workflow stores the reference the iteration child returned, so
the path is whatever that iteration actually wrote; a workflow query handler cannot sign, so signing
happens in the driver on the way out. A reference that has expired is refreshed by re-fetching the
iteration status — do not cache signed URIs beyond the TTL.

## History retention

The workflow retains every iteration's record for the whole session, with no eviction, so
`GET .../iterations` can page back to iteration 1 at any point while the session is alive. Records
are dropped when the workflow's history is dropped by Temporal retention.

History is kept for **managed** tasks too: the same records, the same
`GET /driver/v1/tasks/{id}/iterations` endpoints, and a `FederatedTaskStatus.iteration` field on a
managed task's status. Only iteration *creation* and *cancellation* are client-driven-only — a
managed task ignores those signals.

`GET /driver/v1/tasks/{id}` omits `iteration.targetState` for a **managed** task: `iterationNumber`,
`error` and `storage` are reported, but intermediate states are not handed out and
signing them on every poll would be pointless work. A managed task's authoritative output is
`FederatedTaskStatus.result`. The dedicated iteration endpoints still sign what they return.

## Session lifetime

- **No idle timeout.** A parked session waits indefinitely for the next iteration request; nothing
  reaps it early, so the 24 h execution timeout below is what bounds an abandoned session.
- **24 h execution timeout.** Both modes cap a task at 24 h of wall clock from creation. A session that
  reaches the cap is reclaimed automatically: it closes as timed out, `GET /driver/v1/tasks/{id}`
  reports an `error` and no `result`, and any iteration still in flight dies with it. A client needing
  more than 24 h creates a new task and passes the last `targetState` as the new session's first
  `sourceState`.
- A long-lived session also accumulates Temporal workflow history; if it outgrows Temporal's history
  limits the server **terminates** it. That is reported as `cancelled: true` plus an `error` saying the
  task was terminated by the server, which is how a client tells it apart from
  `POST /driver/v1/tasks/{id}:cancel` (`cancelled: true`, no `error`).
- `POST /driver/v1/tasks/{id}:finish` successfully completes an idle session after a successful
  iteration. `POST /driver/v1/tasks/{id}:cancel` and `ifed task stop` cancel it. A non-force cancel
  while an iteration is in flight propagates rather than becoming an iteration failure.
- Once the session has ended, requesting a new iteration returns `409`. Recorded iteration
  replays, task status, and iteration history remain readable.
- **No iteration deadline.** An iteration waits indefinitely for its agents; giving up is the
  client's decision, taken with
  [`POST .../iterations/{n}:cancel`](#cancelling-one-iteration).
- A failed or cancelled iteration does **not** fail the session. The outcome is recorded on the
  iteration and the client may request the next one.

## Privacy: what the client sees

A client-driven session exposes **every intermediate aggregate** to the client — each iteration
returns its finalized server state. A managed task reveals only the final state. That is strictly
more exposure, and it is inherent to the mode: the client cannot supply the next iteration's state
without seeing the previous one.

IFED provides **no differential privacy and no secure aggregation** here. Per-agent contributions
are aggregated inside the executor and are never returned, but the aggregate itself is unprotected.
Any DP noise, clipping or aggregation threshold must be implemented inside the server plan.

## Clients

The Python SDK implements this contract: `ifed.session(plan, datastore)` creates the task with
`iterationCount: 0`. `Session.step(state=None)` starts one iteration and returns a standard
`concurrent.futures.Future`; call `.result()` to wait for its state or error. A wait timeout
does not cancel the iteration; `future.cancel()` requests cancellation of that iteration and
waits for confirmation. See
[Manual Iterations](../../examples/pytorch-client-optimizer/README.md).

## Not for `ifed task run`

The CLI drives managed tasks only. `ifed task run` rejects `iterations < 1` locally, and
`--resume` refuses to attach to a task whose `progress.totalIterations <= 0`, because there is no
loop for the CLI to follow to completion.

## See also

- [Workflows](workflows.md) — `FederatedTaskWorkflow` signal/query catalog.
- [Artifact storage](artifact-storage.md) — `ArtifactStorageSpec`, signing, `ArtifactReference`.


## Attachment

`GET /driver/v1/tasks/{task-id}/attachment` returns the engine, task mode,
last successful state (initial state before any success), and the latest accepted iteration. One
workflow query captures this snapshot, including an accepted request whose child has not
started yet. Attachment itself starts no work.

`currentStatePath` is the canonical storage path; `currentState` is its signed download
reference. Build the next iteration's `sourceState` from `currentStatePath` and
`currentState.checksum`. Iteration responses similarly
separate canonical `targetReference` from signed `targetState`. Signed paths must not be
used as iteration inputs. The response exposes public artifact storage configuration. The SDK uses the supplied local
plan to decode state; no server plan is downloaded. `submit(..., attach_to=task_id)` reopens
a managed task, and `session(..., attach_to=task_id)` reopens a client-driven task.

Client-driven submissions may now supply `computation.sourceState` to preserve the exact
initial state for later attachment. This does not run an iteration. The Python SDK sends it
for both managed and client-driven tasks. Existing sessions with no saved initial state
can still restore their last successful state, if any. These additions require a driver
rollout, with no agent or native ABI changes.
