"""Submitting a federated task to a remote IFED driver, from a notebook. Stdlib at import time."""

from ifed.remote._client import submit
from ifed.remote._http import DriverError
from ifed.remote._spec import FederatedDataset
from ifed.remote._task import Task, TaskFailed

__all__ = ["DriverError", "FederatedDataset", "Task", "TaskFailed", "submit"]
