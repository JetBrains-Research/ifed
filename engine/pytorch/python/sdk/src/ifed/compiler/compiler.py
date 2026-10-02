"""Compiles a plan into the artifacts a task uploads."""

import contextlib
import io
import json
import os
import shutil

from ifed._torchscript import save as jit_save, script as jit_script
from ifed.agent_schema import _bind_agent_schema, _resolve_agent_schema

CALLBACK_NAMES = ("prepare", "aggregate", "finalize")


class CompileResult:
  def __init__(self, model_pt: str, config_json: str, server_dir: str, init_state: str | None):
    self.model_pt = model_pt
    self.config_json = config_json
    self.server_dir = server_dir
    self.init_state = init_state


@contextlib.contextmanager
def _in(directory: str | None):
  """Run with the directory the plan reads from as the working directory.

  A plan reads its own files with plain relative paths -- in the model's ``__init__``, in
  ``init()``, in a callback -- and it is compiled wherever it happens to live, so the
  directory is declared rather than inferred. Restored on exit: a caller compiling twice in
  one process must not inherit the first plan's location.
  """
  if directory is None:
    yield
    return
  previous = os.getcwd()
  os.chdir(directory)
  try:
    yield
  finally:
    os.chdir(previous)


class Compiler:
  """Knows only where things go; what to compile is given per call."""

  def __init__(self, *, output_dir: str, input_dir: str | None = None, verify: bool = True):
    self.output_dir = os.path.realpath(output_dir)
    self.verify = verify
    # the one directory the compile stands in, so every callback resolves a relative path
    # against the same place; None compiles where the caller stands
    self.input_dir = os.path.realpath(input_dir) if input_dir else None

  def compile(
    self, *, model, init=None, init_state=None, prepare=None, aggregate=None, finalize=None,
    agent_schema=None,
  ) -> CompileResult:
    """``init_state`` is a state already computed; ``init`` is the callback that computes one.

    A ``Plan`` runs its ``init`` once and hands the state over, so the same value reaches the
    task and the caller; a plan read off disk is only a set of functions, so it hands the
    callback. Given both, the state wins.
    """
    from ifed._callbacks import resolve as resolve_callbacks
    from ifed._serverplan import CALLBACKS_NAME, dryrun, dump as dump_callbacks
    from ifed.compiler.analyze import analyze
    from ifed.compiler.codec import CODEC_NAME, build as build_codec
    from ifed.compiler.transpile import transpile

    agent_dir = os.path.join(self.output_dir, "agent")
    server_dir = os.path.join(self.output_dir, "server")
    shutil.rmtree(self.output_dir, ignore_errors=True)
    for d in (agent_dir, server_dir):
      os.makedirs(d, exist_ok=True)

    with _in(self.input_dir):
      callbacks = resolve_callbacks([], prepare=prepare, aggregate=aggregate, finalize=finalize)
      if callbacks:
        schema = _resolve_agent_schema(model, callbacks["aggregate"], agent_schema)
        if getattr(callbacks["aggregate"], "_ifed_agent_schema", None) is not schema:
          callbacks["aggregate"] = _bind_agent_schema(callbacks["aggregate"], schema)
        bundle = os.path.join(server_dir, CALLBACKS_NAME)
        dump_callbacks(callbacks, bundle)
        # dump already rejected a call-time SDK import in a callback body; this proves the
        # same for helpers it calls, before the bundle is ever uploaded.
        if self.verify:
          dryrun(bundle)
      build_codec(model, os.path.join(server_dir, CODEC_NAME))

      analysis = analyze(model)
      scripted = jit_script(transpile(model, analysis=analysis))
      from ifed.compiler.diagnostics import prepare as prepare_diagnostics
      analysis.config_json["diagnostics"] = prepare_diagnostics(scripted, self.input_dir)
      from ifed.compiler.device_compatibility import describe
      analysis.config_json["deviceCompatibility"] = describe(scripted)
      buf = io.BytesIO()
      jit_save(scripted, buf)
      model_pt = os.path.join(agent_dir, "model.pt")
      with open(model_pt, "wb") as f:
        f.write(buf.getvalue())

      config_json = os.path.join(agent_dir, "config.json")
      with open(config_json, "w") as f:
        json.dump(analysis.config_json, f, indent=2)

      state = init_state
      if state is None and init is not None:
        state = init()
      state_path = None
      if state is not None:
        state_path = os.path.join(self.output_dir, "init_state.pt")
        _save_init_state(state, state_path)

    return CompileResult(model_pt, config_json, server_dir, state_path)


def _save_init_state(state, path):
  """Scripted archive: the agent may be handed this state directly."""
  from ifed.compiler.codec import save_state

  save_state(state, path)
