import os
import sys

# --import-mode=importlib keeps this directory off sys.path, so siblings need it added by hand
sys.path.append(os.path.dirname(__file__))


import threading
from types import SimpleNamespace

import pytest


@pytest.fixture
def notebook(monkeypatch):
  from ifed import _progress

  calls = []
  view = SimpleNamespace(calls=calls, failure=None)

  def update(content):
    calls.append(("update", content, threading.get_ident()))
    if view.failure is not None:
      raise view.failure

  def display(content, *, display_id):
    assert display_id is True
    calls.append(("display", content, threading.get_ident()))
    return SimpleNamespace(update=update)

  monkeypatch.setattr(_progress, "_notebook_renderer", lambda: _progress._Notebook(display, str))
  return view


@pytest.fixture
def terminal(monkeypatch):
  import io
  from ifed import _progress

  class Stream(io.StringIO):
    def isatty(self):
      return True

  stream = Stream()
  monkeypatch.setattr(_progress, "_notebook_renderer", lambda: _progress._Terminal(stream))
  monkeypatch.setenv("TERM", "xterm-256color")
  return stream
