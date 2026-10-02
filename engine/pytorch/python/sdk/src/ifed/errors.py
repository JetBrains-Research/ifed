"""Errors raised by the remote API."""


class DriverError(RuntimeError):
  """An HTTP failure from the driver or from artifact storage."""

  def __init__(self, message, status=None, body=None, *, url=None):
    super().__init__(message)
    self.status = status
    self.body = body
    self.url = url


class TaskFailed(RuntimeError):
  """The remote task, or one of its iterations, finished with an error or was cancelled."""
