"""Public SDK exceptions.

All are rooted in :class:`ifed.DriverError` so existing ``except DriverError``
handlers keep working across the 4.0 lifecycle changes.
"""

from ifed._http import DriverError


class ConfigurationError(DriverError):
  """The client/simulation was configured incorrectly (e.g. missing endpoint,
  or an endpoint that conflicts with an active ``ifed run`` target)."""


class RoundInProgressError(DriverError):
  """``iterate()`` was called while a previous round is still unfinalized."""


class RoundResultExpiredError(DriverError):
  """A finalized round's result is past its retention window (HTTP 410)."""


class IdleDeadlineExceededError(DriverError):
  """The task's idle deadline elapsed while waiting for round input."""


class ReporterUnavailableError(DriverError):
  """The ``ifed run`` reporting channel failed after a task was created."""
