"""IFED interactive-task client.

Drive a federated task one iteration at a time from a local loop::

    import ifed
    import ifed_client

    model = ifed.FunctionalModel(loss_fn, params={...}, data=Iris, batch_size=32)
    client = ifed_client.Client("http://localhost:55004")
    task = client.create_task(model, population="/hive", cardinality=2, iterations=100)
    state = task.run_iteration(state)   # None on iteration 1 -> pickled init runs
    task.complete()

``LocalClient`` offers the identical surface in-process (real compile, real
pickles, real native training) for debugging.
"""

from ifed_client._defaults import AgentState, RoundInput, RoundMarker, RoundResult
from ifed_client._http import DriverError
from ifed_client.client import Client, IterationHandle, IterationTimeoutError, Task, TaskStatus
from ifed_client.local import LocalClient, LocalTask

__all__ = [
  "AgentState",
  "Client",
  "DriverError",
  "IterationHandle",
  "IterationTimeoutError",
  "LocalClient",
  "LocalTask",
  "RoundInput",
  "RoundMarker",
  "RoundResult",
  "Task",
  "TaskStatus",
]
