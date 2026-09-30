"""Duck-typing helpers that replace ``from ifed import ...`` in the compiler."""


def is_dataset_meta(cls) -> bool:
  return getattr(cls, "_ifed_dataset", False) is True


def validate_federate_config(config) -> None:
  if not hasattr(config, "flow"):
    raise ValueError(f"FederateConfig missing 'flow' attribute; got {type(config).__name__}")
  if not hasattr(config, "batch_size"):
    raise ValueError(f"FederateConfig missing 'batch_size' attribute; got {type(config).__name__}")
  flow = config.flow
  if not hasattr(flow, "_to_json") or not callable(flow._to_json):
    raise ValueError(f"FederateConfig.flow missing '_to_json()' method; got {type(flow).__name__}")


def is_eval_context(cls) -> bool:
  return (
    isinstance(cls, type)
    and getattr(cls, "__name__", None) == "EvalContext"
    and issubclass(cls, tuple)
    and getattr(cls, "_fields", ())[:2] == ("stage", "epoch")
  )


def is_flow_train(flow) -> bool:
  return type(flow).__qualname__ == "Flow.Train"


def is_flow_evaluate(flow) -> bool:
  return type(flow).__qualname__ == "Flow.Evaluate"


def is_flow_collect(flow) -> bool:
  return type(flow).__qualname__ == "Flow.Collect"


def validate_agent_state_class(cls) -> None:
  if not (isinstance(cls, type) and issubclass(cls, tuple) and hasattr(cls, "_fields")):
    raise ValueError(
      f"State class '{getattr(cls, '__name__', cls)}' must be a NamedTuple "
      f"(typed via `class State(NamedTuple): ...`). The framework "
      f"constructs new instances during aggregation, which requires a "
      f"NamedTuple shape."
    )
