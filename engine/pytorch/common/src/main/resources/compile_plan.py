import dataclasses
import importlib.util
import inspect
import io
import json
import os
import sys
import textwrap
import tempfile
import torch


def compile_plan(plan_path: str, model_output: str, model_class_output: str):
  # 1. Load plan.py as module
  plan = _load_plan(plan_path)

  # 2. Find nn.Module subclass, TorchScript-compile it
  model_class = find_model_class(plan)
  _auto_export_custom_loss(model_class)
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

  # 6. Extract federate config and compile builders
  if "--extract-config" in sys.argv:
    idx = sys.argv.index("--extract-config")
    config_output = sys.argv[idx + 1]
    config, record_classes, builders = _extract_config(plan)
    config["model_class"] = model_class.__name__

    # Validate model dimensions against federate config
    federate_config_fn = getattr(plan, "federate_config", None)
    if federate_config_fn is not None:
      _validate_model_dimensions(model, federate_config_fn())

    # Compile builders to TorchScript .pt files
    if builders:
      output_dir = os.path.dirname(model_output)
      _compile_builders(plan, record_classes, builders, output_dir)

    with open(config_output, 'w') as f:
      json.dump(config, f, indent=2)


def _load_plan(plan_path: str):
  spec = importlib.util.spec_from_file_location("plan", plan_path)
  plan = importlib.util.module_from_spec(spec)
  spec.loader.exec_module(plan)
  return plan


def find_model_class(module):
  import torch.nn as nn
  for name in dir(module):
    obj = getattr(module, name)
    if isinstance(obj, type) and issubclass(obj, nn.Module) and obj is not nn.Module:
      return obj
  raise ValueError("No nn.Module subclass found in plan.py")


# ---------------------------------------------------------------------------
# Auto-decoration
# ---------------------------------------------------------------------------

def _auto_export_custom_loss(model_class):
  """Add @torch.jit.export to 'loss' method if present (user doesn't need the decorator)."""
  if hasattr(model_class, 'loss'):
    method = getattr(model_class, 'loss')
    if callable(method) and not getattr(method, '_torchscript_modifier', None):
      setattr(model_class, 'loss', torch.jit.export(method))


# ---------------------------------------------------------------------------
# Model dimension validation
# ---------------------------------------------------------------------------

def _make_dummy_target(target_field, batch_size: int) -> torch.Tensor:
  """Generate a dummy target tensor shaped like the C++ runtime would produce.

  Uses zeros to ensure valid values for all loss types (e.g. cross_entropy
  requires non-negative class indices).
  """
  if target_field.width == 1:
    return torch.zeros(batch_size)
  return torch.zeros(batch_size, target_field.width)


def _trial_loss(model, loss, dummy_input, output, dummy_target, target_field) -> None:
  """Run a trial loss computation to validate target shape against model output."""
  has_custom_loss = hasattr(model, 'loss') and callable(getattr(model, 'loss'))
  try:
    with torch.no_grad():
      if has_custom_loss:
        model.loss(dummy_input, dummy_target)
      else:
        loss._compute(output, dummy_target)
  except RuntimeError as e:
    raise ValueError(
      f"Loss validation failed: {loss._key} loss cannot compute with model output "
      f"{list(output.shape)} and target field {target_field.owner.__name__}.{target_field.name} "
      f"(width={target_field.width}, shape={target_field.shape}). "
      f"PyTorch error: {e}"
    ) from None


def _validate_model_dimensions(model: torch.nn.Module, config) -> None:
  """Validate that model input/output dimensions match federate_config fields.

  Uses field.width (from shape parameter) to compute total input width.
  Runs a trial forward pass with dummy data shaped like the C++ runtime.
  """
  input_fields = list(config.inputs)
  if not input_fields:
    return

  total_width = sum(f.width for f in input_fields)
  batch_size = 2
  dummy_input = torch.randn(batch_size, total_width)

  model.eval()
  try:
    with torch.no_grad():
      output = model(dummy_input)
  except RuntimeError as e:
    msg = str(e)
    field_desc = ", ".join(f"{f.name}(width={f.width})" for f in input_fields)
    raise ValueError(
      f"Model input dimension mismatch: federate_config provides {len(input_fields)} "
      f"input field(s) [{field_desc}] with total width {total_width}, "
      f"so the model receives a tensor of shape [batch_size, {total_width}]. "
      f"PyTorch error: {msg}"
    ) from None

  # Validate target + loss by running a trial loss computation.
  # Generate dummy target shaped like the C++ runtime would, then call the loss.
  target = config.target
  dummy_target = _make_dummy_target(target, batch_size)
  _trial_loss(model, config.loss, dummy_input, output, dummy_target, target)

  print(f"  Model dimensions validated: {len(input_fields)} input field(s), width={total_width} -> output {list(output.shape[1:])}, target={target.name}(width={target.width})", file=sys.stderr)


# ---------------------------------------------------------------------------
# Builder compilation (@classmethod make → TorchScript via torch.jit.script)
# ---------------------------------------------------------------------------

def _compile_builders(plan, record_classes: dict[str, type], builders: dict, output_dir: str) -> dict[str, str]:
  """Compile @classmethod make() to TorchScript .pt files via torch.jit.script.

  Generates a .py file with:
  - NamedTuple declarations mirroring the dataclass fields (same class names)
  - The make() source copied verbatim with cls→self substitution
  - A Builder(nn.Module) wrapper that bridges Dict[str, Tensor] ↔ NamedTuple

  Returns a dict of {dataset_name: builder_pt_path}.
  """
  builders_dir = os.path.join(output_dir, "builders")
  builder_pts = {}

  for ds_name, builder_info in builders.items():
    cls = record_classes.get(ds_name)
    if cls is None:
      continue

    make_fn = _resolve_make(cls)
    if make_fn is None:
      continue

    kind = builder_info.get("kind")
    try:
      if kind == "transformer":
        base_cls = _resolve_base_class(make_fn)
        if base_cls is None:
          continue
        scripted = _script_builder(cls, base_cls)
      else:
        scripted = _script_builder(cls, None)

      os.makedirs(builders_dir, exist_ok=True)
      pt_path = os.path.join(builders_dir, f"{ds_name}.pt")
      torch.jit.save(scripted, pt_path)
      builder_pts[ds_name] = pt_path
      print(f"  Compiled builder: {cls.__name__}.make -> {pt_path}", file=sys.stderr)
    except Exception as e:
      # Extract first meaningful line from potentially multi-line TorchScript errors
      err_msg = str(e).strip().split('\n')[0]
      raise ValueError(
        f"Failed to compile {cls.__name__}.make to TorchScript: {err_msg}"
      ) from e

  return builder_pts


def _resolve_base_class(make_fn):
  """Resolve the base record class from make()'s first parameter, handling string annotations."""
  from typing import get_type_hints
  try:
    hints = get_type_hints(make_fn)
  except Exception:
    hints = {}
  sig = inspect.signature(make_fn)
  params = [p for name, p in sig.parameters.items() if name != "cls"]
  if not params:
    return None
  param_type = hints.get(params[0].name, params[0].annotation)
  if param_type is inspect.Parameter.empty or not dataclasses.is_dataclass(param_type):
    return None
  return param_type


def _resolve_make(cls):
  """Find @classmethod make() on a record class."""
  make = getattr(cls, "make", None)
  if make is not None and isinstance(inspect.getattr_static(cls, "make"), classmethod):
    return make
  return None


def _get_record_fields(cls):
  """Get field() descriptor names from a dataclass (excludes state vars)."""
  from ifed import Field
  return [f.name for f in dataclasses.fields(cls) if isinstance(getattr(cls, f.name, None), Field)]


def _get_state_vars(cls):
  """Get non-field() dataclass attributes (state vars with defaults)."""
  from ifed import Field
  return {f.name: getattr(cls, f.name) for f in dataclasses.fields(cls)
          if not isinstance(getattr(cls, f.name, None), Field)}


def _load_builder_template():
  from jinja2 import Environment, FileSystemLoader
  template_dir = os.path.dirname(os.path.abspath(__file__))
  env = Environment(loader=FileSystemLoader(template_dir), keep_trailing_newline=True)
  return env.get_template("builder_template.py.tmpl")


def _make_source(record_cls) -> str:
  """Extract make() source and apply cls→self substitution."""
  make_fn = _resolve_make(record_cls)
  src = textwrap.dedent(inspect.getsource(make_fn))
  src = src.replace("@classmethod\n", "")
  src = src.replace("def make(", "def _make(")
  src = src.replace("cls.", "self.")
  src = src.replace("cls(", f"{record_cls.__name__}(")
  src = src.replace("cls,", "self,")
  src = src.replace("cls)", "self)")
  return "\n".join("    " + line for line in src.strip().split("\n"))


def _script_builder(record_cls, base_cls):
  """Compile a builder to TorchScript via torch.jit.script.

  Renders builder_template.py.tmpl with Jinja2, filling NamedTuple declarations,
  state, and the make() source, then scripts the resulting Builder module.
  """
  out_fields = _get_record_fields(record_cls)
  state_vars = _get_state_vars(record_cls)

  if base_cls is not None:
    base_fields = _get_record_fields(base_cls)
    unpack = ", ".join(f'{n}=d["{n}"]' for n in base_fields)
    forward_call = f"out = self._make({base_cls.__name__}({unpack}))"
  else:
    base_fields = []
    forward_call = "out = self._make()"

  template = _load_builder_template()
  code = template.render(
    base_record_name=base_cls.__name__ if base_cls else None,
    base_fields=base_fields,
    output_record_name=record_cls.__name__,
    output_fields=out_fields,
    state_vars=[(n, type(v).__name__) for n, v in state_vars.items()],
    state_init=[(n, repr(v)) for n, v in state_vars.items()],
    make_method=_make_source(record_cls),
    forward_call=forward_call,
    pack="{" + ", ".join(f'"{n}": out.{n}' for n in out_fields) + "}",
  )

  with tempfile.NamedTemporaryFile(mode="w", suffix=".py", delete=False, dir=os.path.dirname(os.path.abspath(__file__))) as f:
    f.write(code)
    tmp_path = f.name

  try:
    spec = importlib.util.spec_from_file_location("_builder", tmp_path)
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return torch.jit.script(mod.Builder())
  finally:
    os.unlink(tmp_path)


# ---------------------------------------------------------------------------
# Config extraction
# ---------------------------------------------------------------------------

def _extract_config(plan) -> tuple[dict, dict[str, type], dict]:
  """Call federate_config() and extract training config + dataset info.

  Returns (config_json, record_classes, builders).
  """
  from ifed import Field, FederateConfig

  federate_config_fn = getattr(plan, "federate_config", None)
  if federate_config_fn is None:
    raise ValueError("plan.py must define a federate_config() function")

  config: FederateConfig = federate_config_fn()
  if not isinstance(config, FederateConfig):
    raise ValueError(f"federate_config() must return FederateConfig, got {type(config).__name__}")

  result = config._to_json()

  # Resolve record classes for builder detection and logging
  all_fields: list[Field] = list(config.inputs) + [config.target]
  record_classes: dict[str, type] = {}
  for f in all_fields:
    ds_name = f.owner.__name__.removesuffix("Record")
    record_classes[ds_name] = f.owner

  builders = _detect_builders(plan, record_classes)
  if builders:
    result["builders"] = builders
    # Embed base record schema in builder info (for transformers)
    from ifed import _field_to_json
    for ds_name, builder_info in builders.items():
      if builder_info.get("kind") == "transformer":
        base_ds = builder_info.get("base_dataset")
        if base_ds:
          cls = record_classes.get(ds_name)
          if cls:
            make_fn = _resolve_make(cls)
            if make_fn:
              base_cls = _resolve_base_class(make_fn)
              if base_cls is not None:
                base_fields = []
                for f in dataclasses.fields(base_cls):
                  descriptor = getattr(base_cls, f.name, None)
                  if isinstance(descriptor, Field):
                    base_fields.append(_field_to_json(descriptor))
                builder_info["base_schema"] = base_fields
                record_classes[base_ds] = base_cls

  # Log inferred datasets to stderr
  for ds_name, cls in record_classes.items():
    builder_info = builders.get(ds_name)
    if builder_info:
      kind = "transformer" if builder_info.get("base_dataset") else "generator"
      base = builder_info.get("base_dataset", "")
      detail = f" of \"{base}\"" if base else ""
      print(f"  {cls.__name__:30s} -> virtual ({kind}{detail})", file=sys.stderr)
    else:
      print(f"  {cls.__name__:30s} -> dataset \"{ds_name}\"", file=sys.stderr)

  return result, record_classes, builders


def _detect_builders(plan, record_classes: dict[str, type]) -> dict:
  """Detect @classmethod make() patterns on record classes."""
  builders = {}
  for ds_name, cls in record_classes.items():
    make_fn = _resolve_make(cls)
    if make_fn is None:
      # Validate: if the class has make() but it's not a @classmethod, error
      if hasattr(cls, "make") and not isinstance(inspect.getattr_static(cls, "make"), classmethod):
        raise ValueError(
          f"{cls.__name__}.make() must be a @classmethod"
        )
      continue

    base_cls = _resolve_base_class(make_fn)
    if base_cls is not None and base_cls is not cls:
      base_name = base_cls.__name__.removesuffix("Record")
      builders[ds_name] = {
        "kind": "transformer",
        "base_dataset": base_name,
      }
    else:
      builders[ds_name] = {"kind": "generator"}

  return builders


if __name__ == "__main__":
  if len(sys.argv) < 4:
    print(f"Usage: {sys.argv[0]} <plan.py> <model_output.pt> <model_class_output.txt> [--export-weights <path>] [--extract-config <path>]", file=sys.stderr)
    sys.exit(1)
  compile_plan(sys.argv[1], sys.argv[2], sys.argv[3])
