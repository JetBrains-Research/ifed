"""Validate public model tensor metadata against the requested execution backend."""

import json

MPS_DTYPES = frozenset({"float16", "bfloat16", "float32", "complex64",
                        "int8", "int16", "int32", "int64", "uint8", "bool"})
CUDA_DTYPES = MPS_DTYPES | {"float64", "complex128", "complex32"}


def describe(model):
  return [{"kind": kind, "name": name, "dtype": str(tensor.dtype).removeprefix("torch.")}
          for kind, tensors in (("MODEL_PARAMETER", model.named_parameters()),
                                ("MODEL_BUFFER", model.named_buffers()))
          for name, tensor in tensors]


def validate(config, device):
  if device == "cpu" or config.get("flow", {}).get("kind") == "collect":
    return
  supported = CUDA_DTYPES if device == "cuda" else MPS_DTYPES | {"float64"}
  incompatible = [field for field in config.get("deviceCompatibility", []) if field["dtype"] not in supported]
  if incompatible:
    target = "the common CUDA/MPS dtype set" if device == "gpu" else device.upper()
    fields = "; ".join(f'{field["kind"].removeprefix("MODEL_").lower()} {field["name"]!r}: {field["dtype"]}'
                       for field in incompatible[:8])
    raise ValueError(f"Model tensor dtype is unsupported by {target}: {fields}.")


def validate_local(config_path, device):
  with open(config_path, encoding="utf-8") as handle:
    validate(json.load(handle), device)
