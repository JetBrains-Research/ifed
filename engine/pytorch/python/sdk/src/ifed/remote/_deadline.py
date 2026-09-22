"""One monotonic time budget for remote requests and their waits."""

import math
import time
from concurrent.futures import Future
from http.client import IncompleteRead
from threading import Thread


class DeadlineExceeded(TimeoutError):
  """The caller's total time budget expired."""


class Deadline:
  def __init__(self, timeout=None):
    if timeout is not None and (not math.isfinite(timeout) or timeout < 0):
      raise ValueError("timeout must be finite and nonnegative")
    self._end = None if timeout is None else time.monotonic() + timeout

  def remaining(self, limit=None):
    if self._end is None:
      return limit
    left = self._end - time.monotonic()
    if left <= 0:
      raise DeadlineExceeded("remote operation deadline expired")
    return left if limit is None else min(left, limit)

  def sleep(self, seconds):
    time.sleep(self.remaining(seconds))
    self.remaining()

  def call(self, operation):
    self.remaining()
    if self._end is None:
      return operation()
    future = Future()

    def run():
      try:
        self.remaining()
        future.set_result(operation())
      except BaseException as error:
        future.set_exception(error)

    # Socket timeouts cannot bound DNS resolution or a slowly trickling response.
    Thread(target=run, daemon=True, name="ifed-http").start()
    try:
      result = future.result(timeout=self.remaining())
    except Exception:
      self.remaining()
      raise
    self.remaining()
    return result

  def read(self, response):
    if self._end is None:
      return response.read()
    chunks = []
    while True:
      self.remaining()
      block = response.read1(65536)
      self.remaining()
      if not block:
        body = b"".join(chunks)
        if getattr(response, "length", None):
          raise IncompleteRead(body, response.length)
        return body
      chunks.append(block)
