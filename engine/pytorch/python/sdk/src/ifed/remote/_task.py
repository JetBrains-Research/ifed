"""The handles ``submit()`` and ``session()`` return: poll or step, decode, export, stop."""

import html
import os
import shutil
import sys
import tempfile
import time
import urllib.parse
import warnings
import weakref
from typing import Any, Callable, NoReturn, Optional

from ifed.errors import DriverError, TaskFailed
from ifed.remote._http import Driver, download, upload

# A create that lands before the task parks for requests is dropped and answered with 409.
CREATE_ATTEMPTS = 5
CREATE_BACKOFF = 0.5

STEP_STATE_NAME = "step_state.pt"


class Task:
  """A submitted federated task. Owns the local scratch dir, and stops the task when closed."""

  def __init__(
    self,
    *,
    task_id: str,
    driver: Optional[Driver],
    work_dir: str,
    prepare: Optional[Callable[..., Any]],
    export: Optional[Callable[[Any, str], None]] = None,
    name: str = "",
    url: Optional[str] = None,
    metrics_url: Optional[str] = None,
    keep: bool = False,
  ) -> None:
    self.task_id = task_id
    self.url = url
    self.metrics_url = metrics_url
    self._driver = driver
    self._prepare = prepare
    self._export = export
    self._name = name
    self._work_dir = work_dir
    self._result: Any = None
    self._decoded = False
    self._last_status: Optional[dict] = None
    self._stopped = False
    self._finalizer = weakref.finalize(self, _cleanup, work_dir, keep)

  @property
  def work_dir(self) -> str:
    """The scratch dir holding the compiled plan and the uploaded bundles."""
    return self._work_dir

  def status(self) -> dict:
    """The raw FederatedTaskStatus."""
    self._last_status = self._driver.status(self.task_id)
    return self._last_status

  def progress(self) -> Optional[str]:
    """The CLI's one-line progress form, or ``None`` before the first iteration reports."""
    progress = self.status().get("progress")
    return display_line(progress) if progress else None

  def errors(self) -> Optional[dict]:
    """TaskErrorStats from the status, or ``None`` when no agent reported a failure."""
    return self.status().get("errors")

  def wait(self, timeout: Optional[float] = None, poll: float = 2.0) -> "Task":
    """Block until the task finishes, rendering progress in one place."""
    render, finish = _renderer()
    deadline = None if timeout is None else time.monotonic() + timeout
    try:
      while True:
        status = self.status()
        render(f"{self.task_id}  {_detail(status)}")
        if is_finished(status):
          _raise_if_failed(self.task_id, status)
          return self
        if deadline is not None and time.monotonic() > deadline:
          raise TimeoutError(
            f"task {self.task_id} did not finish within {timeout}s; it is still running remotely"
          )
        time.sleep(poll)
    finally:
      finish()

  def result(self) -> Any:
    """The decoded server state. Waits if the task is still running; decodes once."""
    if self._decoded:
      return self._result
    status = self.status()
    if not is_finished(status):
      self.wait()
      status = self.status()
    _raise_if_failed(self.task_id, status)
    if not status.get("result"):
      raise TaskFailed(f"task {self.task_id} finished without a result")
    self._result = self._decode(status["result"])
    self._decoded = True
    return self._result

  def export(self, out_dir: str) -> None:
    """Run the plan's ``export(state, out_dir)`` on the decoded result."""
    if self._export is None:
      raise ValueError(
        f"plan '{self._name or self.task_id}' has no export(); pass export= to submit()"
      )
    os.makedirs(out_dir, exist_ok=True)
    self._export(self.result(), out_dir)

  def cancel(self, force: bool = False) -> dict:
    """Ask the driver to cancel the task."""
    return self._driver.cancel(self.task_id, force)

  def close(self) -> None:
    """Stop the task unless it has already finished, then delete the local scratch dir."""
    try:
      self._stop()
    finally:
      self._finalizer()

  def __enter__(self) -> "Task":
    return self

  def __exit__(self, *exc) -> None:
    try:
      self.close()
    except DriverError as error:
      # Raising here would replace whatever the block was already raising.
      warnings.warn(f"could not stop task {self.task_id}: {error}", stacklevel=2)

  def _stop(self) -> None:
    if self._driver is None or self._stopped:
      return
    if self._last_status is not None and is_finished(self._last_status):
      self._stopped = True
      return
    self.cancel()
    self._stopped = True
    print(f"Stopped {self.task_id}")

  def __repr__(self) -> str:
    return f"Task(task_id={self.task_id!r}, url={self.url!r})"

  def _repr_html_(self) -> str:
    """Rendered from the last status already fetched: displaying a Task never calls the driver."""
    parts = [f"<b>task</b> <code>{html.escape(self.task_id)}</code>"]
    progress = self._last_status.get("progress") if self._last_status else None
    if progress:
      parts.append(html.escape(display_line(progress)))
    for label, link in (("workflow", self.url), ("metrics", self.metrics_url)):
      if not link:
        continue
      escaped = html.escape(link, quote=True)
      if _is_web_url(link):
        parts.append(f'<a href="{escaped}" target="_blank">{label}</a>')
      else:
        parts.append(f"{label}: {escaped}")
    return "<div>" + " &middot; ".join(parts) + "</div>"

  def _decode(self, result: dict) -> Any:
    from ifed.phases import get_param_type, load_state
    state_cls = get_param_type(self._prepare, 0)
    # Its own temp dir, so result() keeps working after close().
    with tempfile.TemporaryDirectory(prefix="ifed-result-") as scratch:
      target = os.path.join(scratch, "result.state")
      download(result["storage"], result["targetState"], target)
      return load_state(target, state_cls)


class Session(Task):
  """A client-driven task: the iteration loop runs here, one ``step()`` at a time.

  Each step runs a full ``prepare -> federate -> aggregate -> finalize`` iteration on the driver
  and returns the server state it produced; the next step continues from that state. The task
  itself never finishes on its own, so closing the session ends it.
  """

  def __init__(self, *, source: dict, **kwargs) -> None:
    super().__init__(**kwargs)
    self._source = source
    self._after = 0
    self._state: Any = None
    self._stepped = False

  @property
  def iteration(self) -> int:
    """The number of the last iteration this session started, 0 before the first ``step()``."""
    return self._after

  def step(
    self,
    state: Any,
    *,
    cardinality: Optional[int] = None,
    timeout: Optional[float] = None,
    poll: float = 2.0,
  ) -> Any:
    """Run one iteration from ``state`` and return the server state it produced.

    ``state`` is the iteration's starting point and is required, so every step says where it
    starts: pass ``None`` to start from what the task already holds — the plan's ``init()`` state
    before the first step, the last step's state after it. ``cardinality`` overrides how many
    agents this one iteration wants. ``timeout`` gives the iteration a deadline: reaching it
    cancels the iteration and raises ``TimeoutError``, unless the iteration finished while the
    cancel was landing, in which case its state is returned.
    """
    # Any state passed here is uploaded, mutated in place or not; None reuses what the task holds.
    source = self._source if state is None else self._upload(state)
    accepted = self._request(source, cardinality)
    number = accepted.get("iterationNumber") or self._after + 1
    # the server holds the iteration now, so its number is spent whatever happens from here
    self._after = number
    try:
      record = self._follow(number, timeout, poll)
    except TimeoutError as expired:
      # A round nobody waits for only spends agent time.
      record = self._cancel_iteration(number, poll=poll)
      if not record.get("targetState"):
        raise TimeoutError(f"{expired}; the iteration was cancelled") from None
    if record.get("error"):
      raise TaskFailed(f"task {self.task_id} iteration {number} failed: {record['error']}")
    ran = record.get("sourceChecksum") or ""
    if ran and ran != source.get("checksum"):
      raise TaskFailed(
        f"iteration {number} of task {self.task_id} ran a state this client did not upload "
        f"(sourceChecksum {ran}): another client is driving the same task."
      )
    target = record.get("targetState")
    if not target:
      raise TaskFailed(f"task {self.task_id} iteration {number} finished without a state")
    self._source = target
    self._state = self._decode({"storage": record["storage"], "targetState": target})
    self._stepped = True
    return self._state

  def result(self) -> Any:
    """The state the last ``step()`` produced."""
    if not self._stepped:
      raise ValueError(f"task {self.task_id} has run no iteration yet: call step() first.")
    return self._state

  def wait(self, timeout: Optional[float] = None, poll: float = 2.0) -> NoReturn:
    raise ValueError(
      f"task {self.task_id} is client-driven and never finishes on its own: step() runs one "
      f"iteration, close() ends the task."
    )

  def history(self, start: int = 1, limit: int = 100) -> list:
    """Every iteration recorded so far, oldest first, as raw FederatedIterationStatus dicts."""
    return self._driver.iterations(self.task_id, start, limit)

  def __repr__(self) -> str:
    return f"Session(task_id={self.task_id!r}, iteration={self._after}, url={self.url!r})"

  def _request(self, source: dict, cardinality: Optional[int]) -> dict:
    from ifed.remote import _spec

    spec = _spec.iteration_spec(after=self._after, source_state=source, cardinality=cardinality)
    for attempt in range(1, CREATE_ATTEMPTS + 1):
      try:
        return self._driver.create_iteration(self.task_id, spec)
      except DriverError as error:
        # 409 means nothing changed, and a request that lands before the task parks is dropped.
        if error.status != 409 or attempt == CREATE_ATTEMPTS:
          raise
      time.sleep(min(CREATE_BACKOFF * attempt, 2.0))

  def _follow(self, number: int, timeout: Optional[float], poll: float) -> dict:
    render, finish = _renderer()
    deadline = None if timeout is None else time.monotonic() + timeout
    try:
      while True:
        status = self.status()
        record = status.get("iteration") or {}
        if record.get("iterationNumber") != number:
          record = self._record(number)
        render(f"{self.task_id}  {_iteration_detail(status, number)}")
        if _iteration_finished(record):
          return record
        # The task itself can end under a running iteration.
        _raise_if_failed(self.task_id, status)
        if deadline is not None and time.monotonic() > deadline:
          raise TimeoutError(
            f"iteration {number} of task {self.task_id} did not finish within {timeout}s"
          )
        time.sleep(poll)
    finally:
      finish()

  def _record(self, number: int) -> dict:
    """One iteration, or an empty record while the driver has not written it yet."""
    return _unrecorded(lambda: self._driver.iteration(self.task_id, number))

  def _cancel_iteration(self, number: int, *, timeout: float = 60.0, poll: float = 1.0) -> dict:
    """Give up on one iteration. The task survives it."""
    deadline = time.monotonic() + timeout
    while True:
      # Re-sent each round: cancelling is asynchronous, and the record may not exist yet.
      record = self._cancel(number)
      if _iteration_finished(record):
        break
      if time.monotonic() > deadline:
        raise TimeoutError(
          f"iteration {number} of task {self.task_id} was still running {timeout}s after the "
          f"cancel; check `ifed task status {self.task_id}`."
        )
      time.sleep(poll)
    # A cancelled iteration consumes its number too.
    self._after = max(self._after, number)
    if record.get("targetState"):
      # It had already finished when the cancel landed, so the next step continues from it.
      self._source = record["targetState"]
    return record

  def _cancel(self, number: int) -> dict:
    return _unrecorded(lambda: self._driver.cancel_iteration(self.task_id, number))

  def _upload(self, state: Any) -> dict:
    """Publish a state built here, so the next iteration starts from it."""
    from ifed.compiler.codec import save_state

    response = self._driver.uploads([STEP_STATE_NAME])
    target = (response.get("uploads") or {}).get(STEP_STATE_NAME)
    if target is None:
      raise DriverError(f"The driver returned no upload slot for '{STEP_STATE_NAME}'.")
    with tempfile.TemporaryDirectory(prefix="ifed-step-") as scratch:
      path = os.path.join(scratch, STEP_STATE_NAME)
      save_state(state, path)
      checksum = upload(response["storage"], path, target["uploadUri"])
    return {"path": target["path"], "checksum": checksum}


def _iteration_detail(status: dict, number: int) -> str:
  """The task's progress line while it belongs to this iteration; a stale one reads as waiting."""
  progress = status.get("progress")
  if progress and progress.get("currentIteration") == number:
    return display_line(progress)
  return f"iteration {number} waiting"


def _unrecorded(call) -> dict:
  """An iteration the driver has not written yet reads as 404, not as an empty record."""
  try:
    return call()
  except DriverError as error:
    if error.status == 404:
      return {}
    raise


def _iteration_finished(record: dict) -> bool:
  """FederatedIterationStatus.isFinished()."""
  return bool(record.get("targetState") or record.get("error"))


def is_finished(status: dict) -> bool:
  """FederatedTaskStatus.isFinished()."""
  return bool(status.get("result") or status.get("error") or status.get("cancelled"))


def display_line(progress: dict) -> str:
  """TaskProgress.displayLine()."""
  phase = progress.get("phase")
  subs = ""
  if phase == "FEDERATE":
    subs = f" [{progress.get('submissionsReceived')}/{progress.get('submissionsExpected')}]"
  total = progress.get("totalIterations") or 0
  total_text = "?" if total <= 0 else str(total)
  return (
    f"iteration {progress.get('currentIteration')}/{total_text} "
    f"{phase}{subs} {progress.get('percentage')}%"
  )


def _is_web_url(url: str) -> bool:
  """Only http(s) becomes a clickable link: a javascript:/data: href executes on click."""
  try:
    return urllib.parse.urlsplit(url).scheme.lower() in ("http", "https")
  except ValueError:
    return False


def _detail(status: dict) -> str:
  progress = status.get("progress")
  if progress:
    return display_line(progress)
  if status.get("cancelled"):
    return "cancelled"
  return "waiting"


def _raise_if_failed(task_id: str, status: dict) -> None:
  if status.get("error"):
    raise TaskFailed(f"task {task_id} failed: {status['error']}")
  if status.get("cancelled"):
    raise TaskFailed(f"task {task_id} was cancelled")


def _renderer() -> tuple[Callable[[str], None], Callable[[], None]]:
  """A render/finish pair; ``finish`` closes the progress line so later output starts fresh."""
  try:
    from IPython import get_ipython
    from IPython.display import display
    if get_ipython() is not None:
      handle = display({"text/plain": ""}, raw=True, display_id=True)
      if handle is not None:
        return lambda line: handle.update({"text/plain": line}, raw=True), lambda: None
  except Exception:
    pass

  written = False

  def plain(line: str) -> None:
    nonlocal written
    sys.stdout.write("\r" + line.ljust(80))
    sys.stdout.flush()
    written = True

  def finish() -> None:
    nonlocal written
    if written:
      sys.stdout.write("\n")
      sys.stdout.flush()
      written = False

  return plain, finish


def _cleanup(work_dir: str, keep: bool) -> None:
  if not keep:
    shutil.rmtree(work_dir, ignore_errors=True)
