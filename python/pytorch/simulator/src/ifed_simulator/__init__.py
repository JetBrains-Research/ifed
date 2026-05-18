"""IFED local simulator — compiles a plan and runs the full federated pipeline."""

import json
import os
import sys
import tempfile

from ifed_compiler import compile_plan
from ifed_server import run_phase


def simulate(plan_path: str, iterations: int = 1, work_dir: str | None = None):
  plan_path = os.path.abspath(plan_path)
  cleanup = work_dir is None
  if work_dir is None:
    work_dir = tempfile.mkdtemp(prefix="ifed-sim-")
  os.makedirs(work_dir, exist_ok=True)

  model_pt = os.path.join(work_dir, "model.pt")
  model_class_txt = os.path.join(work_dir, "model_class.txt")
  config_json = os.path.join(work_dir, "config.json")
  server_state = os.path.join(work_dir, "server_state.pt")
  agent_state = os.path.join(work_dir, "agent_state.pt")
  inter_state = os.path.join(work_dir, "inter_state.pt")
  agent_result = os.path.join(work_dir, "agent_result.pt")
  aggr_state = os.path.join(work_dir, "aggr_state.pt")

  print(f"compiling {plan_path}")
  compile_plan(plan_path, model_pt, model_class_txt, extract_config=config_json)

  print("init")
  run_phase("init", plan_path, json.dumps({
    "model_pt_path": model_pt,
    "server_state_path": server_state,
  }))

  for i in range(iterations):
    print(f"iteration {i + 1}/{iterations}")

    run_phase("prepare", plan_path, json.dumps({
      "server_state_path": server_state,
      "agent_state_path": agent_state,
      "inter_state_path": inter_state,
    }))

    # TODO: agent training step
    # run_training(model_pt, config_json, datasets_dir, agent_state, agent_result)
    # For now, skip agent and pass agent_state through as-is.
    agent_result = agent_state

    run_phase("aggregate", plan_path, json.dumps({
      "agent_state_paths": [agent_result],
      "aggr_state_path": aggr_state,
    }))

    run_phase("finalize", plan_path, json.dumps({
      "aggr_state_path": aggr_state,
      "inter_state_path": inter_state,
      "server_state_path": server_state,
    }))

  print(f"done — {iterations} iteration(s)")
  if not cleanup:
    print(f"artifacts in {work_dir}")
  return work_dir
