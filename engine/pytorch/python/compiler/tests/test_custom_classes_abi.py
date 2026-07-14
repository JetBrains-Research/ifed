import json
import os

import pytest
import torch

# native-lane guard: RED (not skip) when IFED_REQUIRE_NATIVE_GUARDS is set, else skip off the native lane
try:
  from ifed_native import get_library
  get_library()
except Exception as exc:  # noqa: BLE001
  if os.environ.get("IFED_REQUIRE_NATIVE_GUARDS", "") not in ("", "0", "false", "False"):
    raise RuntimeError(f"IFED_REQUIRE_NATIVE_GUARDS set but ifed native bridge unavailable: {exc}")
  pytest.skip(f"ifed native bridge unavailable: {exc}", allow_module_level=True)

_HERE = os.path.dirname(os.path.abspath(__file__))
# tests/ -> compiler/ -> python/ -> pytorch/ -> engine/ -> repo root
_MANIFEST = os.path.normpath(os.path.join(_HERE, "../../../../../engine/pytorch/contract/custom_classes.json"))
_IFED = "classes.ifed."


def _registered():
  return sorted(str(s) for s in torch._C._jit_get_custom_class_schemas() if _IFED in str(s))


# The compiler emits calls into torch.classes.ifed.* inside model.pt; a released agent that no longer
# registers a referenced class/method/signature fails at torch::jit::load. Any change here is a MAJOR.
def test_registered_abi_matches_the_manifest():
  with open(_MANIFEST, encoding="utf-8") as f:
    authored = json.load(f)["schemas"]
  registered = _registered()
  assert registered == authored, (
    "torch.classes.ifed.* ABI differs from engine/pytorch/contract/custom_classes.json.\n"
    f"only registered: {sorted(set(registered) - set(authored))}\n"
    f"only authored:   {sorted(set(authored) - set(registered))}\n"
    "For a real ABI change, re-run `make -C engine/pytorch/python update-abi`, "
    "then :engine:pytorch:common:updateContract, and bump engine/pytorch/contract/VERSION."
  )
