"""Submitting a federated task to a remote IFED driver, from a notebook. Stdlib at import time."""

from ifed.errors import DriverError, TaskFailed
from ifed.remote._client import submit_to_driver
from ifed.remote._task import Session, Task

__all__ = ["DriverError", "Session", "Task", "TaskFailed", "submit_to_driver"]
