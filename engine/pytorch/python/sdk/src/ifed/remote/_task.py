"""The handle ``submit()`` returns: poll, decode, export, cancel."""

import html
import os
import shutil
import sys
import tempfile
import time
import urllib.parse
import weakref
from typing import Any, Callable, Optional

from ifed.remote._http import Driver, download


class TaskFailed(RuntimeError):
  """The remote task finished with an error, or was cancelled."""


class Task:
  """A submitted federated task. Owns the local scratch dir only."""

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
    """Delete the local scratch dir. Does not cancel the remote task."""
    self._finalizer()

  def __enter__(self) -> "Task":
    return self

  def __exit__(self, *exc) -> None:
    self.close()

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
