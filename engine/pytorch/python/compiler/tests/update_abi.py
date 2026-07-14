"""Re-baseline engine/pytorch/contract/custom_classes.json from the live torch registry."""

import json
import os

from ifed_native import get_library

get_library()
import torch  # noqa: E402  the bridge must load before the registry is populated

_HERE = os.path.dirname(os.path.abspath(__file__))
_MANIFEST = os.path.normpath(os.path.join(_HERE, "../../../../../engine/pytorch/contract/custom_classes.json"))
_IFED = "classes.ifed."


def main() -> None:
  with open(_MANIFEST, encoding="utf-8") as f:
    abi_major = json.load(f)["abi_major"]
  schemas = sorted(str(s) for s in torch._C._jit_get_custom_class_schemas() if _IFED in str(s))
  if not schemas:
    raise SystemExit("no torch.classes.ifed.* schemas registered; run `make build-native` first")
  with open(_MANIFEST, "w", encoding="utf-8") as f:
    json.dump({"abi_major": abi_major, "schemas": schemas}, f, indent=2, ensure_ascii=False)
    f.write("\n")
  print(f"pinned {len(schemas)} schemas; abi_major={abi_major}")
  print("now run ./gradlew :engine:pytorch:common:updateContract, and bump VERSION for a real ABI change")


if __name__ == "__main__":
  main()
