"""The handles ``submit()`` and ``session()`` return: poll or step, decode, stop."""

import html
import math
import os
import shutil
import tempfile
import urllib.parse
import warnings
import weakref
from concurrent.futures import CancelledError, Future, wait
from copy import deepcopy
from threading import Event
from typing import Any, Callable, NoReturn, Optional

from ifed._steps import RemoteFuture, Steps
from ifed._progress import ProgressMode, progress_for, show_progress
from ifed.errors import DriverError, TaskFailed
from ifed.remote._http import Driver, download, upload
from ifed.remote._deadline import Deadline, DeadlineExceeded

# A create that lands before the task parks for requests is dropped and answered with 409.
CREATE_ATTEMPTS = 5
CREATE_BACKOFF = 0.5

STEP_STATE_NAME = "step_state.pt"


class Task:
  """A submitted federated task. Owns local scratch files and cancels on close by default."""

  def __init__(
    self,
    *,
    task_id: str,
    driver: Optional[Driver],
    work_dir: str,
    prepare: Optional[Callable[..., Any]],
    url: Optional[str] = None,
    metrics_url: Optional[str] = None,
    keep: bool = False,
    cancel_on_exit: bool = True,
    progress: ProgressMode = "auto",
  ) -> None:
    self._progress = progress_for(progress, title=task_id)
    self._progress.identify(task_id, url, metrics_url)
    self.task_id = task_id
    self.url = url
    self.metrics_url = metrics_url
    self._driver = driver
    self._prepare = prepare
    self._work_dir = work_dir
    self._result: Any = None
    self._decoded = False
    self._last_status: Optional[dict] = None
    self._stopped = False
    self._cancel_on_exit = cancel_on_exit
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

  def warnings(self) -> list:
    """Aggregated warnings from accepted agent contributions."""
    return self.status().get("warnings") or []

  @show_progress
  def wait(self, timeout: Optional[float] = None, poll: float = 2.0) -> "Task":
    """Block until the task finishes, updating this handle's progress display."""
    deadline = Deadline(timeout)
    if not math.isfinite(poll) or poll < 0:
      raise ValueError("poll must be finite and nonnegative")
    try:
      while True:
        deadline.remaining()
        status = self._driver.status(self.task_id, deadline=deadline)
        deadline.remaining()
        self._last_status = status
        self._show_status(status)
        if is_finished(status):
          _raise_if_failed(self.task_id, status)
          return self
        deadline.sleep(poll)
    except DeadlineExceeded as error:
      self._progress.update("Stopped waiting; task may still be running", finished=True)
      raise TimeoutError(f"stopped waiting for task {self.task_id} after {timeout}s") from error
    except BaseException:
      if self._last_status is None or not is_finished(self._last_status):
        self._progress.update("Stopped waiting; task may still be running", finished=True)
      raise

  @show_progress
  def result(self) -> Any:
    """The decoded server state. Waits if the task is still running; decodes once."""
    if self._decoded:
      return self._result
    try:
      status = self.status()
      self._show_status(status)
      if not is_finished(status):
        self.wait()
        status = self.status()
      _raise_if_failed(self.task_id, status)
      if not status.get("result"):
        raise TaskFailed(f"task {self.task_id} finished without a result")
      self._progress.update("Downloading result")
      self._result = self._decode(status["result"])
      self._decoded = True
      self._progress.update("Completed", finished=True)
      return self._result
    except BaseException as error:
      status = self._last_status or {}
      message = ("Cancelled" if status.get("cancelled") else "Failed" if status.get("error")
                 else "Stopped waiting; task may still be running" if isinstance(error, KeyboardInterrupt)
                 else "Result unavailable")
      self._progress.update(message, finished=True)
      raise

  def _show_status(self, status, *, iteration=None):
    progress = status.get("progress") or {}
    if iteration is not None and progress.get("currentIteration") != iteration:
      progress = {}
    if status.get("cancelled"):
      message = "Cancelled"
    elif status.get("error"):
      message = "Failed"
    elif status.get("result"):
      message = "Computation completed"
    else:
      message = str(progress.get("phase") or "Waiting").capitalize()
    from ifed._warnings import warning_counts
    warnings = status.get("warnings") or []
    errors = status.get("errors") or {}
    if not is_finished(status):
      current = progress.get("currentIteration", iteration)
      errors = next((entry for entry in errors.get("perIteration", [])
                     if entry.get("iteration") == current), {})
      warnings = errors.get("warnings") or []
    self._progress.update(
      message, iteration=progress.get("currentIteration", iteration),
      total=progress.get("totalIterations"),
      received=progress.get("submissionsReceived"),
      expected=progress.get("submissionsExpected"),
      percentage=progress.get("percentage") if (progress.get("totalIterations") or 0) > 0 else None,
      finished=is_finished(status),
      errors=errors.get("countsByCategory") or {},
      warnings=warning_counts(warnings),
      diagnostics=errors.get("diagnostics") or [],
    )

  @show_progress
  def cancel(self, force: bool = False) -> dict:
    """Ask the driver to cancel the task."""
    status = self._driver.cancel(self.task_id, force)
    if is_finished(status):
      self._last_status = status
      self._show_status(status)
    else:
      self._progress.update("Cancellation requested", finished=True)
    return status

  def close(self) -> None:
    """Cancel unfinished work if cancel_on_exit=True, then clean scratch files unless keep=True."""
    try:
      if self._cancel_on_exit:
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
  and returns a Future holding its server state; the next step continues from that state. The task
  itself never finishes on its own; normal closure after a successful step finishes the task.
  """

  def __init__(self, *, source: dict, initial_state: Any, **kwargs) -> None:
    super().__init__(**kwargs)
    self._source = source
    self._after = 0
    self._initial_state = deepcopy(initial_state)
    self._steps = Steps(daemon=True)
    self._stop_following = Event()

  @property
  def iteration(self) -> int:
    """The number of the last iteration this session started, 0 before the first ``step()``."""
    return self._after

  def step(
    self,
    state: Any = None,
    *,
    cardinality: Optional[int] = None,
    poll: float = 2.0,
  ) -> Future[Any]:
    """Start one iteration, continuing from the last successful state when state is None.

    The returned Future holds this iteration's state or failure. Its result(timeout=...)
    limits only the wait. future.cancel() waits for round cancellation; session.cancel()
    cancels the whole task.
    """
    from ifed.remote import _spec

    if not math.isfinite(poll) or poll < 0:
      raise ValueError("poll must be finite and nonnegative")
    _spec.iteration_spec(after=self._after, source_state=self._source, cardinality=cardinality)
    future = RemoteFuture()
    return self._steps.start(
      lambda: self._run_step(lambda: self._step(state, cardinality, poll, future.cancel_requested)),
      future=future,
    )

  @show_progress(summarize=False)
  def _run_step(self, work):
    try:
      state = work()
    except CancelledError:
      self._progress.update("Iteration cancelled", iteration=self._after, finished=True)
      raise
    except BaseException as error:
      self._progress.update("Iteration interrupted" if isinstance(error, KeyboardInterrupt) else "Iteration failed",
                            iteration=self._after, finished=True)
      raise
    self._progress.update("Iteration completed", iteration=self._after, finished=True)
    return state

  def _step(self, state: Any, cardinality: Optional[int], poll: float, cancelled: Event) -> Any:
    self._progress.update("Starting iteration", iteration=self._after + 1)
    source = self._source if state is None else self._upload(state)
    accepted = self._request(source, cardinality)
    number = accepted.get("iterationNumber") or self._after + 1
    self._after = number
    record = self._follow(number, poll, cancelled)
    return self._outcome(record, source.get("checksum"))

  def _restore(self, snapshot: dict, *, poll: float = 2.0) -> None:
    self._after = snapshot["requestedIteration"]
    record = snapshot.get("iteration")
    if record is None:
      self._progress.update("Ready for an iteration")
      return
    future = RemoteFuture()
    finished = _iteration_finished(record)

    def follow():
      outcome = record if finished else self._follow(record["iterationNumber"], poll, future.cancel_requested)
      return self._outcome(outcome, record.get("sourceChecksum"))

    self._progress.update("Restoring iteration", iteration=self._after)
    self._steps.start(lambda: self._run_step(follow), future=future)
    if finished:
      wait([future])

  def _outcome(self, record: dict, source_checksum: Optional[str]) -> Any:
    number = record["iterationNumber"]
    if record.get("error") == "cancelled by client":
      raise CancelledError()
    if record.get("error"):
      raise TaskFailed(f"task {self.task_id} iteration {number} failed: {record['error']}")
    ran = record.get("sourceChecksum") or ""
    if ran and source_checksum and ran != source_checksum:
      raise TaskFailed(
        f"iteration {number} of task {self.task_id} ran a state this client did not upload "
        f"(sourceChecksum {ran}): another client is driving the same task."
      )
    target = record.get("targetState")
    if not target:
      raise TaskFailed(f"task {self.task_id} iteration {number} finished without a state")
    self._progress.update("Downloading result", iteration=number)
    state = self._decode({"storage": record["storage"], "targetState": target})
    self._source = record.get("targetReference") or target
    return state

  def result(self) -> Any:
    """Wait for the latest step, or return the saved initial state before the first step."""
    latest = self._steps.latest
    return latest.result() if latest is not None else deepcopy(self._initial_state)

  def cancel(self, force: bool = False) -> dict:
    status = super().cancel(force)
    self._stopped = True
    return status

  def close(self) -> None:
    """Finish a successful idle session, or cancel unfinished work, unless cancel_on_exit=False."""
    self._close()

  def __exit__(self, exc_type, exc, traceback) -> None:
    try:
      self._close(abort=exc_type is not None)
    except DriverError as error:
      if exc_type is None:
        raise
      warnings.warn(f"could not close session {self.task_id}: {error}", stacklevel=2)

  @show_progress
  def _close(self, *, abort=False) -> None:
    latest = self._steps.close()
    try:
      if not self._cancel_on_exit or self._stopped:
        return
      if (not abort and latest is not None and latest.done()
          and not latest.cancelled() and latest.exception() is None):
        self._finish_session()
      else:
        self._stop()
    finally:
      self._finalizer()
      if self._cancel_on_exit:
        self._stop_following.set()
        if latest is not None:
          latest.cancel_requested.set()

  def _finish_session(self) -> None:
    deadline = Deadline(30)
    try:
      self._progress.update("Finishing session", iteration=self._after)
      status = self._driver.finish(self.task_id, self._after, deadline=deadline)
      while not is_finished(status):
        deadline.sleep(0.2)
        status = self._driver.status(self.task_id, deadline=deadline)
      self._last_status = status
      _raise_if_failed(self.task_id, status)
      if not status.get("result"):
        raise TaskFailed(f"session {self.task_id} finished without a result")
      self._stopped = True
      self._show_status(status)
      self._progress.update("Completed", iteration=self._after, finished=True)
    except DeadlineExceeded as error:
      self._progress.update("Session completion unconfirmed", finished=True)
      raise TimeoutError(f"session {self.task_id} did not confirm completion within 30s") from error
    except BaseException:
      self._progress.update("Session completion failed", finished=True)
      raise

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
      self._check_following()
      try:
        return self._driver.create_iteration(self.task_id, spec)
      except DriverError as error:
        # 409 means nothing changed, and a request that lands before the task parks is dropped.
        if error.status != 409 or attempt == CREATE_ATTEMPTS:
          raise
      self._stop_following.wait(min(CREATE_BACKOFF * attempt, 2.0))

  def _follow(self, number: int, poll: float, cancelled: Event) -> dict:
    while True:
      self._check_following()
      if cancelled.is_set():
        record = self._cancel(number)
        if _iteration_finished(record):
          return record
      status = self.status()
      record = status.get("iteration") or {}
      if record.get("iterationNumber") != number:
        record = self._record(number)
      self._show_status(status, iteration=number)
      if _iteration_finished(record):
        return record
      # The task itself can end under a running iteration.
      _raise_if_failed(self.task_id, status)
      if cancelled.is_set():
        self._stop_following.wait(min(poll, 1.0))
      else:
        cancelled.wait(poll)

  def _record(self, number: int) -> dict:
    """One iteration, or an empty record while the driver has not written it yet."""
    return _unrecorded(lambda: self._driver.iteration(self.task_id, number))

  def _check_following(self) -> None:
    if self._stop_following.is_set():
      raise TaskFailed(f"session {self.task_id} was closed while the iteration was running")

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


def _raise_if_failed(task_id: str, status: dict) -> None:
  if status.get("error"):
    raise TaskFailed(f"task {task_id} failed: {status['error']}")
  if status.get("cancelled"):
    raise TaskFailed(f"task {task_id} was cancelled")


def _cleanup(work_dir: str, keep: bool) -> None:
  if not keep:
    shutil.rmtree(work_dir, ignore_errors=True)
