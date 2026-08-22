"""Submitting a federated task to a remote IFED driver, from a notebook. Stdlib at import time."""

from ifed.remote._client import submit_to_driver
from ifed.remote._http import DriverError
from ifed.remote._task import Task, TaskFailed

__all__ = ["DriverError", "Task", "TaskFailed", "submit_to_driver"]
