"""IFED plan compiler — transforms plan.py into TorchScript artifacts."""

from ifed_compiler.plan import _load_plan, _find_local_packages, detect

def compile_plan(*sources: str, output_dir: str):
  import io
  import json
  import os
  import pathlib
  import shutil
  import torch

  from ifed_compiler.analyze import analyze
  from ifed_compiler.extract import extract_server
  from ifed_compiler.transpile import transpile

  first = os.path.realpath(sources[0])
  plan_dir = os.path.dirname(first) if os.path.isfile(first) else first

  output_dir = os.path.realpath(output_dir)
  shutil.rmtree(output_dir, ignore_errors=True)
  agent_dir = os.path.join(output_dir, "agent")
  server_dir = os.path.join(output_dir, "server")
  work_dir = os.path.join(output_dir, "work")
  for d in (agent_dir, server_dir, work_dir):
    os.makedirs(d, exist_ok=True)

  for f in pathlib.Path(plan_dir).iterdir():
    if f.is_file() and f.suffix != ".py" and not f.name.startswith("_"):
      dst = os.path.join(work_dir, f.name)
      if os.path.islink(dst):
        os.unlink(dst)
      os.symlink(str(f.resolve()), dst)

  for _, src_dir in _find_local_packages(plan_dir):
    for entry in pathlib.Path(src_dir).iterdir():
      if entry.is_dir() and not entry.name.startswith(("_", ".")):
        dst = os.path.join(work_dir, entry.name)
        if not os.path.exists(dst):
          os.symlink(str(entry.resolve()), dst)

  extract_server(*sources, output_dir=server_dir)
  analysis = analyze(*sources)
  wrapper = transpile(*sources, analysis=analysis, compile_dir=work_dir)
  try:
    scripted = torch.jit.script(wrapper)
  except RuntimeError as e:
    msg = str(e).replace(work_dir + os.sep, plan_dir + os.sep)
    raise RuntimeError(msg) from None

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

  loaded, _ = _load_plan(*sources)
  model_class = detect(loaded)
  init_fn = None
  for mod in loaded:
    fn = getattr(mod, 'init', None)
    if callable(fn):
      init_fn = fn
      break
  if init_fn is not None:
    state = init_fn(model_class())
    init_state_path = os.path.join(output_dir, "init_state.pt")
    _save_init_state(state, init_state_path, loaded)
    print(f"Output init state: {init_state_path}")

  print("Compilation successful!")


# todo: deduplicate with ifed_server.state._make_wrapper_class — extract to shared package
def _save_init_state(state, path, loaded_modules):
  import importlib.util
  import inspect
  import sys
  import tempfile
  import textwrap
  import torch

  cls_name = type(state).__name__
  nt_sources = []
  seen = set()
  for mod in loaded_modules:
    for name in dir(mod):
      obj = getattr(mod, name, None)
      if (isinstance(obj, type) and issubclass(obj, tuple)
          and hasattr(obj, '_fields') and id(obj) not in seen):
        seen.add(id(obj))
        try:
          nt_sources.append(textwrap.dedent(inspect.getsource(obj)))
        except (OSError, TypeError):
          pass

  preamble = (
    "import torch\nimport torch.nn as nn\n"
    "from typing import Dict, NamedTuple, List, Optional, Tuple\n\n"
  )
  body = (
    f"class _StateWrapper(nn.Module):\n"
    f"    state: {cls_name}\n"
    f"    def __init__(self, state: {cls_name}):\n"
    f"        super().__init__()\n"
    f"        self.state = state\n"
    f"    @torch.jit.export\n"
    f"    def get_state(self) -> {cls_name}:\n"
    f"        return self.state\n"
  )
  source = preamble + "\n\n".join(nt_sources) + "\n\n" + body

  with tempfile.NamedTemporaryFile(mode='w', suffix='.py', delete=False) as f:
    f.write(source)
    tmp_py = f.name
  import os as _os
  mod_name = f"_ifed_init_wrapper_{id(state)}"
  try:
    spec = importlib.util.spec_from_file_location(mod_name, tmp_py)
    mod = importlib.util.module_from_spec(spec)
    sys.modules[mod_name] = mod
    spec.loader.exec_module(mod)
    wrapper = torch.jit.script(mod._StateWrapper(state))
    torch.jit.save(wrapper, path)
  finally:
    _os.unlink(tmp_py)
    sys.modules.pop(mod_name, None)
