"""IFED local player — compiles a plan and runs the full federated pipeline."""

import json
import os
import tempfile

import torch
from safetensors.torch import save_file

from ifed_compiler import compile_plan
from ifed_compiler._plan import detect
from ifed_server import run_phase
from ifed_server._phases import load_plan_module, _load_state, _save_state
from ifed_agent import train as agent_train, run_builder, detect_device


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
    if records:
      _records_to_safetensors(records, os.path.join(out_dir, f"{ds_name}.safetensors"))


def _run_builders(config_json: str, builders_dir: str, ds_dir: str, device: str):
  import json as _json
  with open(config_json) as f:
    config = _json.load(f)
  builders = config.get("builders", {})
  generator_limit = int(os.environ.get("IFED_GENERATOR_LIMIT", "10000"))
  for ds_name, info in builders.items():
    builder_pt = os.path.join(builders_dir, f"{ds_name}.pt")
    if not os.path.exists(builder_pt):
      continue
    output_path = os.path.join(ds_dir, f"{ds_name}.safetensors")
    if os.path.exists(output_path):
      continue
    base_path = ""
    if info.get("kind") == "transformer":
      base_ds = info.get("base_dataset", "")
      if base_ds:
        base_path = os.path.join(ds_dir, f"{base_ds}.safetensors")
    run_builder(
      builder_path=builder_pt,
      base_dataset_path=base_path,
      output_path=output_path,
      generator_limit=generator_limit,
      device=device,
    )


def _compile(plan_path: str, work_dir: str):
  model_pt = os.path.join(work_dir, "model.pt")
  model_class_txt = os.path.join(work_dir, "model_class.txt")
  config_json = os.path.join(work_dir, "config.json")
  print(f"compiling {plan_path}")
  compile_plan(plan_path, model_pt, model_class_txt, extract_config=config_json)
  return model_pt, config_json


def _run_agents(model_pt, config_json, agent_state_path, agent_dirs, work_dir, device):
  builders_dir = os.path.join(os.path.dirname(model_pt), "builders")
  agent_result_paths = []
  for a, ds_dir in enumerate(agent_dirs):
    _run_builders(config_json, builders_dir, ds_dir, device)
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


def play_agent(plan_path: str, agent_state, dataset: tuple[str, list]):
  """Compile + run a single agent round. No server callbacks needed.

  dataset: (name, records) — e.g. ("Iris", [Iris.Record(...), ...])
  Returns the updated agent state (same type as input).
  """
  plan_path = os.path.abspath(plan_path)
  work_dir = tempfile.mkdtemp(prefix="ifed-play-agent-")
  device = detect_device()

  model_pt, config_json = _compile(plan_path, work_dir)

  plan_module = load_plan_module(plan_path)
  agent_state_path = os.path.join(work_dir, "agent_state.pt")
  _save_state(agent_state, agent_state_path, plan_module)

  ds_name, records = dataset
  ds_dir = os.path.join(work_dir, "datasets")
  _materialize_agent({ds_name: records}, ds_dir)

  builders_dir = os.path.join(work_dir, "builders")
  _run_builders(config_json, builders_dir, ds_dir, device)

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

  result = _load_state(result_path, type(agent_state))
  print(f"done — device={device}")
  return result


def play(plan_path: str, datasets: list[dict[str, list]] | None = None,
         agents: int = 1, iterations: int = 1, work_dir: str | None = None):
  """Run the full federated pipeline locally. Returns the final server state.

  Pass datasets for plans with real data, or agents for generator-only plans.
  """
  plan_path = os.path.abspath(plan_path)
  if datasets is None:
    datasets = [{} for _ in range(agents)]
  cleanup = work_dir is None
  if work_dir is None:
    work_dir = tempfile.mkdtemp(prefix="ifed-play-")
  os.makedirs(work_dir, exist_ok=True)

  device = detect_device()
  model_pt, config_json = _compile(plan_path, work_dir)

  agent_dirs = []
  for a, agent_data in enumerate(datasets):
    agent_dir = os.path.join(work_dir, "datasets", str(a))
    _materialize_agent(agent_data, agent_dir)
    agent_dirs.append(agent_dir)

  server_state_path = os.path.join(work_dir, "server_state.pt")
  inter_state_path = os.path.join(work_dir, "inter_state.pt")
  aggr_state_path = os.path.join(work_dir, "aggr_state.pt")

  _phase("init", plan_path, {
    "model_pt_path": model_pt,
    "server_state_path": server_state_path,
  })

  for i in range(iterations):
    print(f"iteration {i + 1}/{iterations}")

    agent_state_path = os.path.join(work_dir, "agent_state.pt")
    _phase("prepare", plan_path, {
      "server_state_path": server_state_path,
      "agent_state_path": agent_state_path,
      "inter_state_path": inter_state_path,
    })

    agent_result_paths = _run_agents(
      model_pt, config_json, agent_state_path, agent_dirs, work_dir, device,
    )

    _phase("aggregate", plan_path, {
      "agent_state_paths": agent_result_paths,
      "aggr_state_path": aggr_state_path,
    })

    _phase("finalize", plan_path, {
      "aggr_state_path": aggr_state_path,
      "inter_state_path": inter_state_path,
      "server_state_path": server_state_path,
    })

  plan_module = load_plan_module(plan_path)
  from ifed_server._phases import _get_param_type
  server_state_cls = _get_param_type(plan_module, "prepare", 0)
  result = _load_state(server_state_path, server_state_cls)

  print(f"done — {iterations} iteration(s), {len(agent_dirs)} agent(s), device={device}")
  if not cleanup:
    print(f"artifacts in {work_dir}")
  return result
