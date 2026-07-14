"""IFED client — compile an engine plan and drive declarative tasks locally.

Compile PyTorch code without transport configuration, then declare a native
task. A :class:`Client` connects to ``server=``/``IFED_SERVER`` or starts a
local simulation by discovering ``simulation.yaml`` in the current directory.
``datasets=`` remains an explicit simulation-spec override. Interactive task
creation is inert; only :meth:`Run.iterate` starts a federated iteration::

    import ifed
    import ifed_client

    model = ifed.FunctionalModel(loss=loss, params={...}, data=Iris)
    plan = ifed_client.pytorch.compile(model)
    task = ifed_client.Task(
        plan=plan,
        population=ifed_client.Population(name="/hive", cardinality=8),
        iterations=30,
        interactive=True,
    )

    with ifed_client.Client() as client:
        run = client.create_task(task)                 # registration only
        result = run.iterate(ifed_client.ModelState(params)).result()

For an interactive first round owned by the plan, call ``run.iterate()`` with
no argument. Later interactive rounds require an explicit application-defined
server state. A non-interactive :class:`Task` returns an :class:`Execution`;
omitting its ``initial_state`` selects the plan initializer.
"""

from ifed_client import pytorch
from ifed_client._defaults import AgentState, ModelState, RoundInput, RoundMarker, RoundResult
from ifed_client._http import DriverError
from ifed_client._simulator import LocalSimulator
from ifed_client.client import (
  Client,
  CompiledPlan,
  Execution,
  IterationTimeoutError,
  RoundHandle,
  Run,
)
from ifed_client.task import (
  AssignSeparationPolicy,
  ComputationPolicy,
  DataAvailability,
  Population,
  Requirements,
  Task,
)

__all__ = [
  "AgentState",
  "Client",
  "CompiledPlan",
  "Execution",
  "DriverError",
  "IterationTimeoutError",
  "LocalSimulator",
  "ModelState",
  "Population",
  "ComputationPolicy",
  "AssignSeparationPolicy",
  "Requirements",
  "DataAvailability",
  "Task",
  "RoundInput",
  "RoundHandle",
  "RoundMarker",
  "RoundResult",
  "Run",
  "pytorch",
]
