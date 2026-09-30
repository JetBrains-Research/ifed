"""Phase 2: validate the plan and extract its config."""

from ifed.compiler.duck import is_flow_collect, is_flow_train
from ifed.compiler.plan import (
  _extract_config,
  _inspect_source,
  _prepare_load_dump_methods,
  _prepare_loss_method,
  _reject_reserved_method_names,
  _validate_collect_flow,
  _validate_evaluate_method,
  _validate_federate_config,
)
from ifed.compiler.symbols import AnalysisResult


def analyze(model_class) -> AnalysisResult:
  _reject_reserved_method_names(model_class)
  _prepare_load_dump_methods(model_class)
  config = _validate_federate_config(model_class)

  if is_flow_collect(config.flow):
    _validate_collect_flow(model_class)
    evaluate_present = False
  else:
    if is_flow_train(config.flow):
      _prepare_loss_method(model_class)
    evaluate_present = _validate_evaluate_method(model_class, config)

  config_json = _extract_config(config, _inspect_source(model_class))
  config_json["model_class"] = model_class.__name__

  return AnalysisResult(config_json=config_json, evaluate_present=evaluate_present)
