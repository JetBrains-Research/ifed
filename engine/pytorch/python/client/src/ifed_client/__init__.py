"""IFED client — drive federated compute from a local loop.

One :class:`Client` behaves like a Spark session: with a ``server=`` (or
``IFED_SERVER``) it connects to a deployment; without one it spins up a real
local IFED simulation from ``datasets=``. Either way you ``compile`` a model
once and ``submit`` end-to-end tasks against it::

    import ifed
    import ifed_client

    model = ifed.FunctionalModel(loss_fn, params={...}, data=Iris, batch_size=32)
    with ifed_client.Client(datasets="simulation.yaml") as client:
        plan = client.compile(model, population="/hive", cardinality=2)
        state = plan.submit(state)      # one end-to-end task; loop lives here

For a multi-round loop, ``open`` a run instead — ONE interactive task whose
iterations you drive one at a time (assign-separation spans the whole run)::

        with plan.open(rounds=60, cardinality=8, separation=3) as run:
            for _ in range(60):
                state = my_local_step(run.next(state))
"""

from ifed_client._defaults import AgentState, RoundInput, RoundMarker, RoundResult
from ifed_client._http import DriverError
from ifed_client._simulator import LocalSimulator
from ifed_client.client import Client, CompiledPlan, IterationTimeoutError, Run

__all__ = [
  "AgentState",
  "Client",
  "CompiledPlan",
  "DriverError",
  "IterationTimeoutError",
  "LocalSimulator",
  "RoundInput",
  "RoundMarker",
  "RoundResult",
  "Run",
]
