"""IFED local player — compiles a plan and runs the full federated pipeline."""

import json
import math
import os
import tempfile

import torch
from safetensors.torch import save_file

from ifed_compiler import compile_plan
from ifed_server import run_phase, load_plan_module, load_state, save_state, get_param_type
from ifed_agent import train as agent_train, detect_device


def _phase(name, plan_path, context):
  print(f"  {name}")
  run_phase(name, plan_path, json.dumps(context))


def _format_metric(value: float) -> str:
  if math.isnan(value) or math.isinf(value):
    return str(value)
  formatted = f"{value:.4g}"
  if "e" in formatted or "E" in formatted:
    return formatted
  return formatted.rstrip("0").rstrip(".") if "." in formatted else formatted


def _print_metrics(metrics_path: str, prev: dict[str, float]) -> dict[str, float]:
  if not os.path.exists(metrics_path):
    return prev
  with open(metrics_path) as f:
    metrics = json.load(f)
  for name in sorted(metrics):
    value = metrics[name]
    if name in prev:
      diff = value - prev[name]
      sign = "+" if diff >= 0 else "-"
      print(f"  {name}: {_format_metric(value)} ({sign}{_format_metric(abs(diff))})")
    else:
      print(f"  {name}: {_format_metric(value)}")
  return metrics


_SCHEMA_DTYPE_MAP = {
  "float16": torch.float16, "float32": torch.float32, "float64": torch.float64,
  "int8": torch.int8, "int16": torch.int16, "int32": torch.int32, "int64": torch.int64,
  "bool": torch.bool, "categorical": torch.int64,
}


class _DatasetMeta:
  def __init__(self, categoricals: set[str], dtypes: dict[str, torch.dtype]):
    self.categoricals = categoricals
    self.dtypes = dtypes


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
    result[ds_name] = _DatasetMeta(categoricals=cats, dtypes=dtypes)
  return result


def _encode_string_column(values: list[str]) -> tuple[torch.Tensor, torch.Tensor]:
  encoded = [v.encode("utf-8") for v in values]
  offsets = [0]
  for b in encoded:
    offsets.append(offsets[-1] + len(b))
  flat = b"".join(encoded)
  offsets_t = torch.tensor(offsets, dtype=torch.int64)
  data_t = torch.frombuffer(bytearray(flat), dtype=torch.uint8).clone() if flat else torch.empty(0, dtype=torch.uint8)
  return offsets_t, data_t


def _materialize_parquet(ds_name: str, parquet_path: str, out_dir: str, meta: _DatasetMeta | None = None):
  import pyarrow.parquet as pq
  table = pq.ParquetFile(parquet_path).read()
  schema_dtypes = meta.dtypes if meta else {}
  tensors = {}
  string_col_names = []
  null_col_names = []
  for col_name in table.column_names:
    col = table.column(col_name)
    arr = col.to_pylist()
    has_nulls = col.null_count > 0
    if has_nulls:
      null_mask = torch.tensor([v is None for v in arr], dtype=torch.bool)
      tensors[f"{col_name}.__null__"] = null_mask
      null_col_names.append(col_name)
    if col.type in ('string', 'large_string', 'utf8', 'large_utf8') or (hasattr(col.type, 'value_type') and str(col.type.value_type) in ('string', 'utf8')):
      values = [str(v) if v is not None else "" for v in arr]
      tensors[f"{col_name}.__offsets__"], tensors[f"{col_name}.__data__"] = _encode_string_column(values)
      string_col_names.append(col_name)
    elif str(col.type) == 'bool':
      tensors[col_name] = torch.tensor([bool(v) if v is not None else False for v in arr], dtype=torch.bool)
    elif 'int' in str(col.type):
      _INT_MAP = {'int8': torch.int8, 'int16': torch.int16, 'int32': torch.int32, 'int64': torch.int64}
      dtype = _INT_MAP.get(str(col.type), torch.int64)
      schema_dt = schema_dtypes.get(col_name)
      if schema_dt is not None and schema_dt != dtype:
        raise ValueError(f"Column '{col_name}': schema expects {schema_dt} but parquet has {col.type}")
      tensors[col_name] = torch.tensor([int(v) if v is not None else 0 for v in arr], dtype=dtype)
    else:
      _FLOAT_MAP = {'float': torch.float32, 'float16': torch.float16, 'halffloat': torch.float16, 'double': torch.float64, 'float32': torch.float32, 'float64': torch.float64}
      dtype = _FLOAT_MAP.get(str(col.type), torch.float32)
      schema_dt = schema_dtypes.get(col_name)
      if schema_dt is not None and schema_dt != dtype:
        raise ValueError(f"Column '{col_name}': schema expects {schema_dt} but parquet has {col.type}")
      tensors[col_name] = torch.tensor([float(v) if v is not None else float('nan') for v in arr], dtype=dtype)
  metadata = {}
  if string_col_names:
    metadata["string_columns"] = ",".join(string_col_names)
  if null_col_names:
    metadata["null_columns"] = ",".join(null_col_names)
  cat_cols = meta.categoricals if meta else set()
  if cat_cols:
    cat_present = sorted(c for c in cat_cols if c in tensors)
    if cat_present:
      metadata["categorical_columns"] = ",".join(cat_present)
  os.makedirs(out_dir, exist_ok=True)
  save_file(tensors, os.path.join(out_dir, f"{ds_name}.safetensors"), metadata=metadata)


def _materialize_agent(agent_data: dict[str, list], out_dir: str, meta_map: dict[str, _DatasetMeta] | None = None):
  os.makedirs(out_dir, exist_ok=True)
  for ds_name, rows in agent_data.items():
    if not rows:
      continue
    meta = (meta_map or {}).get(ds_name)
    schema_dtypes = meta.dtypes if meta else {}
    columns: dict[str, list] = {}
    for row in rows:
      for k, v in row.items():
        columns.setdefault(k, []).append(v)
    tensors = {}
    string_col_names = []
    for name, values in columns.items():
      if isinstance(values[0], str):
        tensors[f"{name}.__offsets__"], tensors[f"{name}.__data__"] = _encode_string_column(values)
        string_col_names.append(name)
      elif isinstance(values[0], torch.Tensor):
        tensors[name] = torch.stack(values)
      elif isinstance(values[0], bool):
        tensors[name] = torch.tensor(values, dtype=torch.bool)
      elif isinstance(values[0], int):
        tensors[name] = torch.tensor(values, dtype=torch.int64)
      else:
        tensors[name] = torch.tensor(values, dtype=torch.float32)
    metadata = {}
    if string_col_names:
      metadata["string_columns"] = ",".join(string_col_names)
    cat_cols = meta.categoricals if meta else set()
    if cat_cols:
      cat_present = sorted(c for c in cat_cols if c in tensors)
      if cat_present:
        metadata["categorical_columns"] = ",".join(cat_present)
    save_file(tensors, os.path.join(out_dir, f"{ds_name}.safetensors"), metadata=metadata)


def _compile(plan_path: str, work_dir: str, seed_dir: str | None = None):
  plan_path = os.path.realpath(plan_path)
  plan_dir = os.path.dirname(plan_path) if os.path.isfile(plan_path) else plan_path
  output_dir = os.path.join(work_dir, "build")
  print(f"Compiling {plan_path}")
  compile_plan(plan_path, output_dir=output_dir, seed_dir=seed_dir)
  import sys
  venv_root = os.path.realpath(sys.prefix) + os.sep
  purge_root = plan_dir + os.sep
  for mod_name in list(sys.modules):
    mod = sys.modules[mod_name]
    src = getattr(mod, '__file__', None)
    if not src:
      continue
    rsrc = os.path.realpath(src)
    if rsrc.startswith(purge_root) and not rsrc.startswith(venv_root):
      sys.modules.pop(mod_name, None)
  if plan_dir in sys.path:
    sys.path.remove(plan_dir)
  model_pt = os.path.join(output_dir, "agent", "model.pt")
  config_json = os.path.join(output_dir, "agent", "config.json")
  server_dir = os.path.join(output_dir, "server")
  init_state = os.path.join(output_dir, "init_state.pt")
  return model_pt, config_json, server_dir, init_state if os.path.exists(init_state) else None


def _run_agents(model_pt, config_json, agent_state_path, agent_dirs, work_dir, device):
  agent_result_paths = []
  for a, ds_dir in enumerate(agent_dirs):
    label = f"agent {a + 1}/{len(agent_dirs)}" if len(agent_dirs) > 1 else "agent"
    print(f"  {label}")
    result_path = os.path.join(work_dir, f"agent_result_{a}.pt")
    agent_train(
      model_path=model_pt,
      config_path=config_json,
      input_state_path=agent_state_path,
      dataset_dir=ds_dir,
      output_state_path=result_path,
      device=device,
    )
    agent_result_paths.append(result_path)
  return agent_result_paths


def play_agent(plan_dir_or_file: str, agent_state, dataset: tuple[str, list]):
  plan_path = os.path.abspath(plan_dir_or_file)
  work_dir = tempfile.mkdtemp(prefix="ifed-play-agent-")
  device = detect_device()

  model_pt, config_json, server_py, _ = _compile(plan_path, work_dir)

  plan_module = load_plan_module(server_py)
  agent_state_cls = type(agent_state)
  plan_state_cls = getattr(plan_module, agent_state_cls.__name__, agent_state_cls)
  if (plan_state_cls is not agent_state_cls
      and isinstance(plan_state_cls, type)
      and isinstance(agent_state_cls, type)
      and issubclass(plan_state_cls, tuple)
      and issubclass(agent_state_cls, tuple)
      and getattr(plan_state_cls, "_fields", None) == getattr(agent_state_cls, "_fields", None)):
    agent_state = plan_state_cls(*agent_state)
  agent_state_path = os.path.join(work_dir, "agent_state.pt")
  save_state(agent_state, agent_state_path, plan_module)

  meta_map = _read_dataset_meta(config_json)
  ds_name, records = dataset
  ds_dir = os.path.join(work_dir, "datasets")
  _materialize_agent({ds_name: records}, ds_dir, meta_map=meta_map)

  result_path = os.path.join(work_dir, "agent_result.pt")
  print("  agent")
  agent_train(
    model_path=model_pt,
    config_path=config_json,
    input_state_path=agent_state_path,
    dataset_dir=ds_dir,
    output_state_path=result_path,
    device=device,
  )

  result = load_state(result_path, type(agent_state))
  if (type(result) is not agent_state_cls
      and isinstance(agent_state_cls, type)
      and issubclass(agent_state_cls, tuple)
      and getattr(type(result), "_fields", None) == getattr(agent_state_cls, "_fields", None)):
    result = agent_state_cls(*result)
  print(f"done — device={device}")
  return result


def play(plan_dir_or_file: str, datasets: list[dict[str, list]] | None = None,
         parquets: list[dict[str, str]] | None = None,
         agents: int = 1, iterations: int = 1, work_dir: str | None = None,
         input_dir: str | None = None, output_dir: str | None = None):
  plan_path = os.path.abspath(plan_dir_or_file)
  if datasets is None and parquets is None:
    datasets = [{} for _ in range(agents)]
  cleanup = work_dir is None
  if work_dir is None:
    work_dir = tempfile.mkdtemp(prefix="ifed-play-")
  os.makedirs(work_dir, exist_ok=True)

  device = detect_device()
  model_pt, config_json, server_py, init_state = _compile(plan_path, work_dir, seed_dir=input_dir)
  meta_map = _read_dataset_meta(config_json)

  agent_dirs = []
  if parquets is not None:
    for a, agent_parquets in enumerate(parquets):
      agent_dir = os.path.join(work_dir, "datasets", str(a))
      for ds_name, parquet_path in agent_parquets.items():
        _materialize_parquet(ds_name, parquet_path, agent_dir, meta=meta_map.get(ds_name))
      agent_dirs.append(agent_dir)
  elif datasets is not None:
    for a, agent_data in enumerate(datasets):
      agent_dir = os.path.join(work_dir, "datasets", str(a))
      _materialize_agent(agent_data, agent_dir, meta_map=meta_map)
      agent_dirs.append(agent_dir)

  server_state_path = os.path.join(work_dir, "server_state.pt")
  inter_state_path = os.path.join(work_dir, "inter_state.pt")
  aggr_state_path = os.path.join(work_dir, "aggr_state.pt")
  metrics_path = os.path.join(work_dir, "metrics.json")

  import shutil
  shutil.copy2(init_state, server_state_path)
  print("  init (from compiled state)")

  prev_metrics: dict[str, float] = {}
  for i in range(iterations):
    print(f"iteration {i + 1}/{iterations}")

    if os.path.exists(metrics_path):
      os.remove(metrics_path)

    agent_state_path = os.path.join(work_dir, "agent_state.pt")
    _phase("prepare", server_py, {
      "server_state_path": server_state_path,
      "agent_state_path": agent_state_path,
      "inter_state_path": inter_state_path,
      "metrics_path": metrics_path,
    })

    agent_result_paths = _run_agents(
      model_pt, config_json, agent_state_path, agent_dirs, work_dir, device,
    )

    _phase("aggregate", server_py, {
      "agent_state_paths": agent_result_paths,
      "aggr_state_path": aggr_state_path,
      "metrics_path": metrics_path,
    })

    _phase("finalize", server_py, {
      "aggr_state_path": aggr_state_path,
      "inter_state_path": inter_state_path,
      "server_state_path": server_state_path,
      "metrics_path": metrics_path,
    })

    prev_metrics = _print_metrics(metrics_path, prev_metrics)

  plan_module = load_plan_module(server_py)

  server_state_cls = get_param_type(plan_module, "prepare", 0)
  result = load_state(server_state_path, server_state_cls)

  if output_dir is not None and hasattr(plan_module, "export"):
    os.makedirs(output_dir, exist_ok=True)
    plan_module.export(result, output_dir)
    print(f"exported result to {output_dir}")

  print(f"done — {iterations} iteration(s), {len(agent_dirs)} agent(s), device={device}")
  if not cleanup:
    print(f"artifacts in {work_dir}")
  return result
