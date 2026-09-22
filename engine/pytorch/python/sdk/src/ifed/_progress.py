"""Progress presentation shared by local and remote handles."""

import html
import logging
import os
import sys
import time
import urllib.parse
from contextlib import contextmanager
from dataclasses import dataclass, replace
from functools import wraps
from threading import Lock, Timer
from typing import Optional, Union

ProgressMode = Union[bool, str]
_LOG = logging.getLogger(__name__)
_OUTPUT_LOCK = Lock()
_LIVE_OWNER = None
_PHASES = {"Prepare": "Preparing", "Federate": "Federating",
           "Aggregate": "Aggregating", "Finalize": "Finalizing"}
_SUCCEEDED = {"Completed", "Computation completed", "Iteration completed"}


@dataclass(frozen=True)
class _Snapshot:
  title: str
  message: str
  iteration: Optional[int] = None
  total: Optional[int] = None
  received: Optional[int] = None
  expected: Optional[int] = None
  url: Optional[str] = None
  metrics_url: Optional[str] = None
  task_id: Optional[str] = None
  percentage: Optional[int] = None

  def text(self):
    parts = [self.title, self.message]
    if self.task_id and self.task_id != self.title:
      parts.append(self.task_id)
    if self.iteration is not None:
      parts.append(f"iteration {self.iteration}" + (f"/{self.total}" if self.total else ""))
    if self.expected is not None and self.expected > 0:
      parts.append(f"contributions {self.received or 0}/{self.expected}")
    if self.percentage is not None:
      parts.append(f"{self.percentage}%")
    return " · ".join(parts)

  def html(self, elapsed):
    parts = [f"<b>{html.escape(self.title)}</b>", html.escape(self.message), f"{int(elapsed)}s"]
    body = " · ".join(parts)
    if self.task_id and self.task_id != self.title:
      label = "Task " + html.escape(self.task_id)
      if _web_url(self.url):
        label = f'<a href="{html.escape(self.url, quote=True)}" target="_blank" rel="noopener">{label}</a>'
      body += f"<div>{label}</div>"
    if self.iteration is not None:
      body += f"<div>Iteration {self.iteration}" + (f" of {self.total}" if self.total else "") + "</div>"
    if self.percentage is not None:
      body += (f'<div><progress value="{self.percentage}" max="100"></progress> '
               f"{self.percentage}%</div>")
    if self.expected is not None and self.expected > 0:
      received = max(0, min(self.received or 0, self.expected))
      body += (f'<div>Contributions <progress value="{received}" max="{self.expected}"></progress> '
               f"{received} / {self.expected}</div>")
    links = []
    for label, link in (("Workflow", self.url if not self.task_id or self.task_id == self.title else None),
                        ("Metrics", self.metrics_url)):
      if _web_url(link):
        links.append(f'<a href="{html.escape(link, quote=True)}" target="_blank" rel="noopener">{label}</a>')
    if links:
      body += "<div>" + " · ".join(links) + "</div>"
    return '<div style="padding:8px 0">' + body + "</div>"


class Progress:
  def __init__(self, mode: ProgressMode = "auto", *, title: str = "Task"):
    if mode is not True and mode is not False and not (isinstance(mode, str) and mode == "auto"):
      raise ValueError("progress must be 'auto', True, or False")
    self._lock = Lock()
    self._title = title
    self._task_id = self._url = self._metrics_url = None
    self._started = time.monotonic()
    self._last = None
    self._last_finished = False
    self._last_draw = float("-inf")
    self._depth = 0
    self._release_timer = None
    self._renderer = None
    if mode is not False:
      try:
        self._renderer = _notebook_renderer()
        if self._renderer is None:
          if sys.stderr.isatty() and os.environ.get("TERM") != "dumb":
            self._renderer = _Terminal(sys.stderr)
          elif mode is True:
            self._renderer = _Text(sys.stderr)
      except Exception as error:
        self._disable(error)
    if isinstance(self._renderer, _Notebook):
      self.update("Ready")

  def identify(self, task_id, url=None, metrics_url=None):
    with self._lock:
      self._task_id = str(task_id)
      self._url, self._metrics_url = url, metrics_url

  @contextmanager
  def operation(self, *, handoff=False):
    with self._lock:
      if self._release_timer is not None:
        self._release_timer.cancel()
        self._release_timer = None
      self._depth += 1
    try:
      yield
    finally:
      with self._lock:
        self._depth -= 1
        if self._depth == 0 and isinstance(self._renderer, _Terminal):
          if handoff and not self._last_finished and sys.exc_info()[0] is None:
            timer = Timer(0.1, lambda: self._release(timer))
            timer.daemon = True
            self._release_timer = timer
            timer.start()
          else:
            self._finish()

  def _release(self, timer):
    with self._lock:
      if self._release_timer is timer and self._depth == 0:
        self._release_timer = None
        self._finish()

  def _finish(self):
    try:
      self._renderer.finish()
    except Exception as error:
      self._disable(error)

  def update(self, message, *, iteration=None, total=None, received=None, expected=None,
             percentage=None, finished=False):
    with self._lock:
      if self._renderer is None:
        return
      try:
        if self._last is not None:
          if iteration is None:
            iteration = self._last.iteration
          if total is None:
            total = self._last.total
          if message in _PHASES and iteration == self._last.iteration and expected is None:
            received, expected = self._last.received, self._last.expected
        snapshot = _Snapshot(self._title, message, iteration, total, received, expected,
                             self._url, self._metrics_url, self._task_id,
                             max(0, min(percentage, 100)) if percentage is not None else None)
        now = time.monotonic()
        if snapshot == self._last and finished and self._last_finished:
          return
        if (not finished and self._last is not None and snapshot.message == self._last.message
            and snapshot.iteration == self._last.iteration and now - self._last_draw < 0.1):
          self._last, self._last_finished = snapshot, False
          return
        if snapshot == self._last and not finished and now - self._last_draw < 1:
          return
        if not isinstance(self._renderer, _Terminal) or self._depth:
          self._renderer.render(snapshot, now - self._started, finished)
        self._last, self._last_draw, self._last_finished = snapshot, now, finished
      except Exception as error:
        self._disable(error)

  def _disable(self, error):
    if self._release_timer is not None:
      self._release_timer.cancel()
      self._release_timer = None
    renderer, self._renderer = self._renderer, None
    if isinstance(renderer, _Terminal):
      try:
        renderer.finish(show_summary=False)
      except Exception:
        pass
    try:
      _LOG.warning("Progress display disabled (%s)", type(error).__name__)
    except Exception:
      pass


def show_progress(method):
  @wraps(method)
  def wrapped(self, *args, **kwargs):
    with self._progress.operation():
      return method(self, *args, **kwargs)
  return wrapped


def progress_for(mode, *, title="Task"):
  return mode if isinstance(mode, Progress) else Progress(mode, title=title)


class _Notebook:
  def __init__(self, display, html_type):
    self._display, self._html_type = display, html_type
    self._handle = None

  def render(self, snapshot, elapsed, finished):
    content = self._html_type(snapshot.html(elapsed))
    if self._handle is None:
      self._handle = self._display(content, display_id=True)
      if self._handle is None:
        raise RuntimeError("No updatable notebook display")
    else:
      self._handle.update(content)


def _notebook_renderer():
  try:
    from IPython import get_ipython
    from IPython.display import HTML, display
  except ImportError:
    return None
  shell = get_ipython()
  if shell is not None and getattr(shell, "kernel", None) is not None:
    return _Notebook(display, HTML)
  return None


class _Text:
  def __init__(self, stream):
    self._stream = stream
    self._last = None

  def render(self, snapshot, elapsed, finished):
    with _OUTPUT_LOCK:
      if snapshot != self._last:
        line = snapshot.text() + f" · {int(elapsed)}s"
        if _LIVE_OWNER is not None:
          _LIVE_OWNER.console.print(line)
        else:
          self._stream.write(line + "\n")
          self._stream.flush()
        self._last = snapshot


class _Animation:
  def __init__(self):
    self.target = None
    self.frames = []
    self.started = self.duration = self.elapsed_origin = 0.0
    self.finished = False
    self.from_percentage = None

  def update(self, snapshot, elapsed, finished, now):
    current = self.frame(now)[0] if self.target is not None else None
    after_phases = snapshot.message in _SUCCEEDED or snapshot.message == "Downloading result"
    if (after_phases and snapshot.expected is None and self.target is not None
        and snapshot.iteration == self.target.iteration):
      snapshot = replace(snapshot, received=self.target.received, expected=self.target.expected)
    if finished and snapshot.message in _SUCCEEDED and snapshot.total:
      snapshot = replace(snapshot, percentage=100)
    elif snapshot.message == "Downloading result" and self.target is not None:
      snapshot = replace(snapshot, percentage=self.target.percentage)
    self.elapsed_origin = now - elapsed
    if (self.target is not None and now < self.started + self.duration
        and (snapshot.message, snapshot.iteration, finished) ==
            (self.target.message, self.target.iteration, self.finished)):
      self.frames = [replace(frame, received=snapshot.received, expected=snapshot.expected)
                     if frame.iteration == snapshot.iteration else frame for frame in self.frames]
      self.frames[-1] = snapshot
      self.target = snapshot
      return
    self.target, self.finished, self.started = snapshot, finished, now
    self.frames = [snapshot]
    self.duration = 0.0
    self.from_percentage = current.percentage if current is not None else None
    if current is None or (finished and snapshot.message not in _SUCCEEDED):
      return
    phases = list(_PHASES)
    if current.message in phases and (snapshot.message in phases or after_phases):
      end = len(phases) if after_phases else phases.index(snapshot.message)
      if current.iteration == snapshot.iteration:
        steps = [replace(snapshot, message=phase) for phase in phases[phases.index(current.message) + 1:end]]
      elif current.iteration is not None and snapshot.iteration is not None and snapshot.iteration > current.iteration:
        steps = [replace(current, message=phase) for phase in phases[phases.index(current.message) + 1:]]
        steps += [replace(snapshot, message=phase) for phase in phases[:end]]
      else:
        steps = []
      self.frames = []
      for frame in [current, *steps, snapshot]:
        if frame.message in ("Aggregate", "Finalize") and frame.expected is not None:
          frame = replace(frame, received=frame.expected)
        if self.frames and self.frames[-1].message == "Federate":
          previous = self.frames[-1]
          advanced = (frame.message in ("Aggregate", "Finalize") or after_phases
                      or (frame.iteration is not None and previous.iteration is not None
                          and frame.iteration > previous.iteration))
          if advanced and previous.expected is not None and previous.received != previous.expected:
            self.frames.append(replace(previous, received=previous.expected))
        self.frames.append(frame)
      self.duration = min(0.6, 0.12 * (len(self.frames) - 1))
    elif current.percentage is not None and snapshot.percentage is not None and current.percentage != snapshot.percentage:
      self.duration = 0.24

  def frame(self, now):
    fraction = (max(0.0, (now - self.started) / self.duration)
                if self.duration and now < self.started + self.duration else 1.0)
    index = min(len(self.frames) - 1, int(fraction * (len(self.frames) - 1)))
    snapshot = self.frames[index]
    if self.from_percentage is not None and self.target.percentage is not None:
      percentage = round(self.from_percentage + fraction * (self.target.percentage - self.from_percentage))
      snapshot = replace(snapshot, percentage=percentage)
    return snapshot, max(0.0, now - self.elapsed_origin), self.finished and fraction == 1.0


class _Terminal:
  def __init__(self, stream):
    from rich.console import Console

    self.console = Console(file=stream, highlight=False, markup=False)
    self._live = None
    self._last = None
    self._summary = None
    self._stdout = self._stderr = None
    self._animation = _Animation()
    self._animation_lock = Lock()
    self._frame_error = None
    self._closing = False

  def _frame(self):
    try:
      with self._animation_lock:
        snapshot, elapsed, finished = self._animation.frame(time.monotonic())
      finished = finished and (self._closing or snapshot.message not in _SUCCEEDED)
      return _terminal_view(snapshot, elapsed, finished)
    except Exception as error:
      self._frame_error = error
      return ""

  def render(self, snapshot, elapsed, finished):
    from rich.live import Live

    global _LIVE_OWNER
    with _OUTPUT_LOCK:
      if _LIVE_OWNER is not None and _LIVE_OWNER is not self:
        if snapshot != self._last:
          _LIVE_OWNER.console.print(snapshot.text() + f" · {int(elapsed)}s")
        self._last = snapshot
        return
      if self._frame_error is not None:
        raise self._frame_error
      with self._animation_lock:
        self._animation.update(snapshot, elapsed, finished, time.monotonic())
      starting = self._live is None
      if self._live is None:
        self._closing = False
        _LIVE_OWNER = self
        self._stdout, self._stderr = sys.stdout, sys.stderr
        self._live = Live(console=self.console, get_renderable=self._frame,
                          refresh_per_second=30, transient=True,
                          redirect_stdout=_same_terminal(sys.stdout, self.console.file),
                          redirect_stderr=True)
        self._live.start()
      self._summary = _terminal_view(snapshot, elapsed, finished) if finished else None
      urgent = finished and snapshot.message not in _SUCCEEDED
      self._live.update(self._summary or "", refresh=starting or urgent)
      if self._frame_error is not None:
        raise self._frame_error
      self._last = snapshot

  def finish(self, *, show_summary=True):
    from rich.file_proxy import FileProxy

    global _LIVE_OWNER
    try:
      if show_summary and self._summary is not None and self._last.message in _SUCCEEDED:
        with self._animation_lock:
          remaining = self._animation.started + self._animation.duration - time.monotonic()
        if remaining > 0:
          time.sleep(remaining)
    finally:
      show_summary = show_summary and sys.exc_info()[0] is None
      with _OUTPUT_LOCK:
        live, self._live = self._live, None
        if live is not None:
          try:
            self._closing = True
            live.transient = not (show_summary and self._summary is not None)
            live.stop()
          finally:
            if _LIVE_OWNER is self:
              _LIVE_OWNER = None
            if isinstance(sys.stdout, FileProxy):
              sys.stdout = self._stdout
            if isinstance(sys.stderr, FileProxy):
              sys.stderr = self._stderr
          self._summary = None
          self._animation = _Animation()


def _same_terminal(first, second):
  try:
    return first.isatty() and second.isatty() and os.ttyname(first.fileno()) == os.ttyname(second.fileno())
  except (AttributeError, OSError, ValueError):
    return False


class _Bar:
  def __init__(self, completed, total):
    self.completed, self.total = completed, total

  def __rich_console__(self, console, options):
    from rich.text import Text

    width = options.max_width
    filled = round(width * max(0, min(self.completed / self.total, 1)))
    bar = Text("━" * width, style="grey50")
    bar.stylize("dark_orange", 0, filled)
    yield bar


def _terminal_view(snapshot, elapsed, finished):
  from rich.console import Group
  from rich.progress_bar import ProgressBar
  from rich.text import Text

  message = _PHASES.get(snapshot.message, snapshot.message)
  succeeded = finished and snapshot.message in _SUCCEEDED
  percentage = 100 if succeeded and snapshot.total else snapshot.percentage
  header = Text(style="white" if succeeded else "dark_orange" if finished else "")
  if finished:
    header.append("✓ " if succeeded else "• ", style="dark_orange")
  header.append(snapshot.title, style="bold")
  detail_style = "dim" if finished and not succeeded else "white"
  header.append(f" · {int(elapsed)}s", style=detail_style)
  if percentage is not None:
    header.append(f" · {percentage}%", style=detail_style)
  if snapshot.iteration is not None:
    header.append(f" · Iteration {snapshot.iteration}" + (f"/{snapshot.total}" if snapshot.total else ""),
                  style="dim" if finished and not succeeded else "")
  if succeeded:
    header.append(" · ")
    header.append("Completed", style="bold dark_orange")
  else:
    header.append(" · ", style="dim")
  if not succeeded and snapshot.message in _PHASES:
    for index, (phase, label) in enumerate(_PHASES.items()):
      if index:
        header.append(" · ", style="dim")
      if phase == "Federate" and snapshot.expected is not None and snapshot.expected > 0:
        received = snapshot.received or 0
        label += f" ({received}/{snapshot.expected})"
      style = "bold dark_orange" if snapshot.message == phase else "dim"
      header.append(label, style=style)
  elif not succeeded:
    header.append(message, style="bold dark_orange")
  rows = [header]
  if not finished:
    expected = snapshot.expected
    received = snapshot.received or 0
    if snapshot.percentage is not None:
      expected, received = 100, snapshot.percentage
    bar = (_Bar(received, expected) if expected is not None and expected > 0 else
           ProgressBar(total=None, animation_time=elapsed, style="grey50", pulse_style="dark_orange"))
    rows.append(bar)
  links = Text(style="dim")
  if snapshot.task_id:
    links.append("Task " + snapshot.task_id,
                 style=f"link {snapshot.url}" if _web_url(snapshot.url) else "")
  for label, url in (("Workflow", snapshot.url if not snapshot.task_id else None),
                     ("Metrics", snapshot.metrics_url)):
    if _web_url(url):
      if links:
        links.append(" · ")
      links.append(label, style=f"link {url}")
  if links:
    rows.append(links)
  return Group(*rows)


def _web_url(url):
  try:
    return bool(url) and urllib.parse.urlsplit(url).scheme.lower() in ("http", "https")
  except ValueError:
    return False
