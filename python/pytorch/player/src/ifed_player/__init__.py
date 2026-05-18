"""IFED local player — compiles a plan and runs the full federated pipeline."""

import json
import os
import tempfile

import torch
from safetensors.torch import save_file

from ifed_compiler import compile_plan
from ifed_server import run_phase
from ifed_server._phases import load_plan_module
from ifed_agent import train as agent_train, detect_device


def _phase(name, plan_path, context):
  print(f"  {name}")
  run_phase(name, plan_path, json.dumps(context))


def _records_to_safetensors(records: list, path: str):
  field_names = list(type(records[0])._fields)
  columns: dict[str, list] = {name: [] for name in field_names}
  for rec in records:
    for name in field_names:
      columns[name].append(getattr(rec, name))
  tensors = {}
  for name, values in columns.items():
    if isinstance(values[0], torch.Tensor):
      tensors[name] = torch.stack(values)
    elif isinstance(values[0], int):
      tensors[name] = torch.tensor(values, dtype=torch.int64)
    else:
      tensors[name] = torch.tensor(values, dtype=torch.float32)
  save_file(tensors, path)


def _materialize_agent(agent_data: dict[str, list], out_dir: str):
  os.makedirs(out_dir, exist_ok=True)
  for ds_name, records in agent_data.items():
    _records_to_safetensors(records, os.path.join(out_dir, f"{ds_name}.safetensors"))


def play(plan_path: str, datasets: list[dict[str, list]] | None = None,
         iterations: int = 1, work_dir: str | None = None):
  """Run the full federated pipeline locally.

  datasets: list of per-agent data, each a dict mapping dataset name to
  a list of Record instances. Number of agents = len(datasets).
  If None, generates one agent with synthetic random data.
  """
  plan_path = os.path.abspath(plan_path)
  cleanup = work_dir is None
  if work_dir is None:
    work_dir = tempfile.mkdtemp(prefix="ifed-play-")
  os.makedirs(work_dir, exist_ok=True)

  model_pt = os.path.join(work_dir, "model.pt")
  model_class_txt = os.path.join(work_dir, "model_class.txt")
  config_json = os.path.join(work_dir, "config.json")
  server_state = os.path.join(work_dir, "server_state.pt")
  inter_state = os.path.join(work_dir, "inter_state.pt")
  aggr_state = os.path.join(work_dir, "aggr_state.pt")

  device = detect_device()

  print(f"compiling {plan_path}")
  compile_plan(plan_path, model_pt, model_class_txt, extract_config=config_json)

  if datasets is None:
    raise ValueError("datasets must be provided — pass a list of per-agent dicts, e.g. "
                     "[{'Iris': [Iris.Record(...), ...]}]")

  agent_dirs = []
  for a, agent_data in enumerate(datasets):
    agent_dir = os.path.join(work_dir, "datasets", str(a))
    _materialize_agent(agent_data, agent_dir)
    agent_dirs.append(agent_dir)

  _phase("init", plan_path, {
    "model_pt_path": model_pt,
    "server_state_path": server_state,
  })

  for i in range(iterations):
    print(f"iteration {i + 1}/{iterations}")

    agent_state_path = os.path.join(work_dir, "agent_state.pt")
    _phase("prepare", plan_path, {
      "server_state_path": server_state,
      "agent_state_path": agent_state_path,
      "inter_state_path": inter_state,
    })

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

    _phase("aggregate", plan_path, {
      "agent_state_paths": agent_result_paths,
      "aggr_state_path": aggr_state,
    })

    _phase("finalize", plan_path, {
      "aggr_state_path": aggr_state,
      "inter_state_path": inter_state,
      "server_state_path": server_state,
    })

  print(f"done — {iterations} iteration(s), {len(agent_dirs)} agent(s), device={device}")
  if not cleanup:
    print(f"artifacts in {work_dir}")
  return work_dir
