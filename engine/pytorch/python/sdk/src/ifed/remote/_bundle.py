"""Zips the compiled plan into the two bundles PlanBundle.kt reads back."""

import os
import zipfile

CALLBACKS_PKL = "callbacks.pkl"
MODEL_PT = "model.pt"
CONFIG_JSON = "config.json"


def agent_bundle(model_pt: str, config_json: str, target: str) -> str:
  """Exactly ``model.pt`` and ``config.json``, at the zip root."""
  with zipfile.ZipFile(target, "w", zipfile.ZIP_DEFLATED) as bundle:
    bundle.write(model_pt, MODEL_PT)
    bundle.write(config_json, CONFIG_JSON)
  return target


def server_bundle(server_dir: str, target: str) -> str:
  """Flat: every regular file in the compiler's server dir, stored under its basename."""
  names = sorted(
    name for name in os.listdir(server_dir)
    if os.path.isfile(os.path.join(server_dir, name))
  )
  if CALLBACKS_PKL not in names:
    raise ValueError(
      f"Compiled server plan has no {CALLBACKS_PKL}: the plan defines none of prepare(), "
      f"aggregate(), finalize(). Define all three and re-run."
    )
  with zipfile.ZipFile(target, "w", zipfile.ZIP_DEFLATED) as bundle:
    for name in names:
      bundle.write(os.path.join(server_dir, name), name)
  return target
