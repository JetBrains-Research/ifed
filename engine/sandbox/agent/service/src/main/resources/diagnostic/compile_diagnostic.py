"""Compile pytorch-diag-plan.py into diagnostic zip artifacts.

Usage: python compile_diagnostic.py <plan.py> <output_dir>

Produces:
  <output_dir>/pytorch-diag-plan.zip  — plan bundle (model.pt + config.json)
  <output_dir>/input-state.pt         — torch.jit.save zip-archive of AgentState
"""

import importlib.util
import os
import sys
import tempfile
import zipfile

import torch

from ifed_compiler import compile_plan
from ifed_server._state import _make_wrapper_class


def main():
  plan_py = sys.argv[1]
  output_dir = sys.argv[2]
  os.makedirs(output_dir, exist_ok=True)

  with tempfile.TemporaryDirectory() as tmp:
    model_pt = os.path.join(tmp, "model.pt")
    model_class_txt = os.path.join(tmp, "model_class.txt")
    weights_path = os.path.join(tmp, "input_weights.safetensors")
    config_path = os.path.join(tmp, "config.json")

    compile_plan(plan_py, model_pt, model_class_txt,
                 extract_config=config_path, export_weights=weights_path)

    plan_zip = os.path.join(output_dir, "pytorch-diag-plan.zip")
    with zipfile.ZipFile(plan_zip, "w", zipfile.ZIP_DEFLATED) as zf:
      zf.write(model_pt, "model.pt")
      zf.write(config_path, "config.json")

    plan_dir = os.path.dirname(os.path.abspath(plan_py))
    if plan_dir not in sys.path:
      sys.path.insert(0, plan_dir)
    plan_spec = importlib.util.spec_from_file_location("plan", plan_py)
    plan_module = importlib.util.module_from_spec(plan_spec)
    sys.modules["plan"] = plan_module
    plan_spec.loader.exec_module(plan_module)

    state_cls = getattr(plan_module, "AgentState", None)
    if state_cls is None:
      raise RuntimeError(
        "Diagnostic plan must define an AgentState NamedTuple at module scope."
      )

    from safetensors.torch import load_file as _load_safetensors
    params = _load_safetensors(weights_path)

    fields = state_cls._fields
    if "params" not in fields:
      raise RuntimeError(
        f"Diagnostic plan's AgentState must declare a 'params' field; got {fields}"
      )
    kwargs = {}
    for f in fields:
      if f == "params":
        kwargs[f] = params
      elif f == "metrics":
        kwargs[f] = {}
      else:
        raise RuntimeError(
          f"Diagnostic plan's AgentState field '{f}' is unsupported by "
          f"compile_diagnostic.py — extend the constructor logic if you "
          f"need additional fields."
        )
    state = state_cls(**kwargs)

    wrapper_cls = _make_wrapper_class(state_cls, plan_module)
    scripted = torch.jit.script(wrapper_cls(state))
    state_pt = os.path.join(output_dir, "input-state.pt")
    torch.jit.save(scripted, state_pt)

    print(f"Created: {plan_zip}", file=sys.stderr)
    print(f"Created: {state_pt}", file=sys.stderr)


if __name__ == "__main__":
  main()
