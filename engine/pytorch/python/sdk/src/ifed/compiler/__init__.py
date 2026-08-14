"""IFED plan compiler — transforms plan.py into TorchScript artifacts."""

from ifed.compiler.plan import _load_plan, detect

def compile_plan(
  *sources: str,
  output_dir: str,
  seed_dir: str | None = None,
  prepare=None,
  aggregate=None,
  finalize=None,
):
  import io
  import json
  import os
  import pathlib
  import shutil
  import torch

  from ifed._callbacks import resolve as resolve_callbacks
  from ifed._serverplan import CALLBACKS_NAME, dump as dump_callbacks
  from ifed.compiler.analyze import analyze
  from ifed.compiler.codec import CODEC_NAME, build as build_codec
  from ifed.compiler.transpile import transpile

  output_dir = os.path.realpath(output_dir)
  loaded, plan_dir = _load_plan(*sources)
  model_class = detect(loaded)

  shutil.rmtree(output_dir, ignore_errors=True)
  agent_dir = os.path.join(output_dir, "agent")
  server_dir = os.path.join(output_dir, "server")
  for d in (agent_dir, server_dir):
    os.makedirs(d, exist_ok=True)

  callbacks = resolve_callbacks(loaded, prepare=prepare, aggregate=aggregate, finalize=finalize)
  if callbacks:
    dump_callbacks(callbacks, os.path.join(server_dir, CALLBACKS_NAME))
  build_codec(model_class, os.path.join(server_dir, CODEC_NAME))
  analysis = analyze(loaded, plan_dir, model_class)
  entry = transpile(model_class, analysis=analysis)
  scripted = torch.jit.script(entry)

  buf = io.BytesIO()
  torch.jit.save(scripted, buf)
  output_model_path = os.path.join(agent_dir, "model.pt")
  with open(output_model_path, 'wb') as f:
    f.write(buf.getvalue())

  output_config_path = os.path.join(agent_dir, "config.json")
  with open(output_config_path, 'w') as f:
    json.dump(analysis.config_json, f, indent=2)

  print(f"Output model path: {output_model_path}")
  print(f"Output config path: {output_config_path}")

  init_fn = None
  for mod in loaded:
    fn = getattr(mod, 'init', None)
    if callable(fn):
      init_fn = fn
      break
  if init_fn is not None:
    state = init_fn(pathlib.Path(seed_dir) if seed_dir else None)
    init_state_path = os.path.join(output_dir, "init_state.pt")
    _save_init_state(state, init_state_path)
    print(f"Output init state: {init_state_path}")

  print("Compilation successful!")


def _save_init_state(state, path):
  """Scripted archive: the agent may be handed this state directly."""
  from ifed.compiler.codec import save_state

  save_state(state, path)
