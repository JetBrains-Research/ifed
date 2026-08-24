"""The two errors the remote API raises. Import-free, so ``ifed`` can export them."""


class DriverError(RuntimeError):
  """An HTTP failure from the driver or from artifact storage."""

  def __init__(self, message, status=None, body=None):
    super().__init__(message)
    self.status = status
    self.body = body


class TaskFailed(RuntimeError):
  """The remote task, or one of its iterations, finished with an error or was cancelled."""
