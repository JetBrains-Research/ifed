"""IFED plan compiler — transforms plan.py into TorchScript artifacts."""

from ifed_compiler.plan import (
  _load_plan,
  detect,
  find_model_class,
  _validate_federate_config,
  _validate_evaluate_method,
  _inspect_dataset_params,
  _inspect_preprocess,
  _validate_context_and_loss,
  _extract_config,
)
from ifed_compiler.rewriter import _generate_wrapper
from ifed_compiler.converters import _compile_converters


def compile_plan(plan_path: str, model_output: str, model_class_output: str,
                 extract_config: str | None = None, export_weights: str | None = None):
  import io
  import json
  import torch

  plan = _load_plan(plan_path)
  model_class = detect(plan)

  from ifed_compiler.plan import (
    _reject_reserved_method_names, _prepare_loss_method, _prepare_load_dump_methods,
  )
  _reject_reserved_method_names(model_class)
  _prepare_loss_method(model_class)
  _prepare_load_dump_methods(model_class)
  config = _validate_federate_config(model_class)
  evaluate_present = _validate_evaluate_method(model_class, config)

  forward_bindings = _inspect_dataset_params(model_class.forward)
  if len(forward_bindings) != 1:
    raise ValueError(
      f"{model_class.__name__}.forward() must have exactly one Dataset-typed "
      f"parameter, got {len(forward_bindings)}. Use a converter to combine "
      f"multiple datasets into one."
    )
  loss_bindings = _inspect_dataset_params(model_class.loss)

  preprocess_info = _inspect_preprocess(model_class)
  _validate_context_and_loss(model_class, preprocess_info)

  evaluate_bindings = []
  if evaluate_present:
    evaluate_bindings = _inspect_dataset_params(model_class.evaluate)
    if len(evaluate_bindings) != 1:
      raise ValueError(
        f"{model_class.__name__}.evaluate() must have exactly one Dataset-typed "
        f"parameter, got {len(evaluate_bindings)}."
      )

  import os
  plan_dir = os.path.dirname(os.path.abspath(plan_path))

  wrapper = _generate_wrapper(
    model_class, forward_bindings, loss_bindings, preprocess_info,
    config=config, evaluate_bindings=evaluate_bindings,
    evaluate_present=evaluate_present,
    output_dir=plan_dir,
  )
  scripted = torch.jit.script(wrapper)

  buf = io.BytesIO()
  torch.jit.save(scripted, buf)
  with open(model_output, 'wb') as f:
    f.write(buf.getvalue())

  with open(model_class_output, 'w') as f:
    f.write(model_class.__name__)

  if export_weights is not None:
    from safetensors.torch import save_file
    model = model_class()
    save_file(dict(model.state_dict()), export_weights)

  if extract_config is not None:
    config_json, record_classes, converters = _extract_config(
      plan, model_class, forward_bindings, loss_bindings, preprocess_info,
    )
    config_json["model_class"] = model_class.__name__

    if converters:
      output_dir = os.path.dirname(model_output)
      _compile_converters(plan, converters, record_classes, output_dir)

    with open(extract_config, 'w') as f:
      json.dump(config_json, f, indent=2)
