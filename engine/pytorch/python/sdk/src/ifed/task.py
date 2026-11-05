"""``submit(plan, datastore)``: apply what code, to what data, how.

The datastore decides where the run happens: ``FederatedDatastore`` submits to a driver and
real agents train on their own data; ``LocalDatastore`` runs the same plan in this process
over parquet files. Both return a handle with ``wait()`` and ``result()``.

``session(plan, datastore)`` runs one iteration at a time: ``step()`` returns a Future
whose result is the new server state. The next step continues from that state.
"""

import logging
import os
import shutil
import weakref
from concurrent.futures import Future, wait
from copy import deepcopy
from dataclasses import dataclass, field
from functools import cached_property
from threading import Lock
from typing import TYPE_CHECKING, Any, Callable, NoReturn, Optional, Union

from ifed._steps import Steps
from ifed._progress import ProgressMode, progress_for, show_progress
from ifed.agent_schema import AgentSchema, _bind_agent_schema, _resolve_agent_schema

if TYPE_CHECKING:
  from ifed.remote import Session, Task

PHASES = ("prepare", "aggregate", "finalize")

# Local compilation and phase execution share process-wide state.
_LOCAL_EXECUTION = Lock()
_LOG = logging.getLogger(__name__)

# absent, as opposed to a state that carries the slot and left it None
_UNSET = object()


@dataclass(frozen=True)
class Plan:
  """The code: a ``FederatedModel`` and the server callbacks around it."""

  model: type
  init: Optional[Callable[[], Any]] = None
  prepare: Optional[Callable[..., Any]] = None
  aggregate: Optional[Callable[..., Any]] = None
  finalize: Optional[Callable[..., Any]] = None
  # Where the build reads from: the directory the compile step stands in, so init() and the
  # model's __init__ read their files relative to it. The CLI's --input sets it; None
  # compiles where the caller stands.
  input_dir: Optional[str] = None
  agent_schema: Optional[AgentSchema] = None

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
    schema = _resolve_agent_schema(self.model, self.aggregate, self.agent_schema)
    object.__setattr__(self, "agent_schema", schema)
    object.__setattr__(self, "aggregate", _bind_agent_schema(self.aggregate, schema))

  @property
  def name(self) -> str:
    return getattr(self.model, "__name__", "plan")

  @cached_property
  def init_state(self) -> Any:
    """The state iteration one starts from — ``init()`` run once, with the weights filled in.

    ``init()`` runs on the first read and the value is kept, so this is the state the task
    uploads and not another draw: an ``init`` that initializes a net at random, or reads a
    checkpoint that has since changed on disk, still names one starting point here.

    A state whose ``params`` are ``None`` carries no weights on purpose — round one starts from
    the ones ``net=`` baked into the plan, which is what ``FedAvg`` leaves to the agents. Those
    weights are filled in here, so ``plan.loss(plan.init_state.params, data)`` scores the round
    the plan is about to run either way. Weights the plan did set are left exactly as they are.

    The dict is this plan's own copy: writing into it cannot reach the ``net`` the task
    compiles or the state it uploads.
    """
    state = self._initial
    params = getattr(state, "params", _UNSET)
    # a state naming the slot something else keeps its own shape: nothing here knows where a
    # field called model_params holds weights, and a plan written by hand bakes in none to fill
    if params is _UNSET or not hasattr(state, "_replace"):
      return state
    if params is None:
      params = _baked_params(self.model)
    if not isinstance(params, dict):
      return state
    return state._replace(params={name: value.detach().clone() for name, value in params.items()})

  @cached_property
  def _initial(self) -> Any:
    """What ``init()`` returned, run once: the state a task uploads, weights and all."""
    from ifed.compiler.compiler import _in

    # the compile runs a plan's own callbacks where its files are, and this is one of them
    with _in(self.input_dir):
      return self.init()

  def loss(
    self,
    params: dict[str, Any],
    dataset: Union[
      "BuiltInDataset", "ParquetDataset", list[Union["BuiltInDataset", "ParquetDataset"]]
    ],
    *,
    batch_size: Optional[int] = None,
    device: str = "cpu",
  ) -> float:
    """The row-weighted mean of the plan's own loss over rows this process holds.

    Local post-processing: the plan's own ``source()``, ``forward()`` and ``loss()`` run right
    here, over data this machine already has. No agent is involved, nothing is sent, and
    nothing is added to the privacy cost -- which is why it sits on the plan, inert code,
    rather than on the session that talks to clients.

    It is the number a round reports as its ``loss``: put the same rows through a round whose
    ``local_epochs`` is 1 and whose batch holds every row, and it reports exactly this value.
    A round that trains longer than that reports an average over weights that moved during it,
    which this does not and should not match. Two more differences are worth knowing:

    * A plan built with ``evaluate=`` trains on a random ``1 - holdout`` share of each agent's
      rows, redrawn every round, and only those rows reach the loss it reports. This scores
      every row you pass, so the two numbers differ and no local call could align them.
    * Dropout and batch-norm layers run here in eval mode, so repeated calls at the same
      weights give one number. A round trains through them instead.

    Args:
      params: The weights to score, as ``plan.init_state.params`` and every round's
        ``ServerState.params`` carry them.
      dataset: One ``ifed.BuiltInDataset`` or ``ifed.ParquetDataset``, or a list of them for a
        plan reading more than one -- the same objects ``LocalDatastore(datasets=[...])``
        takes. Not a bare row list: the dataset names the fields ``source()`` reads under.
        Pass ``[]`` for a plan built with ``generator=``; it generates its own rows.
      batch_size: Rows per forward pass, defaulting to the plan's own
        ``build_train(batch_size=...)`` -- so a holdout too large to forward whole is batched
        the way the plan trains, rather than at a size nothing chose. The reduction is
        row-weighted, so the result does not depend on it.
      device: Where the forward runs.
    """
    run = getattr(self.model, "_ifed_loss", None)
    if run is None:
      if getattr(self.model, "_ifed_caller", None) == "build_collect":
        raise ValueError(
          f"plan.loss scores a forward against a loss, and '{self.name}' was built by "
          f"build_collect, which has no loss at all: a collecting round takes no gradient, so "
          f"there is nothing here to score."
        )
      if getattr(self.model, "_ifed_caller", None) == "build_evaluate":
        raise ValueError(
          f"plan.loss scores a forward against a loss, and '{self.name}' was built by "
          f"build_evaluate, which takes no loss at all: a measuring round takes no gradient, "
          f"so there is nothing here to score. Build the same net through build_train to "
          f"score a loss over rows you hold."
        )
      raise ValueError(
        f"plan.loss needs what build_train knows -- a forward, a loss, and which datasets "
        f"source() reads in what order -- and '{self.name}' carries none of it: the model "
        f"was written by hand. Call model.source(...) with your own dataset views and then "
        f"model.loss(output, data): it accumulates the same rows and loss_sum buffers, so "
        f"loss_sum / rows.clamp_min(1) is the number a round reports."
      )
    return run(params, dataset, batch_size=batch_size, device=device)


def _baked_params(model) -> Optional[dict]:
  """The trainable weights ``build_train``'s ``net=`` baked in, or None for a hand-written plan."""
  net = getattr(model, "_ifed_net", None)
  if net is None:
    return None
  return {name: value for name, value in net.named_parameters() if value.requires_grad}


@dataclass(frozen=True)
class FederatedDataset:
  """A dataset an agent must hold, overriding what the plan's ``source()`` implies."""

  name: str
  min_count: int = 1
  slice: Optional[int] = None
  version: Optional[str] = None
  alias: Optional[str] = None


class _ParquetSource(os.PathLike):
  """A parquet path that carries its ``transform`` to the materializer."""

  def __init__(self, path: str, transform: Callable[[Any], Any]) -> None:
    self.path = path
    self.transform = transform

  def __fspath__(self) -> str:
    return self.path


@dataclass(frozen=True)
class ParquetDataset:
  """A dataset one local agent reads, as a parquet file on this machine.

  ``transform`` rewrites the loaded file before it is materialized: it takes the
  ``pyarrow.Table`` read off disk and returns the table to train on, so it can drop rows, add
  columns or rename them without touching the file. It runs in this process, on this machine's
  copy of the data, so it applies to a local run only -- a real agent's data is its own.
  """

  name: str
  path: str
  transform: Optional[Callable[[Any], Any]] = None

  def __post_init__(self) -> None:
    if not self.name:
      raise ValueError("ParquetDataset needs a dataset name.")
    if not self.path:
      raise ValueError(f"ParquetDataset('{self.name}') needs path=<parquet file>.")
    if self.transform is not None and not callable(self.transform):
      raise TypeError(
        f"ParquetDataset('{self.name}') transform= is {type(self.transform).__name__}, not a "
        f"function of one pyarrow.Table."
      )

  @property
  def _source(self) -> Any:
    # A plain path when there is nothing to carry, so an untransformed dataset stays a string.
    if self.transform is None:
      return self.path
    return _ParquetSource(self.path, self.transform)


@dataclass(frozen=True)
class BuiltInDataset:
  """A dataset one local agent holds as rows or columns, strings included.

  Pass either ``rows`` (one dict per record) or ``columns`` (one sequence or tensor per
  field). Inputs are retained until materialization, which produces independent tensors.
  ``schema`` supplies declared types and shapes; undeclared fields infer their types.
  """

  name: str
  rows: Optional[list[dict[str, Any]]] = None
  schema: tuple = field(default=(), repr=False, compare=False)
  columns: Optional[dict[str, Any]] = field(default=None, kw_only=True)

  def __post_init__(self) -> None:
    if not self.name:
      raise ValueError("BuiltInDataset needs a dataset name.")
    if (self.rows is None) == (self.columns is None):
      raise ValueError("BuiltInDataset needs exactly one of rows= or columns=.")
    if self.columns is not None:
      _check_columns(self.name, self.columns)
      missing = {descriptor.name for descriptor in self.schema}.difference(self.columns)
      if missing:
        raise ValueError(f"{self.name}: missing columns {sorted(missing)}")
      _check_row_types(self.name, {name: values[0] for name, values in self.columns.items()}, self.schema)
      return
    if not self.rows:
      raise ValueError(f"BuiltInDataset('{self.name}') needs rows=[{{field: value}}, ...].")
    for index, row in enumerate(self.rows):
      if not isinstance(row, dict):
        raise TypeError(
          f"BuiltInDataset('{self.name}') row {index} is {type(row).__name__}, not a "
          f"{{field: value}} dict."
        )
    _check_rows(self.name, self.rows, self.schema)

  @property
  def _source(self) -> Any:
    return self.columns if self.columns is not None else self.rows


def _check_rows(name: str, rows: list, schema: tuple) -> None:
  """Every field the Dataset declares, in every row, of the kind ``source()`` will read it as."""
  declared = {descriptor.name for descriptor in schema}
  for index, row in enumerate(rows):
    missing = declared.difference(row)
    if missing:
      raise ValueError(
        f"{name} row {index} carries no {sorted(missing)}, which {name} declares, so "
        f"source() would fail the same read. The row carries {sorted(row)}."
      )
  _check_row_types(name, rows[0], schema)


def _check_row_types(name: str, row: dict, schema: tuple) -> None:
  for descriptor in schema:
    # a categorical arrives either as its text or as its index, so both kinds are right
    if descriptor.dtype == "categorical":
      continue
    value = row[descriptor.name]
    if descriptor.dtype == "string" and value is not None and not isinstance(value, str):
      raise TypeError(
        f"{name} declares {descriptor.name!r} String() and the rows hold "
        f"{type(value).__name__} there. A column's type comes from its values, so source() "
        f"would read a number where it reads text."
      )
    if descriptor.dtype != "string" and isinstance(value, str):
      raise TypeError(
        f"{name} declares {descriptor.name!r} a number and the rows hold text there. "
        f"data.tensors() leaves string columns out, so source() would fail the lookup: give "
        f"the field a number, or declare it String()."
      )


def _check_columns(name: str, columns: dict) -> int:
  """Check column lengths and return the number of records."""
  if not columns:
    raise ValueError(f"{name}.from_columns() needs at least one column, as field=[value, ...].")
  counts = {}
  for field_name, values in columns.items():
    # a str is sized too, and would silently become one record per character
    try:
      if isinstance(values, (str, bytes, dict)):
        raise TypeError
      counts[field_name] = len(values)
    except TypeError:
      raise TypeError(
        f"{name}.from_columns({field_name}=...) takes one value per record -- a list, or a "
        f"tensor whose first dimension is the records -- and got {type(values).__name__}."
      ) from None
  if len(set(counts.values())) > 1:
    raise ValueError(
      f"{name}.from_columns() got columns of different lengths ({counts}), so the record "
      f"count is ambiguous. Every column carries one value per record."
    )
  count = next(iter(counts.values()))
  if count == 0:
    raise ValueError(f"{name}.from_columns() got {sorted(counts)} empty, so there are no records.")
  return count


@dataclass(frozen=True, kw_only=True)
class FederatedDatastore:
  """The agents and the data they hold: which population, how many, what they must have.

  ``assign_delta`` is the assignment separation: how many iterations an agent sits out after
  contributing, so ``1`` has it contribute to every other iteration.
  """

  server: str
  population: str = "/"
  cardinality: int = 1
  assign_delta: int = 0
  datasets: Optional[list[FederatedDataset]] = None
  version: Optional[str] = None
  cpu_count: Optional[int] = None
  memory_mb: Optional[int] = None
  disk_available_mb: Optional[int] = None
  gpu: Optional[bool] = None
  gpu_memory_mb: Optional[int] = None
  gpu_name: Optional[Union[str, list[str]]] = None
  gpu_device: Optional[str] = None
  sandbox_heap_mb: Optional[int] = None
  platform: Optional[Union[str, list[str]]] = None
  arch: Optional[Union[str, list[str]]] = None
  engine_version: Optional[list[str]] = None
  runtime_version: str = "*"

  def __post_init__(self) -> None:
    from ifed.remote import _spec
    from ifed.remote._client import resolve_server

    object.__setattr__(self, "server", resolve_server(self.server))
    if self.cardinality < 1:
      raise ValueError(f"cardinality must be at least 1, got {self.cardinality}.")
    if self.assign_delta < 0:
      raise ValueError(
        f"assign_delta is how many iterations an agent sits out after contributing, so it "
        f"cannot be negative; got {self.assign_delta}."
      )
    _spec.requirements(gpu=self.gpu, gpu_device=self.gpu_device)
    _spec.validate_datasets(self.datasets)


@dataclass(frozen=True, kw_only=True)
class LocalDatastore:
  """Data on this machine: one file, row list or column mapping per dataset per agent.

  Listing a dataset once per agent is what sets the agent count, so the same file or the same
  rows repeated twice makes two agents.
  """

  datasets: list[Union[ParquetDataset, BuiltInDataset]] = field(default_factory=list)

  def __post_init__(self) -> None:
    counts: dict[str, int] = {}
    for dataset in self.datasets:
      counts[dataset.name] = counts.get(dataset.name, 0) + 1
    if len(set(counts.values())) > 1:
      raise ValueError(
        f"LocalDatastore has a different number of files per dataset ({counts}), so the agent "
        f"count is ambiguous. List every dataset once per agent, repeating a shared file."
      )

  def agents(self) -> list[dict[str, Any]]:
    """One ``{dataset: source}`` per agent — a parquet path, rows or columns."""
    by_name: dict[str, list[Any]] = {}
    for dataset in self.datasets:
      by_name.setdefault(dataset.name, []).append(dataset._source)
    count = max((len(paths) for paths in by_name.values()), default=1)
    return [{name: paths[index] for name, paths in by_name.items()} for index in range(count)]


class LocalTask:
  """A plan run in this process. The loop runs on the first ``wait()`` or ``result()``."""

  task_id: str = "local"
  url: Optional[str] = None
  metrics_url: Optional[str] = None

  def __init__(
    self, *, plan: Plan, datastore: LocalDatastore, iterations: int, keep: bool = False,
    device: str = "auto", progress: ProgressMode = "auto",
  ) -> None:
    self._progress = progress_for(progress, title=plan.name)
    self._plan = plan
    self._datastore = datastore
    self._iterations = iterations
    self._device = device
    self._keep = keep
    self._work_dir: Optional[str] = None
    self._state: Any = None
    self._done = False
    self._finalizer: Optional[weakref.finalize] = None

  @property
  def work_dir(self) -> Optional[str]:
    """The scratch dir holding the compiled plan and the materialized datasets, once it exists."""
    return self._work_dir

  def wait(self) -> "LocalTask":
    """Run the plan, in this process."""
    self._execute()
    return self

  def result(self) -> Any:
    """The decoded server state after the last iteration."""
    self._execute()
    return self._state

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

  @show_progress
  def _execute(self):
    try:
      self._run()
    except BaseException as error:
      self._progress.update("Interrupted" if isinstance(error, KeyboardInterrupt) else "Failed", finished=True)
      raise

  def _run(self) -> None:
    with _LOCAL_EXECUTION:
      if self._done:
        return
      import tempfile

      from ifed.player import play_plan

      agents = _agent_data(self._datastore)
      if self._work_dir is None:
        self._work_dir = tempfile.mkdtemp(prefix="ifed-local-")
        self._finalizer = weakref.finalize(self, _cleanup, self._work_dir, self._keep)
      # This handle owns the scratch dir, so the player does not announce it.
      self._state = play_plan(
        self._plan,
        agents=agents,
        iterations=self._iterations,
        work_dir=self._work_dir,
        input_dir=self._plan.input_dir,
        announce=False,
        device=self._device,
        progress=self._progress,
      )
      self._done = True
      if self._keep:
        _LOG.info("Scratch kept at %s", self._work_dir)


class LocalSession:
  """A plan stepped in this process, one iteration per ``step()``."""

  task_id: str = "local"
  url: Optional[str] = None
  metrics_url: Optional[str] = None

  def __init__(self, *, plan: Plan, datastore: LocalDatastore, keep: bool = False,
               device: str = "auto", progress: ProgressMode = "auto") -> None:
    self._progress = progress_for(progress, title=plan.name)
    self._plan = plan
    self._datastore = datastore
    self._keep = keep
    self._device = device
    self._work_dir: Optional[str] = None
    self._run: Any = None
    self._steps = Steps()
    self._iteration = 0
    self._closed = False
    self._finalizer: Optional[weakref.finalize] = None

  @property
  def work_dir(self) -> Optional[str]:
    """The scratch dir holding the compiled plan and the materialized datasets, once it exists."""
    return self._work_dir

  @property
  def iteration(self) -> int:
    """The number of iterations run so far."""
    return self._iteration

  def step(self, state: Any = None) -> Future[Any]:
    """Start one iteration; None continues from the last successful state (initially init())."""
    return self._steps.start(lambda: self._execute_step(state))

  @show_progress(summarize=False)
  def _execute_step(self, state):
    try:
      result = self._step(state)
    except BaseException as error:
      self._progress.update("Iteration interrupted" if isinstance(error, KeyboardInterrupt) else "Iteration failed",
                            iteration=self._iteration, finished=True)
      raise
    self._progress.update("Iteration completed", iteration=self._iteration, finished=True)
    return result

  def _step(self, state: Any) -> Any:
    with _LOCAL_EXECUTION:
      run = self._start()
      previous = run.state()
      self._iteration += 1
      try:
        if state is not None:
          run.seed(state)
        return run.step()
      except BaseException:
        run.seed(previous)
        raise

  def result(self) -> Any:
    """Wait for the latest step, or return the initial state if no step has started."""
    latest = self._steps.latest
    return latest.result() if latest is not None else deepcopy(self._plan._initial)

  def cancel(self, force: bool = False) -> NoReturn:
    raise ValueError("local iterations cannot be cancelled while running; close() waits for the active step.")

  def close(self) -> None:
    """Wait for active work, then clean scratch files unless keep=True."""
    self._close()

  @show_progress
  def _close(self, *, abort=False) -> None:
    if self._closed:
      return
    latest = self._steps.close()
    if latest is not None:
      wait([latest])
      if not latest.cancelled() and latest.exception() is None:
        self._progress.update("Session interrupted" if abort else "Completed",
                              iteration=self._iteration, finished=True)
    if self._finalizer is not None:
      self._finalizer()
    self._run = None
    self._closed = True

  def __enter__(self) -> "LocalSession":
    return self

  def __exit__(self, exc_type, exc, traceback) -> None:
    self._close(abort=exc_type is not None)

  def __repr__(self) -> str:
    return f"LocalSession(plan={self._plan.name!r}, iteration={self.iteration})"

  def _start(self):
    if self._run is not None:
      return self._run
    import tempfile

    from ifed.player import run_plan

    agents = _agent_data(self._datastore)
    self._work_dir = tempfile.mkdtemp(prefix="ifed-local-")
    self._finalizer = weakref.finalize(self, _cleanup, self._work_dir, self._keep)
    if self._keep:
      _LOG.info("Scratch kept at %s", self._work_dir)
    try:
      self._run = run_plan(
        self._plan,
        agents=agents,
        work_dir=self._work_dir,
        input_dir=self._plan.input_dir,
        device=self._device,
        progress=self._progress,
      )
    except BaseException:
      self._finalizer()
      raise
    return self._run


def _agent_data(datastore: LocalDatastore) -> list[dict]:
  """What every agent holds -- a parquet path or the rows themselves -- files checked up front."""
  for dataset in datastore.datasets:
    if isinstance(dataset, ParquetDataset) and not os.path.isfile(dataset.path):
      raise FileNotFoundError(
        f"dataset '{dataset.name}' has no parquet at '{dataset.path}' (cwd {os.getcwd()})"
      )
  return [
    {name: _absolute(src) for name, src in agent.items()}
    for agent in datastore.agents()
  ]


def _absolute(src: Any) -> Any:
  """A parquet source with its path resolved; rows are left alone."""
  if isinstance(src, _ParquetSource):
    return _ParquetSource(os.path.abspath(src.path), src.transform)
  return os.path.abspath(src) if isinstance(src, str) else src


def _cleanup(work_dir: str, keep: bool) -> None:
  if not keep:
    shutil.rmtree(work_dir, ignore_errors=True)


def submit(
  plan: Plan,
  datastore: Union[FederatedDatastore, LocalDatastore],
  *,
  attach_to: Optional[str] = None,
  iterations: int = 1,
  metrics: Optional[str] = None,
  metrics_project: Optional[str] = None,
  keep: bool = False,
  cancel_on_exit: bool = True,
  device: str = "auto",
  progress: ProgressMode = "auto",
) -> Union["Task", LocalTask]:
  """Run ``plan`` over ``datastore`` for ``iterations`` iterations, and return a handle.

  ``iterations`` defaults to one for every plan. Pass a larger count to run more, or use
  ``session()`` to step through iterations yourself.

  ``metrics`` names a metrics backend for the driver to report to. Who contributes and how
  often is the datastore's own business: see ``FederatedDatastore``.

  ``attach_to`` reopens an existing task using the local plan to decode its state.
  Creation settings apply only to new tasks; attachment uses the datastore's server.

  ``device`` selects local execution: auto (default), cpu, mps, or cuda.
  ``progress`` is "auto" (notebook/terminal display), True (also plain stderr in scripts), or False.

  ``cancel_on_exit`` cancels unfinished remote work when the handle is closed or its
  context exits (default True). False leaves remote work running; ``cancel()`` still
  cancels explicitly. Local execution is unaffected. ``keep`` controls scratch files.
  """
  _check_plan(plan, "submit")
  _check_attach_to(attach_to, datastore)
  if attach_to is None:
    _check_datasets(plan, datastore, "submit")
  if not isinstance(cancel_on_exit, bool):
    raise TypeError(f"cancel_on_exit must be True or False; got {cancel_on_exit!r}.")
  if attach_to is None and iterations < 1:
    raise ValueError(
      f"iterations must be at least 1, got {iterations}. To run the iterations yourself, "
      "open a session with ifed.session(plan, datastore) and call step()."
    )
  if isinstance(datastore, LocalDatastore):
    _reject_driver_settings(metrics, metrics_project)
    return LocalTask(plan=plan, datastore=datastore, iterations=iterations, keep=keep, device=device, progress=progress)
  if isinstance(datastore, FederatedDatastore):
    if attach_to is None and device != "auto":
      raise ValueError("device= selects local execution only; use FederatedDatastore(gpu=...) for remote runs.")
    from ifed.remote import _client

    return _client.submit_to_driver(
      plan,
      datastore,
      iterations=iterations if attach_to is None else 1,
      attach_to=attach_to,
      metrics=metrics,
      metrics_project=metrics_project,
      keep=keep,
      cancel_on_exit=cancel_on_exit,
      progress=progress,
    )
  raise TypeError(
    f"submit() takes a FederatedDatastore or a LocalDatastore, got {type(datastore).__name__}."
  )


def session(
  plan: Plan,
  datastore: Union[FederatedDatastore, LocalDatastore],
  *,
  attach_to: Optional[str] = None,
  metrics: Optional[str] = None,
  metrics_project: Optional[str] = None,
  keep: bool = False,
  cancel_on_exit: bool = True,
  device: str = "auto",
  progress: ProgressMode = "auto",
) -> Union["Session", LocalSession]:
  """Open ``plan`` over ``datastore`` with no iteration count: ``step()`` runs one iteration.

  Each step returns a ``concurrent.futures.Future`` holding its result or failure. Only one
  step can run at a time. The next step continues from the last successful state, or from
  a state passed as ``step(state)``. ``step().result(timeout=...)`` limits the wait without
  cancelling the iteration. A remote session is a client-driven task
  (``iterationCount = 0``) and runs until ``close()`` ends it.

  Normal close finishes an idle remote session after a successful last step. Exceptional
  context exit, active work, or an unsuccessful latest step cancels the task instead.

  ``cancel_on_exit=False`` leaves remote work running after close; local close waits for work.

  ``attach_to`` reopens an existing task using the local plan to decode its state.
  Creation settings apply only to new tasks; attachment uses the datastore's server.

  ``device`` selects local execution: auto (default), cpu, mps, or cuda.
  ``progress`` is "auto" (notebook/terminal display), True (also plain stderr in scripts), or False.
  """
  _check_plan(plan, "session")
  _check_attach_to(attach_to, datastore)
  if attach_to is None:
    _check_datasets(plan, datastore, "session")
  if not isinstance(cancel_on_exit, bool):
    raise TypeError(f"cancel_on_exit must be True or False; got {cancel_on_exit!r}.")
  if isinstance(datastore, LocalDatastore):
    _reject_driver_settings(metrics, metrics_project)
    return LocalSession(plan=plan, datastore=datastore, keep=keep, device=device, progress=progress)
  if isinstance(datastore, FederatedDatastore):
    if attach_to is None and device != "auto":
      raise ValueError("device= selects local execution only; use FederatedDatastore(gpu=...) for remote runs.")
    from ifed.remote import _client

    return _client.submit_to_driver(
      plan,
      datastore,
      iterations=0,
      attach_to=attach_to,
      metrics=metrics,
      metrics_project=metrics_project,
      keep=keep,
      cancel_on_exit=cancel_on_exit,
      progress=progress,
    )
  raise TypeError(
    f"session() takes a FederatedDatastore or a LocalDatastore, got {type(datastore).__name__}."
  )


def _check_attach_to(task_id: Optional[str], datastore) -> None:
  if task_id is None:
    return
  if not isinstance(task_id, str) or not task_id.strip():
    raise ValueError("attach_to must be a nonempty task ID")
  if not isinstance(datastore, FederatedDatastore):
    raise ValueError("attach_to requires a FederatedDatastore")


def _check_datasets(plan: Plan, datastore, caller: str) -> None:
  """Validate the datastore against a builder plan's declared datasets before compilation."""
  if getattr(plan.model, "_ifed_generator", False):
    if isinstance(datastore, (LocalDatastore, FederatedDatastore)) and datastore.datasets:
      raise ValueError(
        f"{caller}() for a generator takes no datasets; it generates its own rows. "
        f"Pass {type(datastore).__name__} with datasets=[]."
      )
    return
  datasets = getattr(plan.model, "_ifed_datasets", ())
  if not datasets:
    return
  declared = [dataset.__name__ for dataset in datasets]
  if isinstance(datastore, LocalDatastore):
    held = {dataset.name for dataset in datastore.datasets}
    if held != set(declared):
      raise ValueError(
        f"{caller}() got a datastore holding {sorted(held)} and this plan's source() reads "
        f"{declared}. List every dataset the plan reads, once per agent, as "
        f"{declared[0]}.from_parquet(path) or {declared[0]}.from_rows(rows)."
      )
  elif isinstance(datastore, FederatedDatastore):
    from ifed.remote import _spec

    _spec.validate_dataset_names(datastore.datasets, declared)


def _check_plan(plan: Plan, caller: str) -> None:
  if not isinstance(plan, Plan):
    raise TypeError(
      f"{caller}() takes a Plan first, got {type(plan).__name__}. "
      "Build one with Plan(model=..., init=..., prepare=..., aggregate=..., finalize=...)."
    )


def _reject_driver_settings(metrics, metrics_project) -> None:
  for name, value in (("metrics", metrics), ("metrics_project", metrics_project)):
    if value is not None:
      raise ValueError(
        f"{name}= is a driver setting and a LocalDatastore has no driver; drop it or "
        f"use a FederatedDatastore."
      )
