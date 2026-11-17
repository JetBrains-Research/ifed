"""IFED local player — compiles a plan and runs the full federated pipeline."""

import json
import logging
import os
import tempfile
from contextlib import nullcontext
from typing import Any, Union

import numpy as np
import torch
from safetensors.torch import save_file

from ifed_server_abi import CALLBACKS_NAME, ServerAbi

from ifed._progress import ProgressMode, progress_for
from ifed._wire import CODEC_NAME
from ifed.phases import load_state, save_agent_state, server_state_cls
from ifed.agent import train as agent_train, detect_device

# what an agent holds: one dict per agent, or just how many agents hold nothing
Agents = Union[int, list[dict[str, Any]], None]
_LOG = logging.getLogger(__name__)


_SCHEMA_DTYPE_MAP = {
  "uint8": torch.uint8,
  "float16": torch.float16, "float32": torch.float32, "float64": torch.float64,
  "int8": torch.int8, "int16": torch.int16, "int32": torch.int32, "int64": torch.int64,
  "bool": torch.bool, "categorical": torch.int64,
}


class _DatasetMeta:
  def __init__(self, categoricals: set[str], dtypes: dict[str, torch.dtype],
               shapes: dict[str, tuple], strings: set[str]):
    self.categoricals = categoricals
    self.dtypes = dtypes
    self.shapes = shapes
    self.strings = strings


def _read_dataset_meta(config_json_path: str) -> dict[str, _DatasetMeta]:
  if not os.path.exists(config_json_path):
    return {}
  with open(config_json_path) as f:
    cfg = json.load(f)
  result: dict[str, _DatasetMeta] = {}
  for ds_name, ds_info in cfg.get("datasets", {}).items():
    fields = ds_info.get("fields", [])
    cats = {f["name"] for f in fields if f.get("type") == "categorical"}
    dtypes = {}
    for f in fields:
      dt = _SCHEMA_DTYPE_MAP.get(f.get("type", ""))
      if dt is not None:
        dtypes[f["name"]] = dt
    result[ds_name] = _DatasetMeta(
      categoricals=cats, dtypes=dtypes,
      shapes={f["name"]: tuple(f.get("shape", ())) for f in fields},
      strings={f["name"] for f in fields if f.get("type") == "string"},
    )
  return result


def _meta_from_schema(dataset_class: Any) -> _DatasetMeta:
  """The meta _read_dataset_meta builds, off a declared Dataset class instead of a config."""
  fields = getattr(dataset_class, "schema", []) or []
  dtypes = {}
  for field in fields:
    dtype = _SCHEMA_DTYPE_MAP.get(field.dtype)
    if dtype is not None:
      dtypes[field.name] = dtype
  cats = {f.name for f in fields if f.dtype == "categorical"}
  return _DatasetMeta(
    categoricals=cats, dtypes=dtypes,
    shapes={f.name: tuple(f.shape) for f in fields},
    strings={f.name for f in fields if f.dtype == "string"},
  )


def _encode_string_column(values: list[str]) -> tuple[torch.Tensor, torch.Tensor]:
  encoded = [v.encode("utf-8") for v in values]
  offsets = [0]
  for b in encoded:
    offsets.append(offsets[-1] + len(b))
  flat = b"".join(encoded)
  offsets_t = torch.tensor(offsets, dtype=torch.int64)
  data_t = torch.frombuffer(bytearray(flat), dtype=torch.uint8).clone() if flat else torch.empty(0, dtype=torch.uint8)
  return offsets_t, data_t


def _apply_transform(ds_name: str, table, transform):
  """The dataset's transform, over the table just read off disk."""
  import pyarrow as pa

  result = transform(table)
  if isinstance(result, pa.Table):
    return result
  if result is None:
    raise TypeError(
      f"dataset '{ds_name}': transform= returned None; return the table to train on."
    )
  try:  # a pandas DataFrame is the other shape a transform naturally returns
    return pa.Table.from_pandas(result, preserve_index=False)
  except (TypeError, AttributeError, ImportError) as error:
    raise TypeError(
      f"dataset '{ds_name}': transform= returned {type(result).__name__}, not a pyarrow.Table "
      f"or a pandas DataFrame."
    ) from error


def _read_table(ds_name: str, parquet_path: str, transform):
  import pyarrow.parquet as pq
  table = pq.ParquetFile(parquet_path).read()
  if transform is not None:
    table = _apply_transform(ds_name, table, transform)
  return table


_INT_MAP = {'uint8': torch.uint8, 'uint16': torch.int32, 'uint32': torch.int64, 'int8': torch.int8, 'int16': torch.int16, 'int32': torch.int32, 'int64': torch.int64}
_FLOAT_MAP = {'float': torch.float32, 'float16': torch.float16, 'halffloat': torch.float16,
              'double': torch.float64, 'float32': torch.float32, 'float64': torch.float64}

# the field descriptor that declares a column at the width the file already carries
_DECLARE = {
  torch.float16: "Float(bits=16)", torch.float32: "Float()", torch.float64: "Float(bits=64)",
  torch.uint8: "Integer(bits=8, signed=False)",
  torch.int8: "Integer(bits=8)", torch.int16: "Integer(bits=16)",
  torch.int32: "Integer(bits=32)", torch.int64: "Integer()",
}


def _column_tensor(col, dtype: torch.dtype, fill):
  """One column as one tensor of ``dtype``, read off arrow's own buffer when the column is flat
  and holds no nulls -- the per-row path costs some 50x more. ``fill`` types a null."""
  import pyarrow as pa

  if col.null_count == 0 and pa.types.is_primitive(col.type):
    # arrow hands out a read-only view and torch refuses to wrap one
    return torch.from_numpy(col.to_numpy().copy()).to(dtype)
  return torch.tensor([fill(v) for v in col.to_pylist()], dtype=dtype)


def _check_dtype(ds_name: str, col_name: str, col_type, schema_dt, file_dt) -> None:
  """The width the plan declares against the width the file carries. Nothing here casts: the
  schema is what an agent's reader types its tensors by, so a mismatch is settled once, in the
  plan or in the file, and reads the same everywhere."""
  if schema_dt is None or schema_dt == file_dt:
    return
  alias = str(schema_dt).removeprefix("torch.")
  raise ValueError(
    f"dataset '{ds_name}' column '{col_name}': the plan declares {schema_dt} and the file "
    f"carries {col_type} -- pandas and pyarrow both write a float column as double by "
    f"default. Declare the field at the file's own width, "
    f"{_DECLARE.get(file_dt, str(file_dt))}, or cast the column: "
    f"ParquetDataset('{ds_name}', path=..., transform=lambda t: t.set_column("
    f"t.schema.get_field_index('{col_name}'), '{col_name}', "
    f"t.column('{col_name}').cast('{alias}'))) rewrites the table before it is read."
  )


def _parquet_tensors(ds_name: str, table, schema_dtypes: dict[str, torch.dtype]):
  """One tensor per parquet column, plus the columns that hold text and the ones that hold nulls."""
  tensors = {}
  string_col_names = []
  null_col_names = []
  for col_name in table.column_names:
    col = table.column(col_name)
    if col.null_count > 0:
      tensors[f"{col_name}.__null__"] = _column_tensor(col.is_null(), torch.bool, bool)
      null_col_names.append(col_name)
    if col.type in ('string', 'large_string', 'utf8', 'large_utf8') or (hasattr(col.type, 'value_type') and str(col.type.value_type) in ('string', 'utf8')):
      values = [str(v) if v is not None else "" for v in col.to_pylist()]
      tensors[f"{col_name}.__offsets__"], tensors[f"{col_name}.__data__"] = _encode_string_column(values)
      string_col_names.append(col_name)
    elif str(col.type) == 'bool':
      tensors[col_name] = _column_tensor(col, torch.bool, lambda v: bool(v) if v is not None else False)
    elif 'int' in str(col.type):
      if str(col.type) == "uint64":
        raise TypeError(f"dataset '{ds_name}' column '{col_name}': uint64 is unsupported")
      dtype = _INT_MAP.get(str(col.type), torch.int64)
      _check_dtype(ds_name, col_name, col.type, schema_dtypes.get(col_name), dtype)
      tensors[col_name] = _column_tensor(col, dtype, lambda v: int(v) if v is not None else 0)
    else:
      dtype = _FLOAT_MAP.get(str(col.type), torch.float32)
      _check_dtype(ds_name, col_name, col.type, schema_dtypes.get(col_name), dtype)
      tensors[col_name] = _column_tensor(col, dtype, lambda v: float(v) if v is not None else float('nan'))
  return tensors, string_col_names, null_col_names


def _dataset_metadata(
  tensors: dict[str, torch.Tensor], string_col_names: list[str], null_col_names: list[str],
  meta: _DatasetMeta | None,
) -> dict[str, str]:
  """The metadata a dataset file carries, which is what a reader splits its columns by."""
  metadata = {}
  if string_col_names:
    metadata["string_columns"] = ",".join(string_col_names)
  if null_col_names:
    metadata["null_columns"] = ",".join(null_col_names)
  cat_present = sorted(c for c in (meta.categoricals if meta else set()) if c in tensors)
  if cat_present:
    metadata["categorical_columns"] = ",".join(cat_present)
  return metadata


def _materialize_parquet(
  ds_name: str, parquet_path: str, out_dir: str, meta: _DatasetMeta | None = None, transform=None
):
  table = _read_table(ds_name, parquet_path, transform)
  tensors, string_col_names, null_col_names = _parquet_tensors(
    ds_name, table, meta.dtypes if meta else {},
  )
  metadata = _dataset_metadata(tensors, string_col_names, null_col_names, meta)
  os.makedirs(out_dir, exist_ok=True)
  save_file(tensors, os.path.join(out_dir, f"{ds_name}.safetensors"), metadata=metadata)


def _numpy_tensor(value: torch.Tensor):
  value = value.detach().cpu()
  if value.dtype == torch.bfloat16:
    value = value.float()
  return value.numpy()


def _numeric_column(values, dtype: torch.dtype, shape: tuple, field: str):
  if isinstance(values, torch.Tensor):
    normalized = _numpy_tensor(values)
  elif isinstance(values, np.ndarray):
    normalized = values
  else:
    normalized = [_numpy_tensor(value) if isinstance(value, torch.Tensor) else value
                  for value in values]
  try:
    column = np.asarray(normalized)
  except (TypeError, ValueError) as error:
    raise ValueError(f"{field}: expected shape {shape} per row: {error}") from None
  expected = (len(values), *shape)
  if column.shape != expected:
    raise ValueError(f"{field}: expected column shape {expected}, got {column.shape}")
  kinds = "fiu" if dtype.is_floating_point else "b" if dtype == torch.bool else "iu"
  if not dtype.is_floating_point and dtype != torch.bool and column.size:
    limits = torch.iinfo(dtype)
    integers = column.dtype.kind in "iu" or (
      column.dtype.kind == "O" and all(isinstance(value, int) for value in column.flat))
    if integers and (int(column.min()) < limits.min or int(column.max()) > limits.max):
      raise ValueError(f"{field}: value outside {dtype} range [{limits.min}, {limits.max}]")
  if column.size and column.dtype.kind not in kinds:
    raise TypeError(f"{field}: expected {dtype} values, got {column.dtype}")
  tensor = torch.tensor(np.ascontiguousarray(column), dtype=dtype)
  if dtype.is_floating_point and np.any(np.isfinite(column) & ~np.isfinite(tensor.numpy())):
    raise ValueError(f"{field}: finite value overflows {dtype}")
  return tensor


def _in_memory_tensors(ds_name: str, source: list[dict] | dict, meta: _DatasetMeta | None):
  """Materialize rows or columns using the same schema checks."""
  if isinstance(source, dict):
    from ifed.task import _check_columns

    count = _check_columns(ds_name, source)
    missing = set(meta.shapes).difference(source) if meta else set()
    if missing:
      raise ValueError(f"dataset '{ds_name}': missing columns {sorted(missing)}")
    return _column_tensors(ds_name, source, count, meta)
  columns: dict[str, list] = {}
  declared = set(meta.shapes) if meta else set()
  for index, row in enumerate(source):
    missing = declared.difference(row)
    if missing:
      raise ValueError(f"dataset '{ds_name}' row {index}: missing fields {sorted(missing)}")
    for k, v in row.items():
      columns.setdefault(k, []).append(v)
  return _column_tensors(ds_name, columns, len(source), meta)


def _column_tensors(ds_name: str, columns: dict, count: int, meta: _DatasetMeta | None):
  tensors = {}
  string_col_names = []
  null_col_names = []
  for name, values in columns.items():
    field = f"dataset '{ds_name}' column '{name}'"
    if len(values) != count:
      raise ValueError(f"{field}: must be present in every row")
    dtype = meta.dtypes.get(name) if meta else None
    first = values[0]
    if first is None:
      first = next((value for value in values if value is not None), None)
    is_text = isinstance(first, str) and (dtype is None or name in meta.categoricals)
    if is_text or (meta and name in meta.strings):
      if meta and meta.shapes.get(name, ()):
        raise ValueError(f"{field}: text requires scalar shape, got {meta.shapes[name]}")
      for index, value in enumerate(values):
        if value is not None and not isinstance(value, str):
          raise TypeError(f"{field} row {index}: expected string, got {type(value).__name__}")
      missing = [value is None for value in values]
      if any(missing):
        tensors[f"{name}.__null__"] = torch.tensor(missing, dtype=torch.bool)
        null_col_names.append(name)
      tensors[f"{name}.__offsets__"], tensors[f"{name}.__data__"] = _encode_string_column(
        [value if value is not None else "" for value in values])
      string_col_names.append(name)
    elif dtype is not None:
      tensors[name] = _numeric_column(values, dtype, meta.shapes[name], field)
    elif isinstance(values, torch.Tensor):
      tensors[name] = values.detach().cpu().clone().contiguous()
    elif isinstance(values[0], torch.Tensor):
      tensors[name] = torch.stack(values)
    elif isinstance(values[0], bool):
      tensors[name] = torch.tensor(values, dtype=torch.bool)
    elif isinstance(values[0], int):
      tensors[name] = torch.tensor(values, dtype=torch.int64)
    else:
      column = torch.tensor(np.ascontiguousarray(values) if isinstance(values, np.ndarray) else values)
      tensors[name] = column.float() if column.is_floating_point() else column
  return tensors, string_col_names, null_col_names


def _materialize_agent(agent_data: dict[str, list | dict], out_dir: str, meta_map: dict[str, _DatasetMeta] | None = None):
  os.makedirs(out_dir, exist_ok=True)
  for ds_name, source in agent_data.items():
    if not source:
      continue
    meta = (meta_map or {}).get(ds_name)
    tensors, string_col_names, null_col_names = _in_memory_tensors(ds_name, source, meta)
    metadata = _dataset_metadata(tensors, string_col_names, null_col_names, meta)
    save_file(tensors, os.path.join(out_dir, f"{ds_name}.safetensors"), metadata=metadata)


# the keys a dataset file carries next to a column, which a reader splits back out
OFFSETS, DATA, NULL = ".__offsets__", ".__data__", ".__null__"


def dataset_columns(
  ds_name: str, source: Any, dataset_class: Any,
) -> tuple[dict[str, torch.Tensor], dict[str, str]]:
  """The columns and metadata a materialized dataset file holds, built in memory not saved."""
  meta = _meta_from_schema(dataset_class)
  if _is_parquet(source):
    table = _read_table(ds_name, os.fspath(source), getattr(source, "transform", None))
    tensors, string_col_names, null_col_names = _parquet_tensors(ds_name, table, meta.dtypes)
  else:
    tensors, string_col_names, null_col_names = _in_memory_tensors(ds_name, source, meta)
  return tensors, _dataset_metadata(tensors, string_col_names, null_col_names, meta)


def _project_dir() -> str:
  """The task directory of the script being run: its nearest ancestor holding a
  pyproject.toml. Read from __main__ rather than the call stack, so it does not matter how
  far inside the player the question is asked."""
  import sys

  main = getattr(sys.modules.get("__main__"), "__file__", None)
  if not main:
    raise RuntimeError(
      "play() cannot tell which task to run: there is no __main__ script to locate it "
      "from. Call play('<task-dir>') with the directory instead."
    )
  directory = os.path.dirname(os.path.abspath(main))
  while True:
    if os.path.isfile(os.path.join(directory, "pyproject.toml")):
      return directory
    parent = os.path.dirname(directory)
    if parent == directory:
      raise RuntimeError(
        f"play() found no pyproject.toml at or above '{os.path.dirname(main)}', so it "
        f"cannot tell where the task is. Call play('<task-dir>') with the directory."
      )
    directory = parent


def _compile(task_dir: str, work_dir: str, input_dir: str | None = None):
  from ifed.compiler import Compiler, load

  # A task is submitted as a directory, so play one as a directory too: loading a single
  # file would pick up siblings only by import side effect, in a different order.
  plan_path = os.path.realpath(task_dir)
  if os.path.isfile(plan_path):
    plan_path = os.path.dirname(plan_path)
  output_dir = os.path.join(work_dir, "build")
  _LOG.debug("Compiling %s", plan_path)
  plan = load(plan_path)
  result = Compiler(
    output_dir=output_dir, input_dir=input_dir or plan.plan_dir,
  ).compile(model=plan.model, init=plan.init, **plan.callbacks)
  _LOG.debug("Compiled model: %s; config: %s; initial state: %s",
             result.model_pt, result.config_json, result.init_state)
  return (
    result.model_pt, result.config_json, result.server_dir, result.init_state,
  )


def _local_progress(progress, phase, iteration, total, agents, received=0):
  percentage = None
  if total:
    units = 3 + agents
    completed = {"Prepare": 0, "Federate": 1 + received,
                 "Aggregate": 1 + agents, "Finalize": 2 + agents}[phase]
    percentage = (1 + (iteration - 1) * units + completed) * 100 // (1 + total * units)
  progress.update(phase, iteration=iteration, total=total, received=received,
                  expected=agents, percentage=percentage)


def _run_agents(model_pt, config_json, agent_state_path, agent_dirs, work_dir, device,
                progress, iteration, total, allow_cpu_fallback=False):
  agent_result_paths = []
  warning_reports = []
  from ifed._warnings import warning_counts
  for a, ds_dir in enumerate(agent_dirs):
    _local_progress(progress, "Federate", iteration, total, len(agent_dirs), a)
    result_path = os.path.join(work_dir, f"agent_result_{a}.pt")
    execution_warnings = agent_train(
      model_path=model_pt,
      config_path=config_json,
      input_state_path=agent_state_path,
      dataset_dir=ds_dir,
      output_state_path=result_path,
      device=device,
      allow_cpu_fallback=allow_cpu_fallback,
    )
    warning_reports.extend({"warning": warning, "count": 1} for warning in execution_warnings or [])
    progress.update("Federate", warnings=warning_counts(warning_reports))
    agent_result_paths.append(result_path)
    _local_progress(progress, "Federate", iteration, total, len(agent_dirs), a + 1)
  return agent_result_paths


def _resolve_device(device: str) -> str:
  if not isinstance(device, str) or device not in ("auto", "cpu", "mps", "cuda"):
    raise ValueError(f"device={device!r}: choose 'auto', 'cpu', 'mps', or 'cuda'.")
  if device == "cpu":
    return device
  available = detect_device()
  if device == "auto":
    return available
  if device != available:
    raise ValueError(
      f"device={device!r} is unavailable in the local runtime (detected {available!r}). "
      "Choose device='auto' or device='cpu'."
    )
  return device


def play_agent(task_dir: str, agent_state, dataset: tuple[str, list], *, device: str = "auto",
               progress: ProgressMode = "auto"):
  progress = progress_for(progress, title="Local agent")
  with tempfile.TemporaryDirectory(prefix="ifed-play-agent-") as work_dir, progress.operation():
    try:
      progress.update("Compiling")
      allow_cpu_fallback = device == "auto"
      device = _resolve_device(device)
      plan_path = os.path.abspath(task_dir)

      model_pt, config_json, server_dir, _ = _compile(plan_path, work_dir)
      if not allow_cpu_fallback:
        from ifed.compiler.device_compatibility import validate_local
        validate_local(config_json, device)

      # the codec types the write from its own schema, so the caller's class identity is irrelevant
      agent_state_cls = type(agent_state)
      agent_state_path = os.path.join(work_dir, "agent_state.pt")
      save_agent_state(agent_state, agent_state_path, os.path.join(server_dir, CODEC_NAME))

      meta_map = _read_dataset_meta(config_json)
      ds_name, records = dataset
      ds_dir = os.path.join(work_dir, "datasets")
      _materialize_agent({ds_name: records}, ds_dir, meta_map=meta_map)

      result_path = os.path.join(work_dir, "agent_result.pt")
      progress.update("Federate")
      execution_warnings = agent_train(
        model_path=model_pt,
        config_path=config_json,
        input_state_path=agent_state_path,
        dataset_dir=ds_dir,
        output_state_path=result_path,
        device=device,
        allow_cpu_fallback=allow_cpu_fallback,
      )

      from ifed._warnings import warning_counts
      progress.update("Federate", warnings=warning_counts([
        {"warning": warning, "count": 1} for warning in execution_warnings or []]))
      result = load_state(result_path, type(agent_state))
      if (type(result) is not agent_state_cls
          and isinstance(agent_state_cls, type)
          and issubclass(agent_state_cls, tuple)
          and getattr(type(result), "_fields", None) == getattr(agent_state_cls, "_fields", None)):
        result = agent_state_cls(*result)
      progress.update("Completed", finished=True)
      return result
    except BaseException as error:
      progress.update("Interrupted" if isinstance(error, KeyboardInterrupt) else "Failed", finished=True)
      raise


def play(task_dir: str | None = None, agents: Agents = None, iterations: int = 1,
         work_dir: str | None = None, input_dir: str | None = None,
         *, device: str = "auto", progress: ProgressMode = "auto") -> Any:
  """Rehearses how a plan is really executed, discovery over the task directory included.

  With no argument the task directory is found from the script being run, so a plan says
  `play()` rather than restating where it lives. Pass one to override.
  Temporary artifacts are removed on exit; pass `work_dir` to keep them.
  """
  plan_path = os.path.abspath(task_dir) if task_dir is not None else _project_dir()
  return _play(
    lambda work: _compile(plan_path, work, input_dir=input_dir),
    agents=agents, iterations=iterations, work_dir=work_dir, device=device, progress=progress,
  )


def play_plan(plan: Any, agents: Agents = None, iterations: int = 1,
              work_dir: str | None = None, input_dir: str | None = None,
              announce: bool = True, *, device: str = "auto", progress: ProgressMode = "auto") -> Any:
  """play() for a plan held as live objects — notebook cells, a script — with no task directory.

  `plan` is anything carrying `model`, `init`, `prepare`, `aggregate` and `finalize`.
  Temporary artifacts are removed on exit; pass `work_dir` to keep them.
  `announce` logs where a caller-owned `work_dir` left its artifacts.
  """
  return _play(
    lambda work: _compile_plan(plan, work, input_dir=input_dir),
    agents=agents, iterations=iterations, work_dir=work_dir,
    announce=announce, device=device, progress=progress,
  )


def _state_of(plan, input_dir: str | None):
  """The state a ``Plan`` ran ``init()`` for, so this run starts where the caller was told.

  A duck-typed plan has none, and a run reading from somewhere else than the plan does is not
  the run that state was computed for: both leave the callback to the compiler.
  """
  if getattr(plan, "input_dir", input_dir) != input_dir:
    return None
  return getattr(plan, "_initial", None)


def _compile_plan(plan, work_dir: str, input_dir: str | None):
  from ifed.compiler import Compiler

  # Live objects have no plan directory, so relative paths resolve against input_dir, or
  # where the caller stands.
  result = Compiler(
    output_dir=os.path.join(work_dir, "build"),
    input_dir=input_dir,
  ).compile(
    model=plan.model, init=plan.init, init_state=_state_of(plan, input_dir),
    prepare=plan.prepare, aggregate=plan.aggregate, finalize=plan.finalize,
  )
  _LOG.debug("Compiled model: %s; config: %s; initial state: %s",
             result.model_pt, result.config_json, result.init_state)
  return (
    result.model_pt, result.config_json, result.server_dir, result.init_state,
  )


_AGENTS_SHAPE = (
  "agents= takes how many agents run with no data of their own (agents=2), or what each one "
  "holds, one dict per agent: {'Iris': rows} for rows written here, {'Iris': 'iris.parquet'} "
  "for a file"
)


def _agent_specs(agents: Agents) -> list[dict]:
  """What every agent holds, one dict per agent -- the only place agents= is read."""
  if agents is None:
    return [{}]
  if isinstance(agents, int) and not isinstance(agents, bool):
    return [{} for _ in range(agents)]
  if not isinstance(agents, list):
    raise TypeError(f"{_AGENTS_SHAPE}; got {agents!r}")
  for index, held in enumerate(agents):
    if not isinstance(held, dict):
      raise TypeError(f"{_AGENTS_SHAPE}; agents[{index}] is {held!r}")
  return list(agents)


def _is_parquet(source) -> bool:
  return isinstance(source, (str, os.PathLike))


class Run:
  """A compiled plan with its agents materialized, stepped one iteration at a time."""

  def __init__(self, compile_fn, *, agents: Agents = None, work_dir: str, device: str = "auto",
               progress: ProgressMode = "auto", iterations=None):
    import shutil

    self._progress = progress_for(progress, title="Local task")
    self._iterations = iterations
    held_by = _agent_specs(agents)
    self._allow_cpu_fallback = device == "auto"
    self.device = _resolve_device(device)
    os.makedirs(work_dir, exist_ok=True)
    self.work_dir = work_dir
    self.iteration = 0
    self._progress.update("Compiling")
    model_pt, config_json, server_dir, init_state = compile_fn(work_dir)
    if not self._allow_cpu_fallback:
      from ifed.compiler.device_compatibility import validate_local
      validate_local(config_json, self.device)
    self._progress.update("Preparing datasets")
    self._model_pt = model_pt
    self._config_json = config_json
    meta_map = _read_dataset_meta(config_json)

    self._agent_dirs: list[str] = []
    for index, held in enumerate(held_by):
      agent_dir = os.path.join(work_dir, "datasets", str(index))
      for ds_name, source in held.items():
        if _is_parquet(source):
          _materialize_parquet(
            ds_name, os.fspath(source), agent_dir, meta=meta_map.get(ds_name),
            transform=getattr(source, "transform", None),
          )
      rows = {name: src for name, src in held.items() if not _is_parquet(src)}
      _materialize_agent(rows, agent_dir, meta_map=meta_map)
      self._agent_dirs.append(agent_dir)

    self._server_state_path = os.path.join(work_dir, "server_state.pt")
    self._inter_state_path = os.path.join(work_dir, "inter_state.pt")
    self._aggr_state_path = os.path.join(work_dir, "aggr_state.pt")
    shutil.copy2(init_state, self._server_state_path)
    self._progress.update("Initialized")
    self._abi = ServerAbi(os.path.join(server_dir, CALLBACKS_NAME))

  @property
  def agents(self) -> int:
    return len(self._agent_dirs)

  def seed(self, state) -> None:
    """Continue from a state built here rather than from the last iteration's."""
    from ifed.compiler.codec import save_state

    save_state(state, self._server_state_path)

  def step(self) -> Any:
    """Run one iteration and return the server state it produced."""
    agent_state_path = os.path.join(self.work_dir, "agent_state.pt")
    _local_progress(self._progress, "Prepare", self.iteration + 1, self._iterations, self.agents)
    self._abi.prepare(self._server_state_path, agent_state_path, self._inter_state_path)

    agent_result_paths = _run_agents(
      self._model_pt, self._config_json, agent_state_path, self._agent_dirs, self.work_dir,
      self.device, self._progress, self.iteration + 1, self._iterations, self._allow_cpu_fallback,
    )

    _local_progress(self._progress, "Aggregate", self.iteration + 1, self._iterations, self.agents, self.agents)
    self._abi.aggregate(agent_result_paths, self._aggr_state_path)

    _local_progress(self._progress, "Finalize", self.iteration + 1, self._iterations, self.agents, self.agents)
    self._abi.finalize(self._aggr_state_path, self._inter_state_path, self._server_state_path)
    self.iteration += 1
    return self.state()

  def state(self) -> Any:
    """The current server state, decoded."""
    return load_state(self._server_state_path, server_state_cls(self._abi.bundle_path))


def run_plan(plan: Any, *, agents: Agents = None, work_dir: str,
             input_dir: str | None = None, device: str = "auto",
             progress: ProgressMode = "auto") -> Run:
  """A Run over a plan held as live objects: compiled and materialized, not yet stepped."""
  return Run(
    lambda work: _compile_plan(plan, work, input_dir=input_dir),
    agents=agents, work_dir=work_dir, device=device, progress=progress,
  )


def _play(compile_fn, *, agents: Agents, iterations: int,
          work_dir: str | None, announce: bool = True,
          device: str = "auto", progress: ProgressMode = "auto"):
  """The pipeline itself: materialize the agents, then prepare/train/aggregate/finalize."""
  cleanup = work_dir is None
  progress = progress_for(progress, title="Local task")
  scratch = tempfile.TemporaryDirectory(prefix="ifed-play-") if cleanup else nullcontext(work_dir)
  with scratch as work_dir, progress.operation():
    try:
      run = Run(compile_fn, agents=agents, work_dir=work_dir, device=device,
                progress=progress, iterations=iterations)
      for _ in range(iterations):
        run.step()
      result = run.state()
      progress.update("Completed", iteration=iterations, total=iterations, finished=True)
      if not cleanup and announce:
        _LOG.info("Artifacts in %s", work_dir)
      return result
    except BaseException as error:
      progress.update("Interrupted" if isinstance(error, KeyboardInterrupt) else "Failed", finished=True)
      raise
