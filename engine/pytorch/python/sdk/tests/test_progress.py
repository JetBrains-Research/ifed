import io
import sys
from types import ModuleType, SimpleNamespace

import pytest

from ifed import _progress
from ifed._progress import Progress, _Animation, _Snapshot, _terminal_view


@pytest.mark.parametrize("mode", [None, 0, 1, "plain", "tqdm", [], {}])
def test_invalid_modes(mode):
  with pytest.raises(ValueError, match="progress must"):
    Progress(mode)


def test_disabled_does_not_inspect_environment(monkeypatch, capsys):
  def unexpected():
    raise AssertionError("IPython inspected")
  monkeypatch.setattr(_progress, "_notebook_renderer", unexpected)
  Progress(False).update("Running", finished=True)
  assert capsys.readouterr() == ("", "")


@pytest.mark.parametrize("mode,visible", [("auto", False), (True, True), (False, False)])
def test_noninteractive_modes(monkeypatch, capsys, mode, visible):
  monkeypatch.setattr(_progress, "_notebook_renderer", lambda: None)
  view = Progress(mode)
  view.update("Completed", finished=True)
  out, err = capsys.readouterr()
  assert out == ""
  assert ("Completed" in err) is visible


def test_plain_output_changes_only_when_status_changes(monkeypatch, capsys):
  monkeypatch.setattr(_progress, "_notebook_renderer", lambda: None)
  ticks = iter([0, 0, 1, 3, 5])
  monkeypatch.setattr(_progress.time, "monotonic", lambda: next(ticks))
  view = Progress(True)
  view.update("Federate", iteration=1, total=2, received=1, expected=3)
  view.update("Federate", iteration=1, total=2, received=1, expected=3)
  view.update("Completed", finished=True)
  out, err = capsys.readouterr()
  assert out == ""
  assert err.count("Federate") == 1
  assert "iteration 1/2" in err
  assert "contributions 1/3" in err
  assert "Completed" in err


def test_notebook_escapes_content_and_ignores_unsafe_links(notebook):
  view = Progress()
  view.identify('<script>task</script>', 'https://example.test/?x="<&', 'javascript:alert(1)')
  view.update("<Failed>", iteration=2, total=3, received=1, expected=4, finished=True)
  rendered = notebook.calls[-1][1]
  assert "<script>" not in rendered and "&lt;script&gt;" in rendered
  assert "&lt;Failed&gt;" in rendered
  assert 'role="progressbar"' not in rendered
  assert "&quot;&lt;&amp;" in rendered
  assert "javascript:" not in rendered
  view.identify("task", "https://[invalid")
  view.update("Completed", finished=True)
  assert "Completed" in notebook.calls[-1][1]


def test_notebook_phase_strip_uses_one_overall_bar_and_keeps_links(notebook):
  view = Progress(title="Sequential")
  view.identify("task-123", "https://example.test/task", "https://example.test/metrics")
  view.update("Federate", iteration=1, total=2, received=1, expected=2, percentage=27)
  rendered = notebook.calls[-1][1]
  assert 'aria-current="step">Federating (1/2)</span>' in rendered
  assert rendered.count('role="progressbar"') == 1
  assert 'aria-label="Overall task progress"' in rendered
  assert 'aria-valuenow="27"' in rendered
  assert 'style="width:27%"' in rendered
  assert "Iteration 1/2" in rendered
  assert rendered.index('>Finalizing</span>') < rendered.index('>Task task-123</a>')
  assert '>Metrics</a>' in rendered
  assert '>Workflow</a>' not in rendered


def test_notebook_warning_counts_follow_links_and_survive_completion(notebook):
  view = Progress(title="IrisNet")
  view.identify("task-123", "https://example.test/task")
  view.update("Federate", iteration=1, warnings={"NETWORK": 1, "ENGINE_CRASH": 2, "TIMEOUT": 0})
  rendered = notebook.calls[-1][1]
  assert rendered.index('>Task task-123</a>') < rendered.index('<summary><strong>Warnings</strong> (3)</summary>')
  assert rendered.index('ENGINE_CRASH: 2') < rendered.index('NETWORK: 1')
  assert 'TIMEOUT' not in rendered
  assert '<details class="ifed-progress-warnings">' in rendered
  display_id = view._renderer._display_id
  assert f'const key = "{display_id}"' in rendered
  view.update("Completed", finished=True)
  assert '<summary><strong>Warnings</strong> (3)</summary>' in notebook.calls[-1][1]
  assert f'const key = "{display_id}"' in notebook.calls[-1][1]
  view.update("Starting iteration", iteration=2)
  assert '<details' not in notebook.calls[-1][1]


def test_warning_changes_render_even_when_phase_update_is_throttled(notebook, animation_clock):
  view = Progress()
  view.update("Federate", iteration=1, warnings={"NETWORK": 1})
  view.update("Federate", iteration=1, warnings={"NETWORK": 2})
  assert 'NETWORK: 2' in notebook.calls[-1][1]
  view.update("Federate", iteration=1, warnings={})
  assert '<details' not in notebook.calls[-1][1]


def test_notebook_warning_categories_are_escaped():
  snapshot = _Snapshot("Task", "Federate", warnings=(("<script>alert(1)</script>", 1),))
  rendered = snapshot.html(0, False)
  assert '<script>' not in rendered
  assert '&lt;script&gt;alert(1)&lt;/script&gt;: 1' in rendered


@pytest.mark.parametrize("finished", [False, True])
def test_terminal_warning_rows_are_yellow_and_below_task_link(finished):
  snapshot = _Snapshot("Task", "Completed" if finished else "Federate", task_id="task-123",
                       warnings=(("ENGINE_CRASH", 1), ("NETWORK", 2)))
  rows = list(_terminal_view(snapshot, 3, finished).renderable.renderables)
  assert rows[-3].plain == "Task task-123"
  assert [(row.plain, row.style) for row in rows[-2:]] == [
    ("Warning: ENGINE_CRASH: 1", "yellow"), ("Warning: NETWORK: 2", "yellow")]
  assert 'Warning: ENGINE_CRASH: 1 · Warning: NETWORK: 2' in snapshot.text()


@pytest.mark.parametrize("message", ["Completed", "Iteration completed"])
@pytest.mark.parametrize("total", [None, 2])
def test_notebook_completion_has_summary_without_bar_or_phases(message, total):
  rendered = _Snapshot("Sequential", message, 2, total).html(68, True)
  assert '<strong class="ifed-progress-title">Sequential</strong>' in rendered
  assert '✓' not in rendered
  assert '>Completed</span>' in rendered
  assert 'role="progressbar"' not in rendered
  assert '<div class="ifed-progress-phases"' not in rendered
  assert ('68s · 100%' in rendered) is (total is not None)


@pytest.mark.parametrize("message", ["Failed", "Cancelled", "Stopped waiting; task may still be running"])
def test_notebook_unsuccessful_end_does_not_claim_completion(message):
  rendered = _Snapshot("Sequential", message, 1, 2, percentage=27).html(30, True)
  assert f'ifed-progress-error">{message}</span>' in rendered
  assert '>Completed</span>' not in rendered
  assert 'role="progressbar"' not in rendered
  assert '100%' not in rendered.split('</style>')[1]


def test_notebook_unknown_total_uses_contribution_bar_or_indeterminate_state():
  rendered = _Snapshot("Sequential", "Federate", 1, received=1, expected=2).html(30, False)
  assert 'aria-label="Contributions"' in rendered
  assert 'aria-valuemax="2" aria-valuenow="1"' in rendered
  assert 'style="width:50%"' in rendered
  assert '>30s</span>' in rendered
  rendered = _Snapshot("Sequential", "Compiling").html(2, False)
  assert 'aria-valuetext="Compiling"' in rendered
  assert 'aria-valuenow=' not in rendered
  assert '<div class="ifed-progress-fill ifed-progress-pulse">' in rendered


@pytest.mark.parametrize("outcome", ["Completed", "Result unavailable"])
def test_notebook_keeps_title_and_bar_stable_until_result_is_ready(notebook, outcome):
  view = Progress(title="Sequential")
  view.update("Finalize", iteration=2, total=2, received=2, expected=2, percentage=90)
  view.update("Computation completed", finished=True)
  view.update("Downloading result")
  for _, rendered, _ in notebook.calls[-2:]:
    assert '<strong class="ifed-progress-title">Sequential</strong>' in rendered
    assert 'aria-valuenow="100"' in rendered
    assert '<div class="ifed-progress-fill ifed-progress-pulse">' not in rendered
    assert '✓' not in rendered
  view.update(outcome, finished=True)
  rendered = notebook.calls[-1][1]
  assert '✓' not in rendered
  assert ('>Completed</span>' in rendered) is (outcome == "Completed")
  assert 'role="progressbar"' not in rendered


def test_notebook_session_download_does_not_invent_total_progress(notebook):
  view = Progress()
  view.update("Computation completed", iteration=1, finished=True)
  view.update("Downloading result", iteration=2)
  assert '100%' not in notebook.calls[-1][1].split('</style>')[1]


@pytest.fixture
def animation_clock(monkeypatch):
  now = [0.0]
  monkeypatch.setattr(_progress.time, "monotonic", lambda: now[0])
  def advance(seconds):
    now[0] += seconds
  monkeypatch.setattr(_progress.time, "sleep", advance)
  return now


@pytest.mark.parametrize("destination", ["Finalize", "Computation completed"])
def test_notebook_replays_missed_phases_before_latest_status(notebook, animation_clock, destination):
  view = Progress()
  view.update("Prepare", iteration=1, total=1, received=0, expected=2, percentage=10)
  notebook.calls.clear()
  view.update(destination, percentage=90, finished=destination == "Computation completed")
  phases = []
  for _, rendered, _ in notebook.calls:
    if 'aria-current="step">' in rendered:
      phase = rendered.split('aria-current="step">')[1].split('</span>')[0]
      if not phases or phases[-1] != phase:
        phases.append(phase)
  assert phases == ["Preparing", "Federating (0/2)", "Federating (2/2)", "Aggregating", "Finalizing"]
  assert animation_clock[0] <= 0.6
  if destination == "Computation completed":
    assert '>Computation completed</span>' in notebook.calls[-1][1]
    assert 'aria-valuenow="100"' in notebook.calls[-1][1]


@pytest.mark.parametrize("message", ["Failed", "Cancelled", "Stopped waiting; task may still be running"])
def test_notebook_errors_do_not_replay_successful_phases(notebook, animation_clock, message):
  view = Progress()
  view.update("Prepare", iteration=1, total=1, received=0, expected=2)
  notebook.calls.clear()
  view.update(message, finished=True)
  assert len(notebook.calls) == 1
  assert f'ifed-progress-error">{message}</span>' in notebook.calls[0][1]
  assert animation_clock[0] == 0


def test_display_failure_disables_once(notebook, caplog):
  view = Progress()
  notebook.failure = RuntimeError("disconnected")
  view.update("Running")
  view.update("Completed", finished=True)
  assert len(notebook.calls) == 2
  assert caplog.text.count("Progress display disabled") == 1


@pytest.mark.parametrize("error", [KeyboardInterrupt, SystemExit])
def test_display_does_not_swallow_interrupts(notebook, error):
  view = Progress()
  notebook.failure = error()
  with pytest.raises(error):
    view.update("Running")


@pytest.mark.parametrize("kernel", [None, object()])
def test_notebook_detection_requires_kernel(monkeypatch, kernel):
  ipython = ModuleType("IPython")
  ipython.get_ipython = lambda: SimpleNamespace(kernel=kernel)
  display = ModuleType("IPython.display")
  display.HTML, display.display = str, lambda *a, **kw: None
  monkeypatch.setitem(sys.modules, "IPython", ipython)
  monkeypatch.setitem(sys.modules, "IPython.display", display)
  assert isinstance(_progress._notebook_renderer(), _progress._Notebook) is (kernel is not None)


def test_repeated_final_update_is_rendered_once(notebook):
  view = Progress()
  view.update("Failed", finished=True)
  view.update("Failed", finished=True)
  assert len(notebook.calls) == 2



def test_terminal_starts_only_during_operations_and_releases_between_them(terminal):
  view = Progress()
  assert terminal.getvalue() == ""
  with view.operation():
    view.update("Submitted")
    assert _progress._LIVE_OWNER is not None
  assert _progress._LIVE_OWNER is None
  saved = terminal.getvalue()
  view.identify("task-123")
  assert terminal.getvalue() == saved
  with view.operation():
    view.update("Completed", iteration=1, total=1, finished=True)
  assert _progress._LIVE_OWNER is None
  assert "Task task-123" in terminal.getvalue()


def test_terminal_nested_operations_leave_one_final_summary(terminal, monkeypatch):
  from rich.live import Live
  from rich.text import Text

  stopped = []
  stop = Live.stop
  def record_stop(live):
    stopped.append(live)
    stop(live)
  monkeypatch.setattr(Live, "stop", record_stop)
  view = Progress(title="StatsMapper")
  with view.operation():
    view.update("Waiting")
    with view.operation():
      view.update("Computation completed", iteration=1, total=1, finished=True)
    assert stopped == []
    view.update("Downloading result")
    view.update("Completed", finished=True)
  assert len(stopped) == 1
  assert stopped[0]._refresh_thread is None
  assert "StatsMapper" in Text.from_ansi(terminal.getvalue()).plain
  assert "✓" not in Text.from_ansi(terminal.getvalue()).plain
  assert "100% · Iteration 1/1" in Text.from_ansi(terminal.getvalue()).plain
  assert view._last.iteration == view._last.total == 1


def test_terminal_concurrent_handles_use_one_live_display(terminal):
  first, second = Progress(title="First"), Progress(title="Second")
  with first.operation():
    first.update("Federate", received=1, expected=2)
    owner = _progress._LIVE_OWNER
    with second.operation():
      second.update("Completed", finished=True)
      assert _progress._LIVE_OWNER is owner
    first.update("Completed", finished=True)
  assert _progress._LIVE_OWNER is None
  assert "Second" in terminal.getvalue()


def test_redirected_stdout_is_never_intercepted(terminal, capsys):
  view = Progress()
  original = sys.stdout
  with view.operation():
    view.update("Federate", received=1, expected=2)
    assert sys.stdout is original
    print('{"result": 42}')
  assert sys.stdout is original
  assert capsys.readouterr().out == '{"result": 42}\n'


@pytest.mark.parametrize("failure_point", ["start", "update", "stop"])
def test_rich_failure_restores_streams_and_preserves_computation(terminal, monkeypatch, caplog, failure_point):
  from rich.live import Live

  original_stdout, original_stderr = sys.stdout, sys.stderr
  method = getattr(Live, failure_point)
  def fail(live, *args, **kwargs):
    method(live, *args, **kwargs)
    raise RuntimeError("display broken")
  monkeypatch.setattr(Live, failure_point, fail)
  view = Progress()
  with view.operation():
    view.update("Running")
    result = 42
    view.update("Completed", finished=True)
  assert result == 42
  assert sys.stdout is original_stdout
  assert sys.stderr is original_stderr
  assert _progress._LIVE_OWNER is None
  assert caplog.text.count("Progress display disabled") == 1


def test_terminal_interrupt_restores_cursor_and_streams(terminal):
  original = sys.stderr
  view = Progress()
  with pytest.raises(KeyboardInterrupt):
    with view.operation():
      view.update("Running")
      raise KeyboardInterrupt()
  assert sys.stderr is original
  assert _progress._LIVE_OWNER is None
  assert '\x1b[?25h' in terminal.getvalue()


@pytest.mark.parametrize("width", [24, 80, 100, 140, 240])
def test_rich_layout_fits_terminal_width_and_does_not_parse_task_markup(width):
  from rich.console import Console

  stream = io.StringIO()
  console = Console(file=stream, width=width, color_system=None)
  snapshot = _Snapshot("[red]StatsMapper[/red]", "Federate", 1, 3, 1, 2,
                       "javascript:alert(1)", None, "task-123")
  console.print(_terminal_view(snapshot, 4, False))
  rendered = stream.getvalue()
  assert all(len(line) <= min(width, 100) for line in rendered.splitlines())
  assert len(next(line for line in rendered.splitlines() if "━" in line)) == min(width, 100)
  if width >= 80:
    assert '[red]' in rendered
  assert 'javascript' not in rendered
  assert '%' not in rendered


@pytest.mark.parametrize("width", [24, 40, 80, 100, 140])
@pytest.mark.parametrize("phase", ["Prepare", "Federate", "Aggregate", "Finalize"])
@pytest.mark.parametrize("title", ["BertForSequenceClassification", "模型" + "界" * 50])
def test_long_model_name_keeps_terminal_phases_on_one_line(width, phase, title):
  from rich.cells import cell_len
  from rich.console import Console

  stream = io.StringIO()
  console = Console(file=stream, width=width, color_system=None)
  snapshot = _Snapshot(title, phase, 1, received=0, expected=1, task_id="task-123")
  console.print(_terminal_view(snapshot, 12, False))
  lines = stream.getvalue().splitlines()
  assert len(lines) == 3
  assert all(cell_len(line) <= min(width, 100) for line in lines)
  assert _progress._PHASES[phase] in lines[0]
  assert lines[2] == "Task task-123"
  if width >= 100:
    assert "…" in lines[0]
    assert "Preparing · Federating (0/1) · Aggregating · Finalizing" in lines[0]
  else:
    assert sum(label in lines[0] for label in _progress._PHASES.values()) == 1


def test_terminal_header_adapts_when_terminal_is_resized():
  from rich.console import Console

  stream = io.StringIO()
  console = Console(file=stream, width=100, color_system=None)
  view = _terminal_view(_Snapshot("BertForSequenceClassification", "Federate", 1,
                                  received=0, expected=1), 12, False)
  console.print(view)
  assert "Finalizing" in stream.getvalue().splitlines()[0]
  stream.seek(0)
  stream.truncate()
  console.width = 40
  console.print(view)
  assert len(stream.getvalue().splitlines()) == 2
  assert "Federating (0/1)" in stream.getvalue().splitlines()[0]
  assert "Finalizing" not in stream.getvalue()


@pytest.mark.parametrize("width", [24, 40, 80, 100])
@pytest.mark.parametrize("message", ["Completed", "Cancelled"])
def test_long_model_name_keeps_terminal_summary_on_one_line(width, message):
  from rich.console import Console

  stream = io.StringIO()
  console = Console(file=stream, width=width, color_system=None)
  snapshot = _Snapshot("BertForSequenceClassification" * 5, message, 2, 2, task_id="task-123")
  console.print(_terminal_view(snapshot, 17, True))
  lines = stream.getvalue().splitlines()
  assert len(lines) == 2
  assert message in lines[0]
  assert lines[1] == "Task task-123"


@pytest.mark.parametrize("message,expected", [("Prepare", None), ("Federate", 0), ("Federate", 2)])
def test_active_phases_show_a_bar_without_inventing_progress(message, expected):
  from rich.console import Console
  from rich.text import Text

  stream = io.StringIO()
  console = Console(file=stream, width=80, force_terminal=True, color_system="standard", no_color=False)
  snapshot = _Snapshot("StatsMapper", message, 1, 1, 1, expected)
  console.print(_terminal_view(snapshot, 4, False))
  rendered = Text.from_ansi(stream.getvalue()).plain
  assert "━" in rendered
  assert ("Federating (1/2)" in rendered) is (expected == 2)
  assert "%" not in rendered


def test_terminal_output_is_routed_above_live_display(terminal, monkeypatch):
  monkeypatch.setattr(_progress, "_same_terminal", lambda *args: True)
  original = sys.stdout
  view = Progress()
  with view.operation():
    view.update("Running")
    print("user output")
    view.update("Completed", finished=True)
  assert sys.stdout is original
  assert "user output" in terminal.getvalue()


def test_overall_bar_fills_between_iterations():
  from rich.color import Color
  from rich.console import Console
  from rich.text import Text

  lengths = []
  for percentage in (20, 60):
    stream = io.StringIO()
    console = Console(file=stream, width=80)
    snapshot = _Snapshot("StatsMapper", "Aggregate", 6, 10, percentage=percentage)
    console.print(_terminal_view(snapshot, 25, False))
    rendered = Text.from_ansi(stream.getvalue()).plain
    assert f"{percentage}%" in rendered
    lengths.append(sum(segment.text.count("━") for segment in console.render(_terminal_view(snapshot, 25, False))
                       if segment.style and segment.style.color == Color.parse("dark_orange")))
  assert 0 < lengths[0] < lengths[1]


def test_phase_header_continuous_bar_and_task_link():
  from rich.console import Console

  console = Console(width=140)
  view = _terminal_view(_Snapshot("StatsMapper", "Aggregate", 9, 10, 10, 10,
                                  "https://example.test/task", task_id="task-123", percentage=88), 44, False)
  segments = list(console.render(view))
  plain = "".join(segment.text for segment in segments)
  assert "StatsMapper · 44s · 88% · Iteration 9/10 · Preparing · Federating (10/10) · Aggregating · Finalizing" in plain
  bar_line = next(line for line in plain.splitlines() if "━" in line)
  assert set(bar_line) == {"━"}
  assert len(bar_line) == 100
  header = next(iter(view.renderable.renderables))
  assert header.plain.startswith("StatsMapper · 44s · 88% · Iteration 9/10")
  assert any(segment.text == "Aggregating" and segment.style.bold
             and segment.style.color.name == "dark_orange" for segment in segments if segment.style)
  assert any(segment.text == "Task task-123" and segment.style.link == "https://example.test/task"
             for segment in segments if segment.style)
  assert "Workflow" not in plain


def test_local_contribution_counts_survive_later_phases_but_reset_next_iteration(notebook, animation_clock):
  view = Progress()
  view.update("Federate", iteration=1, total=2, received=1, expected=2)
  view.update("Federate", iteration=1, total=2, received=2, expected=2)
  view.update("Aggregate", iteration=1)
  assert view._last.received == view._last.expected == 2
  view.update("Prepare", iteration=2)
  assert view._last.received is view._last.expected is None


def test_animation_visits_missed_phases_and_only_interpolates_confirmed_percentage():
  animation = _Animation()
  animation.update(_Snapshot("Task", "Prepare", 1, 10, percentage=1), 0, False, 0)
  animation.update(_Snapshot("Task", "Finalize", 1, 10, 2, 2, percentage=9), 1, False, 1)
  frames = [animation.frame(now)[0] for now in (1, 1.13, 1.25, 1.37)]
  assert [frame.message for frame in frames] == ["Prepare", "Federate", "Aggregate", "Finalize"]
  assert [frame.percentage for frame in frames] == sorted(frame.percentage for frame in frames)
  assert frames[0].percentage == 1 and frames[-1].percentage == 9
  assert [(frame.received, frame.expected) for frame in frames[1:]] == [(2, 2)] * 3


def test_federation_count_completes_before_aggregation_is_highlighted():
  animation = _Animation()
  animation.update(_Snapshot("Task", "Federate", 1, 10, 0, 2), 0, False, 0)
  animation.update(_Snapshot("Task", "Aggregate", 1, 10, 2, 2), 1, False, 1)
  frames = [animation.frame(now)[0] for now in (1, 1.13, 1.25)]
  assert [(frame.message, frame.received) for frame in frames] == [
    ("Federate", 0), ("Federate", 2), ("Aggregate", 2),
  ]


def test_previous_iteration_count_completes_before_next_iteration_resets_it():
  animation = _Animation()
  animation.update(_Snapshot("Task", "Prepare", 1, 10, 0, 2), 0, False, 0)
  animation.update(_Snapshot("Task", "Prepare", 5, 10, 0, 2), 1, False, 1)
  frames = [animation.frame(1 + tick / 100)[0] for tick in range(61)]
  phases = []
  for frame in frames:
    state = (frame.iteration, frame.message, frame.received)
    if not phases or phases[-1] != state:
      phases.append(state)
  assert phases == [(1, "Prepare", 0), (1, "Federate", 0), (1, "Federate", 2),
                    (1, "Aggregate", 2), (1, "Finalize", 2), (5, "Prepare", 0)]


def test_federation_cancellation_does_not_complete_counts():
  animation = _Animation()
  animation.update(_Snapshot("Task", "Federate", 1, 10, 0, 2), 0, False, 0)
  animation.update(_Snapshot("Task", "Cancelled", 1, 10, 0, 2), 1, True, 1)
  snapshot, _, finished = animation.frame(1)
  assert snapshot.message == "Cancelled" and snapshot.received == 0 and finished


def test_animation_skips_whole_missed_iterations_and_has_a_bounded_duration():
  animation = _Animation()
  animation.update(_Snapshot("Task", "Prepare", 1, 100, percentage=0), 0, False, 0)
  animation.update(_Snapshot("Task", "Finalize", 90, 100, percentage=90), 1, False, 1)
  frames = [animation.frame(1 + tick / 100)[0] for tick in range(61)]
  assert {frame.iteration for frame in frames} == {1, 90}
  assert {frame.message for frame in frames} == set(_progress._PHASES)
  assert frames[-1].message == "Finalize" and frames[-1].iteration == 90


@pytest.mark.parametrize("message", ["Failed", "Cancelled", "Stopped waiting; task may still be running"])
def test_animation_failure_cancellation_and_timeout_are_immediate(message):
  animation = _Animation()
  animation.update(_Snapshot("Task", "Prepare", 1, 10), 0, False, 0)
  animation.update(_Snapshot("Task", "Finalize", 1, 10), 1, False, 1)
  animation.update(_Snapshot("Task", message, 1, 10), 1.05, True, 1.05)
  snapshot, elapsed, finished = animation.frame(1.05)
  assert snapshot.message == message and finished
  assert animation.duration == 0


def test_repeated_status_does_not_restart_pending_animation():
  animation = _Animation()
  animation.update(_Snapshot("Task", "Prepare", 1, 10), 0, False, 0)
  final = _Snapshot("Task", "Finalize", 1, 10, 2, 2, percentage=9)
  animation.update(final, 1, False, 1)
  for tick in range(1, 40):
    animation.update(final, 1 + tick / 100, False, 1 + tick / 100)
  assert animation.frame(1.4)[0].message == "Finalize"


def test_fast_phase_updates_cannot_postpone_animation_indefinitely():
  animation = _Animation()
  for tick in range(100):
    now = tick * 0.04
    iteration = tick // 4 + 1
    phase = list(_progress._PHASES)[tick % 4]
    animation.update(_Snapshot("Task", phase, iteration, 25), now, False, now)
    if now >= 0.6:
      assert animation.frame(now)[0].iteration >= iteration - 4


def test_local_progress_counts_completed_work_and_leaves_finalize_unfinished():
  from ifed.player import _local_progress

  updates = []
  progress = SimpleNamespace(update=lambda phase, **values: updates.append(values))
  for iteration in (1, 2):
    for phase, received in (("Prepare", 0), ("Federate", 0), ("Federate", 1),
                            ("Federate", 2), ("Aggregate", 2), ("Finalize", 2)):
      _local_progress(progress, phase, iteration, 2, 2, received)
  percentages = [update["percentage"] for update in updates]
  assert percentages == [9, 18, 27, 36, 36, 45, 54, 63, 72, 81, 81, 90]
  _local_progress(progress, "Federate", 3, None, 2, 1)
  assert updates[-1]["percentage"] is None


def test_completion_keeps_remaining_phases_through_result_download():
  animation = _Animation()
  animation.update(_Snapshot("Task", "Prepare", 1, 1, percentage=10), 0, False, 0)
  for message in ("Computation completed", "Downloading result", "Completed"):
    animation.update(_Snapshot("Task", message, 1, 1), 1, message != "Downloading result", 1)
  frames = [animation.frame(now) for now in (1.13, 1.25, 1.37, 1.5)]
  assert [snapshot.message for snapshot, _, _ in frames] == ["Federate", "Aggregate", "Finalize", "Completed"]
  assert frames[-1][0].percentage == 100 and frames[-1][2]


def test_ui_timer_animates_between_status_calls_and_stops_with_operation(terminal, monkeypatch):
  from threading import Event, get_ident

  reached = Event()
  rendered = []
  render = _progress._terminal_view
  main_thread = get_ident()
  def record(snapshot, elapsed, finished):
    rendered.append((snapshot.message, get_ident()))
    if snapshot.message == "Finalize":
      reached.set()
    return render(snapshot, elapsed, finished)
  monkeypatch.setattr(_progress, "_terminal_view", record)
  view = Progress()
  with view.operation():
    view.update("Prepare", iteration=1, total=1)
    timer = view._renderer._live._refresh_thread
    view.update("Finalize", iteration=1, total=1)
    assert reached.wait(2)
  timer.join(timeout=1)
  assert not timer.is_alive()
  assert {message for message, thread in rendered if thread != main_thread} >= {"Federate", "Aggregate"}


def test_interrupting_completion_animation_still_stops_timer_and_restores_streams(terminal, monkeypatch):
  def interrupt(seconds):
    raise KeyboardInterrupt()
  monkeypatch.setattr(_progress.time, "sleep", interrupt)
  stdout, stderr = sys.stdout, sys.stderr
  view = Progress()
  with pytest.raises(KeyboardInterrupt):
    with view.operation():
      view.update("Prepare", iteration=1, total=1)
      timer = view._renderer._live._refresh_thread
      view.update("Completed", finished=True)
  timer.join(timeout=1)
  assert not timer.is_alive()
  assert sys.stdout is stdout and sys.stderr is stderr
  assert _progress._LIVE_OWNER is None


def test_final_summary_uses_elapsed_time_after_animation(terminal, monkeypatch):
  from rich.text import Text

  now = [0.0]
  monkeypatch.setattr(_progress.time, "monotonic", lambda: now[0])
  def advance(seconds):
    now[0] += seconds
  monkeypatch.setattr(_progress.time, "sleep", advance)
  view = Progress()
  with view.operation():
    view.update("Prepare", iteration=1, total=1)
    now[0] = 1.8
    view.update("Completed", finished=True)
  assert "Task · 2s · 100% · Iteration 1/1 · Completed" in Text.from_ansi(terminal.getvalue()).plain


def test_completed_header_keeps_live_field_order_without_phases():
  snapshot = _Snapshot("StatsMapper", "Completed", 10, 10, 2, 2)
  header = next(iter(_terminal_view(snapshot, 48, True).renderable.renderables))
  assert header.plain == "StatsMapper · 48s · 100% · Iteration 10/10 · Completed"


def test_submission_handoff_reuses_live_display(terminal):
  view = Progress()
  with view.operation(handoff=True):
    view.update("Submitted")
    live = view._renderer._live
  timer = view._release_timer
  assert view._renderer._live is live
  with view.operation():
    view.update("Prepare", iteration=1, total=1)
    assert view._renderer._live is live
    view.update("Completed", finished=True)
  timer.join(timeout=1)
  assert _progress._LIVE_OWNER is None


def test_unused_handoff_releases_terminal(terminal):
  stdout, stderr = sys.stdout, sys.stderr
  view = Progress()
  with view.operation(handoff=True):
    view.update("Submitted")
  timer = view._release_timer
  timer.join(timeout=2)
  assert not timer.is_alive()
  assert _progress._LIVE_OWNER is None
  assert sys.stdout is stdout and sys.stderr is stderr


def test_cancelled_handoff_timer_cannot_release_a_later_handoff(terminal, monkeypatch):
  class Timer:
    def __init__(self, interval, callback):
      self.callback = callback
    def start(self):
      pass
    def cancel(self):
      pass
  monkeypatch.setattr(_progress, "Timer", Timer)
  view = Progress()
  with view.operation(handoff=True):
    view.update("Submitted")
  old_timer = view._release_timer
  with view.operation(handoff=True):
    view.update("Waiting")
  old_timer.callback()
  assert _progress._LIVE_OWNER is not None
  view._release_timer.callback()
  assert _progress._LIVE_OWNER is None


def test_success_keeps_live_bar_until_operation_finishes(terminal):
  view = Progress()
  with view.operation():
    view.update("Computation completed", iteration=1, total=1, finished=True)
    frame = view._renderer._frame()
    assert len(list(frame.renderable.renderables)) == 2
    assert "✓" not in next(iter(frame.renderable.renderables)).plain
    view.update("Downloading result")
    assert len(list(view._renderer._frame().renderable.renderables)) == 2
    view.update("Completed", finished=True)


def test_regular_status_updates_share_timer_frames_but_errors_refresh_immediately(terminal, monkeypatch):
  from rich.live import Live

  refreshes = []
  update = Live.update
  def record(live, renderable, *, refresh=False):
    refreshes.append(refresh)
    update(live, renderable, refresh=refresh)
  monkeypatch.setattr(Live, "update", record)
  view = Progress()
  with view.operation():
    view.update("Compiling")
    view.update("Initialized")
    view.update("Prepare", iteration=1, total=1)
    view.update("Failed", finished=True)
  assert refreshes == [True, False, False, True]
