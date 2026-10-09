"""Progress presentation shared by local and remote handles."""

from ._failures import diagnostic_counts

import html
import logging
import os
import sys
import time
import urllib.parse
import uuid
from contextlib import contextmanager
from dataclasses import dataclass, replace
from functools import wraps
from threading import Lock, Timer
from typing import Optional, Tuple, Union

ProgressMode = Union[bool, str]
_LOG = logging.getLogger(__name__)
_OUTPUT_LOCK = Lock()
_LIVE_OWNER = None
_PHASES = {"Prepare": "Preparing", "Federate": "Federating",
           "Aggregate": "Aggregating", "Finalize": "Finalizing"}
_SUCCEEDED = {"Completed", "Computation completed", "Iteration completed"}

_NOTEBOOK_STYLE = """<style>
.ifed-progress {
  --ifed-ink: var(--jp-ui-font-color1, light-dark(#24262b, #f0f0f2));
  --ifed-muted: var(--jp-ui-font-color2, light-dark(#646971, #aeb2ba));
  --ifed-paper: var(--jp-layout-color0, light-dark(#fff, #202124));
  --ifed-line: var(--jp-border-color2, light-dark(#e4e6ea, #40434a));
  --ifed-track: var(--jp-layout-color2, light-dark(#edeef1, #393c43));
  --ifed-accent: light-dark(#b95208, #ffac65);
  --ifed-fill: light-dark(#e57827, #efa15e);
  --ifed-error: light-dark(#b32631, #ff9ba4);
  --ifed-warning: light-dark(#806600, #f4d35e);
  width: 100%; max-width: 720px; box-sizing: border-box; padding: 20px;
  border: 1px solid var(--ifed-line); border-radius: 10px; margin: 8px 0;
  background: var(--ifed-paper); color: var(--ifed-ink);
  font-family: var(--jp-ui-font-family, sans-serif); font-size: 14px; line-height: 1.5;
}
[data-jp-theme-light="true"] .ifed-progress { color-scheme: light; }
[data-jp-theme-light="false"] .ifed-progress { color-scheme: dark; }
.ifed-progress-header, .ifed-progress-heading { display: flex; align-items: center; flex-wrap: wrap; gap: 6px 12px; }
.ifed-progress-header { justify-content: space-between; }
.ifed-progress .ifed-progress-title { color: var(--ifed-ink); font-size: 16px; font-weight: bold; overflow-wrap: anywhere; min-width: 0; }
.ifed-progress-iteration { color: var(--ifed-muted); }
.ifed-progress-figures { font-variant-numeric: tabular-nums; white-space: nowrap; }
.ifed-progress-status { color: var(--ifed-accent); font-weight: bold; overflow-wrap: anywhere; }
.ifed-progress-error { color: var(--ifed-error); }
.ifed-progress-phases { display: flex; flex-wrap: wrap; gap: 8px 18px; margin-top: 14px; }
.ifed-progress-phase { display: inline-flex; align-items: center; gap: 7px; color: var(--ifed-muted); font-size: 13px; }
.ifed-progress-phase::before { content: ""; width: 7px; height: 7px; border-radius: 50%; background: var(--ifed-track); }
.ifed-progress-phase.past::before { background: var(--ifed-muted); }
.ifed-progress-phase[aria-current="step"] { color: var(--ifed-accent); font-weight: bold; }
.ifed-progress-phase[aria-current="step"]::before { background: var(--ifed-fill); }
.ifed-progress-track { height: 6px; border-radius: 6px; background: var(--ifed-track); overflow: hidden; margin-top: 14px; }
.ifed-progress-fill { height: 100%; border-radius: inherit; background: var(--ifed-fill); }
.ifed-progress-pulse { width: 25%; animation: ifed-progress-pulse 1.5s ease-in-out infinite alternate; }
@keyframes ifed-progress-pulse { from { transform: translateX(0); } to { transform: translateX(300%); } }
@media (prefers-reduced-motion: reduce) { .ifed-progress-pulse { animation: none; } }
.ifed-progress-links { display: flex; flex-wrap: wrap; gap: 6px 12px; margin-top: 14px; font-size: 12px; overflow-wrap: anywhere; }
.ifed-progress-links a { color: var(--jp-content-link-color, light-dark(#365b96, #a5c6ff)); text-decoration: none; }
.ifed-progress-links a:hover { text-decoration: underline; }
.ifed-progress-errors { margin-top: 10px; color: #dc2626; font-size: 13px; overflow-wrap: anywhere; }
.ifed-progress-warnings { margin-top: 10px; color: var(--ifed-warning); font-size: 13px; font-variant-numeric: tabular-nums; overflow-wrap: anywhere; }
.ifed-progress-warnings summary { cursor: pointer; width: fit-content; }
.ifed-progress-warning-counts { padding: 6px 0 0 17px; }
</style>"""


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
  warnings: Tuple[Tuple[str, int], ...] = ()
  diagnostics: Tuple[Tuple[str, int], ...] = ()
  errors: Tuple[Tuple[str, int], ...] = ()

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
    parts.extend(f"Error: {category}: {count}" for category, count in self.errors + self.diagnostics)
    parts.extend(f"Warning: {category}: {count}" for category, count in self.warnings)
    return " · ".join(parts)

  def html(self, elapsed, finished, *, display_id=None):
    succeeded = finished and self.message in _SUCCEEDED
    percentage = 100 if succeeded and self.total else self.percentage
    title = html.escape(self.title)
    heading = f'<strong class="ifed-progress-title">{title}</strong>'
    if self.iteration is not None:
      iteration = f"Iteration {self.iteration}" + (f"/{self.total}" if self.total else "")
      heading += f'<span class="ifed-progress-iteration">{iteration}</span>'
    if finished or self.message not in _PHASES:
      message = "Completed" if succeeded else html.escape(self.message)
      error = " ifed-progress-error" if finished and not succeeded else ""
      heading += f'<span class="ifed-progress-status{error}">{message}</span>'
    figures = f"{int(elapsed)}s" + (f" · {percentage}%" if percentage is not None else "")
    body = (f'<div class="ifed-progress-header"><div class="ifed-progress-heading">{heading}</div>'
            f'<span class="ifed-progress-figures">{figures}</span></div>')
    received = max(0, min(self.received or 0, self.expected or 0))
    if not finished and self.message in _PHASES:
      phases = []
      current = list(_PHASES).index(self.message)
      for index, (phase, label) in enumerate(_PHASES.items()):
        if phase == "Federate" and self.expected and self.expected > 0:
          label += f" ({received}/{self.expected})"
        past = " past" if index < current else ""
        active = ' aria-current="step"' if index == current else ""
        phases.append(f'<span class="ifed-progress-phase{past}"{active}>{label}</span>')
      body += '<div class="ifed-progress-phases" aria-label="Iteration phases">' + "".join(phases) + '</div>'
    if not finished:
      value, total, label = percentage, 100, "Overall task progress"
      if value is None and self.expected and self.expected > 0:
        value, total, label = received, self.expected, "Contributions"
      if value is None:
        attributes = f'aria-valuetext="{html.escape(self.message, quote=True)}"'
        fill = '<div class="ifed-progress-fill ifed-progress-pulse"></div>'
      else:
        attributes = f'aria-valuemin="0" aria-valuemax="{total}" aria-valuenow="{value}"'
        fill = f'<div class="ifed-progress-fill" style="width:{max(0, min(value / total * 100, 100)):g}%"></div>'
      body += f'<div class="ifed-progress-track" role="progressbar" aria-label="{label}" {attributes}>{fill}</div>'
    links = []
    if self.task_id:
      label = "Task " + html.escape(self.task_id)
      if _web_url(self.url):
        label = f'<a href="{html.escape(self.url, quote=True)}" target="_blank" rel="noopener">{label}</a>'
      links.append(label)
    for label, link in (("Workflow", self.url if not self.task_id else None),
                        ("Metrics", self.metrics_url)):
      if _web_url(link):
        links.append(f'<a href="{html.escape(link, quote=True)}" target="_blank" rel="noopener">{label}</a>')
    if links:
      body += '<div class="ifed-progress-links">' + "".join(links) + "</div>"
    for label, css, entries in (("Errors", "errors", self.errors + self.diagnostics),
                                ("Warnings", "warnings", self.warnings)):
      if not entries:
        continue
      counts = "".join(f'<div>{html.escape(category).replace(chr(10), "<br>")}: {count}</div>' for category, count in entries)
      body += (f'<details class="ifed-progress-{css}"><summary><strong>{label}</strong> ({sum(count for _, count in (self.errors if css == "errors" else self.warnings))})</summary>'
               f'<div>{counts}</div></details>')
    identity = f' id="{display_id}"' if display_id else ""
    rendered = _NOTEBOOK_STYLE + f'<div class="ifed-progress" role="status"{identity}>' + body + '</div>'
    if (self.errors or self.warnings or self.diagnostics) and display_id:
      # Keep disclosure state across replacement of notebook output HTML.
      rendered += """<script>(() => {
        const key = "%s";
        for (const details of document.getElementById(key).querySelectorAll('details')) {
          const section = key + ':' + details.className;
          try { details.open = sessionStorage.getItem(section) === 'true'; } catch (_) {}
          details.addEventListener('toggle', () => {
            try { sessionStorage.setItem(section, String(details.open)); } catch (_) {}
          });
        }
      })();</script>""" % display_id
    return rendered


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
  def operation(self, *, handoff=False, summarize=True):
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
            self._finish(show_summary=summarize or self._last is None or self._last.message not in _SUCCEEDED)

  def _release(self, timer):
    with self._lock:
      if self._release_timer is timer and self._depth == 0:
        self._release_timer = None
        self._finish()

  def _finish(self, *, show_summary=True):
    try:
      self._renderer.finish(show_summary=show_summary)
    except Exception as error:
      self._disable(error)

  def update(self, message, *, iteration=None, total=None, received=None, expected=None,
             percentage=None, finished=False, warnings=None, diagnostics=None, errors=None):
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
        if warnings is None:
          counts = self._last.warnings if self._last is not None and iteration == self._last.iteration else ()
        else:
          counts = tuple(sorted((key, count) for key, count in warnings.items()
                                if isinstance(key, str) and type(count) is int and count > 0))
        error_counts = (self._last.errors if self._last is not None and iteration == self._last.iteration else ()) if errors is None else tuple(sorted(
          (key, count) for key, count in errors.items() if isinstance(key, str) and type(count) is int and count > 0))
        details = (self._last.diagnostics if self._last is not None and iteration == self._last.iteration else ()) if diagnostics is None else diagnostic_counts(diagnostics)
        snapshot = _Snapshot(self._title, message, iteration, total, received, expected,
                             self._url, self._metrics_url, self._task_id,
                             max(0, min(percentage, 100)) if percentage is not None else None, counts, details, error_counts)
        now = time.monotonic()
        if snapshot == self._last and finished and self._last_finished:
          return
        if (not finished and self._last is not None and snapshot.message == self._last.message
            and snapshot.errors == self._last.errors
            and snapshot.warnings == self._last.warnings
            and snapshot.diagnostics == self._last.diagnostics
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


def show_progress(method=None, *, summarize=True):
  if method is None:
    return lambda method: show_progress(method, summarize=summarize)
  @wraps(method)
  def wrapped(self, *args, **kwargs):
    with self._progress.operation(summarize=summarize):
      return method(self, *args, **kwargs)
  return wrapped


def progress_for(mode, *, title="Task"):
  return mode if isinstance(mode, Progress) else Progress(mode, title=title)


class _Notebook:
  def __init__(self, display, html_type):
    self._display, self._html_type = display, html_type
    self._handle = None
    self._last = None
    self._animation = _Animation()
    self._display_id = "ifed-progress-" + uuid.uuid4().hex

  def render(self, snapshot, elapsed, finished):
    if snapshot.message == "Computation completed":
      finished = False
      if snapshot.total:
        snapshot = replace(snapshot, percentage=100)
    elif (snapshot.message == "Downloading result" and self._last is not None
          and snapshot.iteration == self._last.iteration):
      snapshot = replace(snapshot, percentage=self._last.percentage)
    now = time.monotonic()
    self._animation.update(snapshot, elapsed, finished, now)
    while True:
      self._draw(*self._animation.frame(now))
      remaining = self._animation.started + self._animation.duration - now
      if remaining <= 0:
        break
      time.sleep(min(1 / 30, remaining))
      now = time.monotonic()
    self._last = self._animation.target

  def _draw(self, snapshot, elapsed, finished):
    content = self._html_type(snapshot.html(elapsed, finished, display_id=self._display_id))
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
    self.transition_started = 0.0
    self.finished = False
    self.from_percentage = None

  def update(self, snapshot, elapsed, finished, now):
    current = self.frame(now)[0] if self.target is not None else None
    if now >= self.started + self.duration:
      self.transition_started = now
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
      self.duration = min(max(0, self.transition_started + 0.6 - now),
                          0.12 * (len(self.frames) - 1))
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


class _Header:
  def __init__(self, title, details, status, *, compact_status=None, prefix=None, style=""):
    from rich.text import Text

    self.title, self.details, self.status = title, details, status
    self.compact_status = compact_status if compact_status is not None else status
    self.prefix = prefix if prefix is not None else Text()
    self.style = style

  @property
  def plain(self):
    return self.prefix.plain + self.title.plain + self.details.plain + self.status.plain

  def __rich_console__(self, console, options):
    from rich.text import Text

    width = options.max_width
    status = self.status
    if self.prefix.cell_len + min(self.title.cell_len, 12) + self.details.cell_len + status.cell_len > width:
      status = self.compact_status
    title_width = width - self.prefix.cell_len - self.details.cell_len - status.cell_len
    line = Text(style=self.style, no_wrap=True, overflow="ellipsis")
    line.append(self.prefix)
    if title_width > 0:
      title = self.title.copy()
      title.truncate(title_width, overflow="ellipsis")
      line.append(title)
      line.append(self.details)
      line.append(status)
    else:
      line.append(status[3:])
    yield line


def _terminal_view(snapshot, elapsed, finished):
  from rich.console import Group
  from rich.constrain import Constrain
  from rich.progress_bar import ProgressBar
  from rich.text import Text

  message = _PHASES.get(snapshot.message, snapshot.message)
  succeeded = finished and snapshot.message in _SUCCEEDED
  percentage = 100 if succeeded and snapshot.total else snapshot.percentage
  prefix = Text("• ", style="dark_orange") if finished and not succeeded else None
  title = Text(snapshot.title, style="bold")
  detail_style = "dim" if finished and not succeeded else "white"
  details = Text(f" · {int(elapsed)}s", style=detail_style)
  if percentage is not None:
    details.append(f" · {percentage}%", style=detail_style)
  if snapshot.iteration is not None:
    details.append(f" · Iteration {snapshot.iteration}" + (f"/{snapshot.total}" if snapshot.total else ""),
                   style="dim" if finished and not succeeded else "")
  status = Text()
  compact_status = None
  if succeeded:
    status.append(" · ")
    status.append("Completed", style="bold dark_orange")
  else:
    status.append(" · ", style="dim")
  if not succeeded and snapshot.message in _PHASES:
    for index, (phase, label) in enumerate(_PHASES.items()):
      if index:
        status.append(" · ", style="dim")
      if phase == "Federate" and snapshot.expected is not None and snapshot.expected > 0:
        received = snapshot.received or 0
        label += f" ({received}/{snapshot.expected})"
      style = "bold dark_orange" if snapshot.message == phase else "dim"
      status.append(label, style=style)
      if snapshot.message == phase:
        compact_status = Text(" · ", style="dim")
        compact_status.append(label, style=style)
  elif not succeeded:
    status.append(message, style="bold dark_orange")
  header = _Header(title, details, status, compact_status=compact_status, prefix=prefix,
                   style="white" if succeeded else "dark_orange" if finished else "")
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
  for label, color, entries in (("Error", "red", snapshot.errors + snapshot.diagnostics),
                                ("Warning", "yellow", snapshot.warnings)):
    for category, count in entries:
      row = Text(f"{label}: {category}: {count}", style=color)
      row.stylize("bold", 0, len(label))
      rows.append(row)
  return Constrain(Group(*rows), width=100)


def _web_url(url):
  try:
    return bool(url) and urllib.parse.urlsplit(url).scheme.lower() in ("http", "https")
  except ValueError:
    return False
