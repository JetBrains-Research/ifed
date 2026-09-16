"""Shared test helpers used across this suite."""

from typing import List

import torch

from ifed_agent_abi import get_library

get_library()


def string_column(values: List[str]) -> "torch.classes.ifed.StringColumn":
  encoded = [v.encode("utf-8") for v in values]
  offsets = [0]
  for b in encoded:
    offsets.append(offsets[-1] + len(b))
  flat = b"".join(encoded)
  data = (
    torch.frombuffer(bytearray(flat), dtype=torch.uint8).clone()
    if flat else torch.empty(0, dtype=torch.uint8)
  )
  return torch.classes.ifed.StringColumn.from_raw(torch.tensor(offsets, dtype=torch.int64), data)
