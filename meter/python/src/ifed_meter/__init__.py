"""Metrics backend. Entrypoints: push(context_json) / finish(context_json) invoked by the Kotlin meter bridge.

Delivery is best-effort (the GCS bundle artifact is authoritative): trackio swallows bucket-upload
errors, so a push acks success even if the upload silently failed, and retries after a pod restart
can re-plot a step. See .claude/plans/trackio-metrics.md "Delivery semantics".
"""
from __future__ import annotations

import json
import threading
from collections import OrderedDict

_LOCK = threading.Lock()
_RUNS: OrderedDict[tuple[str, str], object] = OrderedDict()
# Seen (step, slot) pairs per run: multiple server phases push the same step, so dedup keys on
# both — a repeat (step, slot) is a Temporal retry, a new slot at the same step is another phase.
_SEEN: dict[tuple[str, str], set[tuple[int, str]]] = {}
_MAX_RUNS = 128


def _sync_to_bucket(run) -> None:
  # Embedded CPython never schedules trackio's async sender thread, so drain queued logs to the Space bucket synchronously (trackio 0.29 internals).
  if not getattr(run, "_bucket_id", None):
    return
  with run._client_lock:
    run._flush_queues_inline()
  run._drain_pending_to_bucket()


def _resolve_run(key, project, run_name, space_id, server_url):
  run = _RUNS.get(key)
  if run is None:
    import trackio
    kwargs = {"project": project, "name": run_name, "resume": "allow"}
    if server_url:
      kwargs["server_url"] = server_url
    elif space_id:
      kwargs["space_id"] = space_id
    run = trackio.init(**kwargs)
    _RUNS[key] = run
  return run


def push(context_json: str) -> None:
  ctx = json.loads(context_json)
  backend = ctx["backend"]
  if backend != "trackio":
    raise NotImplementedError(f"metrics backend {backend!r} not supported")

  step = ctx["step"]
  if not isinstance(step, int) or isinstance(step, bool):
    raise ValueError(f"step must be an int, got {step!r}")

  slot = ctx["slot"]
  if not isinstance(slot, str):
    raise ValueError(f"slot must be a str, got {slot!r}")

  project = ctx["project"]
  run_name = ctx["run_name"]
  key = (project, run_name)
  scalars = {k: float(v) for k, v in ctx["scalars"].items()}

  import trackio
  edges_map = ctx.get("histogram_edges", {})
  hist_objs = {}
  for k, counts in ctx.get("histograms", {}).items():
    if not counts:  # empty counts would violate len(bins) == len(values) + 1
      continue
    e = edges_map.get(k)
    edges = e if e is not None else list(range(len(counts) + 1))
    hist_objs[k] = trackio.Histogram(np_histogram=(counts, edges))

  evicted = []
  with _LOCK:  # resolve + seen-check + reserve must be atomic (run.log releases the GIL)
    seen = _SEEN.setdefault(key, set())
    if (step, slot) in seen:  # Temporal at-least-once retries must not double-plot
      return
    run = _resolve_run(key, project, run_name, ctx.get("space_id"), ctx.get("server_url"))
    seen.add((step, slot))
    _RUNS.move_to_end(key)  # LRU; never evicts the just-touched current key below
    while len(_RUNS) > _MAX_RUNS:
      evicted_key, evicted_run = _RUNS.popitem(last=False)
      _SEEN.pop(evicted_key, None)
      evicted.append(evicted_run)

  for evicted_run in evicted:  # finish() joins threads / blocks on I/O — never under _LOCK
    try:
      evicted_run.finish()
    except Exception:
      pass

  try:
    run.log({**scalars, **hist_objs}, step=step)
    _sync_to_bucket(run)
  except Exception:
    with _LOCK:  # failed log/sync must be retryable
      _SEEN.get(key, set()).discard((step, slot))
    raise


def finish(context_json: str) -> None:
  ctx = json.loads(context_json)
  backend = ctx["backend"]
  if backend != "trackio":
    raise NotImplementedError(f"metrics backend {backend!r} not supported")

  project = ctx["project"]
  run_name = ctx["run_name"]
  key = (project, run_name)

  with _LOCK:  # only the map mutation is atomic; finish() joins threads, must not hold the lock
    run = _RUNS.pop(key, None)
    _SEEN.pop(key, None)

  try:
    if run is not None:
      try:
        _sync_to_bucket(run)
      finally:
        run.finish()  # drain + tear down the sender threads even if the bucket sync fails
    else:
      import trackio
      kwargs = {"project": project, "name": run_name, "resume": "allow"}
      if ctx.get("server_url"):
        kwargs["server_url"] = ctx["server_url"]
      elif ctx.get("space_id"):
        kwargs["space_id"] = ctx["space_id"]
      run = trackio.init(**kwargs)
      run.finish()
  except Exception:
    pass
