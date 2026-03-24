import importlib.util
import io
import sys
import torch


def compile_plan(plan_path: str, model_output: str, model_class_output: str):
  # 1. Load plan.py as module
  spec = importlib.util.spec_from_file_location("plan", plan_path)
  plan = importlib.util.module_from_spec(spec)
  spec.loader.exec_module(plan)

  # 2. Find nn.Module subclass, TorchScript-compile it
  model_class = find_model_class(plan)
  model = model_class()
  scripted = torch.jit.script(model)

  # 3. Save TorchScript model
  buf = io.BytesIO()
  torch.jit.save(scripted, buf)
  with open(model_output, 'wb') as f:
    f.write(buf.getvalue())

  # 4. Write model class name
  with open(model_class_output, 'w') as f:
    f.write(model_class.__name__)

  # 5. Optionally export initial weights as safetensors
  if "--export-weights" in sys.argv:
    idx = sys.argv.index("--export-weights")
    weights_output = sys.argv[idx + 1]
    from safetensors.torch import save_file
    save_file(dict(model.state_dict()), weights_output)

  # 6. Compile builder functions
  if "--builders" in sys.argv:
    import json, os
    idx = sys.argv.index("--builders")
    builders_json = json.loads(sys.argv[idx + 1])
    output_dir = os.path.dirname(model_output)
    builders_dir = os.path.join(output_dir, "builders")
    os.makedirs(builders_dir, exist_ok=True)
    for builder_name, func_name in builders_json.items():
      func = getattr(plan, func_name, None)
      if func is None:
        raise ValueError(f"Builder function '{func_name}' not found in {plan_path}")
      scripted_fn = torch.jit.script(func)
      builder_output = os.path.join(builders_dir, f"{builder_name}.pt")
      torch.jit.save(scripted_fn, builder_output)


def find_model_class(module):
  import torch.nn as nn
  for name in dir(module):
    obj = getattr(module, name)
    if isinstance(obj, type) and issubclass(obj, nn.Module) and obj is not nn.Module:
      return obj
  raise ValueError("No nn.Module subclass found in plan.py")


if __name__ == "__main__":
  if len(sys.argv) < 4:
    print(f"Usage: {sys.argv[0]} <plan.py> <model_output.pt> <model_class_output.txt> [--export-weights <path>]", file=sys.stderr)
    sys.exit(1)
  compile_plan(sys.argv[1], sys.argv[2], sys.argv[3])
