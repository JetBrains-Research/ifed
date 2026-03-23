import json
import os
import importlib.util

from safetensors.torch import save_file, load_file
import torch

SEP = "/"
_plan_cache = {}

def _flatten(obj, prefix, tensors, metadata):
    if isinstance(obj, dict):
        for k, v in obj.items():
            key = f"{prefix}{SEP}{k}" if prefix else k
            _flatten(v, key, tensors, metadata)
    elif isinstance(obj, torch.Tensor):
        tensors[prefix] = obj
    else:
        metadata[prefix] = obj

def _unflatten(flat):
    result = {}
    for key, value in flat.items():
        parts = key.split(SEP)
        node = result
        for part in parts[:-1]:
            if part not in node:
                node[part] = {}
            node = node[part]
        node[parts[-1]] = value
    return result

def load_plan_module(server_py_path):
    mtime = os.path.getmtime(server_py_path)
    cached = _plan_cache.get(server_py_path)
    if cached and cached[0] == mtime:
        return cached[1]
    spec = importlib.util.spec_from_file_location("plan", server_py_path)
    plan = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(plan)
    _plan_cache[server_py_path] = (mtime, plan)
    return plan

def save_state(state, dir_path):
    os.makedirs(dir_path, exist_ok=True)
    tensors = {}
    metadata = {}
    _flatten(state, "", tensors, metadata)
    if tensors:
        save_file(tensors, os.path.join(dir_path, "tensors.safetensors"))
    if metadata:
        with open(os.path.join(dir_path, "metadata.json"), "w") as f:
            json.dump(metadata, f)

def load_state(dir_path):
    flat = {}
    sf = os.path.join(dir_path, "tensors.safetensors")
    if os.path.exists(sf):
        flat.update(load_file(sf))
    js = os.path.join(dir_path, "metadata.json")
    if os.path.exists(js):
        with open(js) as f:
            flat.update(json.load(f))
    return _unflatten(flat)

def run_phase(phase, server_py_path, context_json_str):
    context = json.loads(context_json_str)
    plan = load_plan_module(server_py_path)

    if phase == "init":
        state = plan.init()
        save_state(state, context["server_state_path"])
    elif phase == "prepare":
        server_state = load_state(context["server_state_path"])
        agent_state, inter_state = plan.prepare(server_state)
        save_state(agent_state, context["agent_state_path"])
        save_state(inter_state, context["inter_state_path"])
    elif phase == "aggregate":
        agent_states = [load_state(p) for p in context["agent_state_paths"]]
        aggr_state = plan.aggregate(agent_states)
        save_state(aggr_state, context["aggr_state_path"])
    elif phase == "finalize":
        aggr_state = load_state(context["aggr_state_path"])
        inter_state = load_state(context["inter_state_path"])
        server_state = plan.finalize(aggr_state, inter_state)
        save_state(server_state, context["server_state_path"])
    else:
        raise ValueError(f"Unknown phase: {phase}")
