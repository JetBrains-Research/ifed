"""``submit(plan, datastore)``: apply what code, to what data, how.

The datastore decides where the run happens: ``FederatedDatastore`` submits to a driver and
real agents train on their own data; ``LocalDatastore`` runs the same plan in this process
over parquet files. Both return a handle with ``wait()``, ``result()`` and ``export()``.
"""

import os
import shutil
import weakref
from dataclasses import dataclass, field
from typing import TYPE_CHECKING, Any, Callable, NoReturn, Optional, Union

if TYPE_CHECKING:
  from ifed.remote import Task

PHASES = ("prepare", "aggregate", "finalize")


@dataclass(frozen=True)
class Plan:
  """The code: a ``FederatedModel`` and the server callbacks around it."""

  model: type
  init: Optional[Callable[..., Any]] = None
  prepare: Optional[Callable[..., Any]] = None
  aggregate: Optional[Callable[..., Any]] = None
  finalize: Optional[Callable[..., Any]] = None
  export: Optional[Callable[[Any, str], None]] = None
  # The CLI's --input: the seed directory init() is handed, or None when unseeded.
  init_dir: Optional[str] = None

  def __post_init__(self) -> None:
    if self.model is None:
      raise ValueError("Plan needs model=<FederatedModel subclass>.")
    missing = [name for name in PHASES if getattr(self, name) is None]
    if missing:
      raise ValueError(
        f"A plan defines all of {list(PHASES)} or none of them, and {missing} are missing."
      )
    if self.init is None:
      raise ValueError(
        "init= is required: PyTorch's serverComputesInitialState is false, so the initial server "
        "state is computed at compile time and uploaded as sourceState."
      )

  @property
  def name(self) -> str:
    return getattr(self.model, "__name__", "plan")


@dataclass(frozen=True)
class FederatedDataset:
  """A dataset an agent must hold, overriding what the plan's ``source()`` implies."""

  name: str
  min_count: int = 1
  slice: Optional[int] = None
  version: Optional[str] = None
  alias: Optional[str] = None


@dataclass(frozen=True)
class ParquetDataset:
  """A dataset one local agent reads, as a parquet file on this machine."""

  name: str
  path: str

  def __post_init__(self) -> None:
    if not self.name:
      raise ValueError("ParquetDataset needs a dataset name.")
    if not self.path:
      raise ValueError(f"ParquetDataset('{self.name}') needs path=<parquet file>.")


@dataclass(frozen=True, kw_only=True)
class FederatedDatastore:
  """The agents and the data they hold: which population, how many, and what they must have."""

  server: str = "prod"
  population: str = "/"
  cardinality: int = 2
  datasets: Optional[list[FederatedDataset]] = None
  version: Optional[str] = None
  cpu_count: Optional[int] = None
  memory_mb: Optional[int] = None
  disk_available_mb: Optional[int] = None
  gpu: Optional[bool] = None
  gpu_memory_mb: Optional[int] = None
  gpu_name: Optional[str] = None
  sandbox_heap_mb: Optional[int] = None
  platform: Optional[str] = None
  arch: Optional[str] = None
  engine_version: Optional[list[str]] = None
  runtime_version: str = "*"

  def __post_init__(self) -> None:
    from ifed.remote import _spec

    if self.cardinality < 1:
      raise ValueError(f"cardinality must be at least 1, got {self.cardinality}.")
    _spec.validate_datasets(self.datasets)


@dataclass(frozen=True, kw_only=True)
class LocalDatastore:
  """Parquet files on this machine: one file per dataset per agent, so the files are the agents."""

  datasets: list[ParquetDataset] = field(default_factory=list)

  def __post_init__(self) -> None:
    counts: dict[str, int] = {}
    for dataset in self.datasets:
      counts[dataset.name] = counts.get(dataset.name, 0) + 1
    if len(set(counts.values())) > 1:
      raise ValueError(
        f"LocalDatastore has a different number of files per dataset ({counts}), so the agent "
        f"count is ambiguous. List every dataset once per agent, repeating a shared file."
      )

  def agents(self) -> list[dict[str, str]]:
    """One ``{dataset: path}`` per agent, in the order the files were listed."""
    by_name: dict[str, list[str]] = {}
    for dataset in self.datasets:
      by_name.setdefault(dataset.name, []).append(dataset.path)
    count = max((len(paths) for paths in by_name.values()), default=1)
    return [{name: paths[index] for name, paths in by_name.items()} for index in range(count)]


class LocalTask:
  """A plan run in this process. The loop runs on the first ``wait()`` or ``result()``."""

  task_id: str = "local"
  url: Optional[str] = None
  metrics_url: Optional[str] = None

  def __init__(
    self, *, plan: Plan, datastore: LocalDatastore, iterations: int, keep: bool = False
  ) -> None:
    self._plan = plan
    self._datastore = datastore
    self._iterations = iterations
    self._keep = keep
    self._work_dir: Optional[str] = None
    self._state: Any = None
    self._done = False
    self._finalizer: Optional[weakref.finalize] = None

  @property
  def work_dir(self) -> Optional[str]:
    """The scratch dir holding the compiled plan and the materialized datasets, once it exists."""
    return self._work_dir

  def wait(self, timeout: Optional[float] = None, poll: float = 2.0) -> "LocalTask":
    """Run the plan. ``timeout`` and ``poll`` have no effect: the loop is in-process."""
    self._run()
    return self

  def result(self) -> Any:
    """The decoded server state after the last iteration."""
    self._run()
    return self._state

  def export(self, out_dir: str) -> None:
    """Run the plan's ``export(state, out_dir)`` on the result."""
    if self._plan.export is None:
      raise ValueError(f"plan '{self._plan.name}' has no export(); pass export= to Plan()")
    os.makedirs(out_dir, exist_ok=True)
    self._plan.export(self.result(), out_dir)

  def cancel(self, force: bool = False) -> NoReturn:
    raise ValueError(
      "a local run has nothing to cancel: it happens inside wait()/result(), so it is either "
      "not started or already finished."
    )

  def close(self) -> None:
    """Delete the local scratch dir, unless it was submitted with ``keep=True``."""
    if self._finalizer is not None:
      self._finalizer()

  def __enter__(self) -> "LocalTask":
    return self

  def __exit__(self, *exc) -> None:
    self.close()

  def __repr__(self) -> str:
    return f"LocalTask(plan={self._plan.name!r}, finished={self._done})"

  def _run(self) -> None:
    if self._done:
      return
    import tempfile

    from ifed.player import play_plan

    for dataset in self._datastore.datasets:
      if not os.path.isfile(dataset.path):
        raise FileNotFoundError(
          f"dataset '{dataset.name}' has no parquet at '{dataset.path}' (cwd {os.getcwd()})"
        )
    parquets = [
      {name: os.path.abspath(path) for name, path in agent.items()}
      for agent in self._datastore.agents()
    ]
    if self._work_dir is None:
      self._work_dir = tempfile.mkdtemp(prefix="ifed-local-")
      self._finalizer = weakref.finalize(self, _cleanup, self._work_dir, self._keep)
    # This handle owns the scratch dir, so the player does not announce it.
    self._state = play_plan(
      self._plan,
      parquets=parquets,
      iterations=self._iterations,
      work_dir=self._work_dir,
      input_dir=self._plan.init_dir,
      announce=False,
    )
    self._done = True
    if self._keep:
      print(f"Scratch kept at {self._work_dir}")


def _cleanup(work_dir: str, keep: bool) -> None:
  if not keep:
    shutil.rmtree(work_dir, ignore_errors=True)


def submit(
  plan: Plan,
  datastore: Union[FederatedDatastore, LocalDatastore],
  *,
  iterations: int = 2,
  assign_delta: Optional[int] = None,
  metrics: Optional[str] = None,
  metrics_project: Optional[str] = None,
  keep: bool = False,
) -> Union["Task", LocalTask]:
  """Run ``plan`` over ``datastore`` for ``iterations`` iterations, and return a handle.

  ``assign_delta`` is the assignment separation: how many iterations an agent sits out after
  contributing. ``metrics`` names a metrics backend for the driver to report to.
  """
  if not isinstance(plan, Plan):
    raise TypeError(
      f"submit() takes a Plan first, got {type(plan).__name__}. "
      "Build one with Plan(model=..., init=..., prepare=..., aggregate=..., finalize=...)."
    )
  if iterations < 1:
    raise ValueError(
      f"iterations must be at least 1, got {iterations}. Client-driven tasks "
      "(iterationCount = 0) are created and stepped through the driver HTTP API "
      "(POST /driver/v1/tasks{,/{id}/iterations})."
    )
  if isinstance(datastore, LocalDatastore):
    for name, value in (("assign_delta", assign_delta), ("metrics", metrics),
                        ("metrics_project", metrics_project)):
      if value is not None:
        raise ValueError(
          f"{name}= is a driver setting and a LocalDatastore has no driver; drop it or "
          f"submit to a FederatedDatastore."
        )
    return LocalTask(plan=plan, datastore=datastore, iterations=iterations, keep=keep)
  if isinstance(datastore, FederatedDatastore):
    from ifed.remote import _client

    return _client.submit_to_driver(
      plan,
      datastore,
      iterations=iterations,
      assign_delta=assign_delta,
      metrics=metrics,
      metrics_project=metrics_project,
      keep=keep,
    )
  raise TypeError(
    f"submit() takes a FederatedDatastore or a LocalDatastore, got {type(datastore).__name__}."
  )
