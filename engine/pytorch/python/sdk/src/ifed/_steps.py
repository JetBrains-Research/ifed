"""One background iteration at a time, with a separate Future for every outcome."""

from concurrent.futures import CancelledError, Future, wait
from threading import Event, Lock, Thread
from typing import Any, Callable, Optional


class RemoteFuture(Future[Any]):
  """A step Future whose cancel() waits for the driver's cancellation outcome."""

  def __init__(self) -> None:
    super().__init__()
    self.cancel_requested = Event()

  def set_running_or_notify_cancel(self) -> bool:
    # Keep the base Future cancellable until the driver confirms its outcome.
    return not self.cancelled()

  def running(self) -> bool:
    return not self.done()

  def cancel(self) -> bool:
    if not self.done():
      self.cancel_requested.set()
      wait([self])
    return self.cancelled()

  def set_exception(self, exception: BaseException) -> None:
    if isinstance(exception, CancelledError):
      super().cancel()
      super().set_running_or_notify_cancel()
    else:
      super().set_exception(exception)


class Steps:
  def __init__(self, *, daemon: bool = False) -> None:
    self._lock = Lock()
    self._daemon = daemon
    self._latest: Optional[Future[Any]] = None
    self._closed = False

  @property
  def latest(self) -> Optional[Future[Any]]:
    with self._lock:
      return self._latest

  def start(self, work: Callable[[], Any], *, future: Optional[Future[Any]] = None) -> Future[Any]:
    with self._lock:
      if self._closed:
        raise ValueError("this session is closed; open a new session to run more.")
      if self._latest is not None and not self._latest.done():
        raise ValueError("this session already has an iteration running; wait for its Future.")
      if future is None:
        future = Future()
      future.set_running_or_notify_cancel()
      self._latest = future
      thread = Thread(target=self._run, args=(future, work), daemon=self._daemon,
                      name="ifed-session-step")
      try:
        thread.start()
      except BaseException as error:
        future.set_exception(error)
      return future

  def close(self) -> Optional[Future[Any]]:
    with self._lock:
      self._closed = True
      return self._latest

  @staticmethod
  def _run(future: Future[Any], work: Callable[[], Any]) -> None:
    try:
      result = work()
    except BaseException as error:
      future.set_exception(error)
    else:
      future.set_result(result)
