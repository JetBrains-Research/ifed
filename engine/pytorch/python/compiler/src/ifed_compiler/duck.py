"""Duck-typing helpers that replace ``from ifed import ...`` in the compiler."""


def is_dataset_meta(cls) -> bool:
  """Check if cls is a _DatasetMeta metaclass instance."""
  return type(cls).__name__ == "_DatasetMeta"


def is_dataset_class(cls) -> bool:
  """Check if cls is a Dataset subclass with field introspection."""
  return is_dataset_meta(cls) and hasattr(cls, "_get_fields") and callable(cls._get_fields)


def is_field_descriptor(obj) -> bool:
  """Check if obj is a Field descriptor."""
  return type(obj).__name__ == "Field"


def is_state_descriptor(obj) -> bool:
  """Check if obj is a State descriptor."""
  return type(obj).__name__ == "State"


def validate_federate_config(config) -> None:
  """Validate that config looks like a FederateConfig. Raises ValueError if not."""
  if not hasattr(config, "flow"):
    raise ValueError(f"FederateConfig missing 'flow' attribute; got {type(config).__name__}")
  if not hasattr(config, "batch_size"):
    raise ValueError(f"FederateConfig missing 'batch_size' attribute; got {type(config).__name__}")
  flow = config.flow
  if not hasattr(flow, "_to_json") or not callable(flow._to_json):
    raise ValueError(f"FederateConfig.flow missing '_to_json()' method; got {type(flow).__name__}")


def is_flow_train(flow) -> bool:
  """Check if flow is a Flow.Train instance."""
  return type(flow).__qualname__ == "Flow.Train"


def is_flow_evaluate(flow) -> bool:
  """Check if flow is a Flow.Evaluate instance."""
  return type(flow).__qualname__ == "Flow.Evaluate"


def validate_flow(flow) -> None:
  """Validate flow configuration."""
  if is_flow_evaluate(flow):
    return
  if is_flow_train(flow):
    if getattr(flow, "optimizer", None) is None and getattr(flow, "local_epochs", 1) != 1:
      raise ValueError(
        "Flow.Train(optimizer=None) (FedSGD) requires local_epochs == 1; "
        f"gradient accumulation across epochs without an optimizer.step() is "
        f"meaningless (got local_epochs={flow.local_epochs})."
      )
    evaluate = getattr(flow, "evaluate", None)
    if evaluate is not None:
      dataset_frac = getattr(evaluate, "dataset_frac", None)
      if dataset_frac is None or not (0.0 < dataset_frac < 1.0):
        raise ValueError(
          f"Flow.Train.Evaluate.dataset_frac must be in (0, 1); got {dataset_frac}."
        )
      stage = getattr(evaluate, "stage", None)
      stage_int = int(stage) if stage is not None else 0
      if stage_int < 1 or stage_int > 7:
        raise ValueError(
          f"Flow.Train.Evaluate.stage must be a bitmask in 1..7; got {stage_int}."
        )
    return
  raise ValueError(f"Unknown flow type: {type(flow).__qualname__}")


def validate_agent_state_class(cls) -> None:
  """Validate that cls is a NamedTuple suitable for agent state."""
  if not (isinstance(cls, type) and issubclass(cls, tuple) and hasattr(cls, "_fields")):
    raise ValueError(
      f"State class '{getattr(cls, '__name__', cls)}' must be a NamedTuple "
      f"(typed via `class State(NamedTuple): ...`). The framework "
      f"constructs new instances during aggregation, which requires a "
      f"NamedTuple shape."
    )
