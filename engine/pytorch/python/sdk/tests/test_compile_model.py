"""Compiling a plan that lives in an installed package, with no plan directory."""

import os
import sys

import pytest

from ifed.compiler import Compiler

FIXTURE = os.path.join(os.path.dirname(__file__), "fixtures", "libplan")


@pytest.fixture(scope="module")
def lib():
  sys.path.insert(0, FIXTURE)
  try:
    import mylib

    yield mylib
  finally:
    sys.path.remove(FIXTURE)


@pytest.fixture(scope="module")
def compiled(lib, tmp_path_factory):
  out = tmp_path_factory.mktemp("libplan-out")
  # A directory unrelated to the plan: nothing may be inferred from the working directory.
  previous = os.getcwd()
  os.chdir(os.path.dirname(out))
  try:
    return out, Compiler(output_dir=str(out)).compile(
      model=lib.Tiny, init=lib.init,
      prepare=lib.prepare, aggregate=lib.aggregate, finalize=lib.finalize,
    )
  finally:
    os.chdir(previous)


def test_agent_bundle_is_written(compiled):
  out, result = compiled
  assert os.path.getsize(result.model_pt) > 0
  assert os.path.getsize(result.config_json) > 0


def test_server_bundle_is_written(compiled):
  _, result = compiled
  assert sorted(os.listdir(result.server_dir)) == ["callbacks.pkl", "state_codec.pt"]


def test_init_state_is_written(compiled):
  _, result = compiled
  assert result.init_state and os.path.getsize(result.init_state) > 0


def test_compile_leaves_the_working_directory_alone(lib, tmp_path):
  before = os.getcwd()
  Compiler(output_dir=str(tmp_path / "out")).compile(model=lib.Tiny)
  assert os.getcwd() == before


def test_annotation_from_another_top_level_package_is_imported(lib, tmp_path):
  """`rescale(self, data: Xs, k: Knob)` names otherlib, which the model's own import of
  mylib does not bind: the generated entry has to import it itself."""
  Compiler(output_dir=str(tmp_path / "out")).compile(model=lib.Tiny)


def test_generic_annotations_import_plan_and_foreign_types(lib, compiled):
  import torch
  from otherlib import Knob

  _, result = compiled
  model = torch.jit.load(result.model_pt)
  data = torch.classes.ifed.Dataset.create(
    {"x": torch.tensor([2.0]), "y": torch.tensor([1.0])}, {}, {}, [],
  )
  torch.testing.assert_close(model.rescale_optional_entry(data, None), torch.tensor([2.0]))
  torch.testing.assert_close(
    model.rescale_optional_entry(data, lib.model.LocalKnob(3.0)), torch.tensor([6.0]),
  )
  pair = model.nested_knobs_entry(data, {"pair": [(lib.model.LocalKnob(3.0), Knob(4.0))]})
  assert pair[0].scale == 3.0
  assert pair[1].scale == 4.0


@pytest.mark.parametrize("dynamic", [False, True])
def test_an_unpublished_model_compiles_and_loads(lib, tmp_path, dynamic):
  import torch

  if dynamic:
    model = type("anonymous-model", (lib.Tiny,), {"__module__": __name__})
  else:
    class LocalModel(lib.Tiny):
      pass

    model = LocalModel
  assert not hasattr(sys.modules[model.__module__], model.__name__)

  compiled = Compiler(output_dir=str(tmp_path / "out")).compile(model=model)
  loaded = torch.jit.load(compiled.model_pt)
  data = torch.classes.ifed.Dataset.create(
    {"x": torch.tensor([1.0]), "y": torch.tensor([2.0])}, {}, {}, [],
  )
  rows = loaded.source_entry(data)
  assert set(rows) == {"x", "y"}
  assert loaded(rows).shape == (1,)


def test_path_mode_restores_the_process_state(tmp_path):
  """Directory mode has to chdir and extend sys.path to import a plan, but a second
  compile in the same process must not inherit the first plan's location."""
  from ifed.compiler import compile_plan

  plan_dir = os.path.join(os.path.dirname(__file__), "fixtures", "split_namedtuple")
  before_cwd, before_path = os.getcwd(), list(sys.path)
  compile_plan(plan_dir, output_dir=str(tmp_path / "out"))
  assert os.getcwd() == before_cwd
  assert sys.path == before_path


def test_dryrun_catches_a_call_time_import_inside_a_helper(lib, tmp_path):
  """`dump`'s bytecode scan only sees the callback's own body, so an import one frame
  down reaches the executor and fails there. The dry-run is what closes that gap."""
  import sneaky

  from ifed.compiler import Compiler

  def compile_to(sub, verify):
    Compiler(output_dir=str(tmp_path / sub), verify=verify).compile(
      model=sneaky.Tiny, prepare=sneaky.prepare,
      aggregate=sneaky.aggregate, finalize=sneaky.finalize,
    )

  compile_to("unchecked", False)
  with pytest.raises(ValueError, match="fails when run without"):
    compile_to("checked", True)


@pytest.mark.parametrize("explicit", [False, True])
def test_compiler_carries_handwritten_agent_schema(lib, tmp_path, explicit):
  from typing import get_type_hints

  import torch
  from ifed import AgentSchema
  from ifed_server_abi import ServerAbi

  state_type = get_type_hints(lib.Tiny.dump)["return"]
  params = {"fc.weight": ((1, 1), torch.float32), "fc.bias": ((1,), torch.float32)}
  schema = AgentSchema(state_type, params=params) if explicit else None
  compiled = Compiler(output_dir=str(tmp_path / "out")).compile(
    model=lib.Tiny, init=lib.init, prepare=lib.prepare, aggregate=lib.aggregate,
    finalize=lib.finalize, agent_schema=schema,
  )
  adapter = ServerAbi(os.path.join(compiled.server_dir, "callbacks.pkl")).phases["aggregate"]
  assert adapter.agent_schema is adapter.callback._ifed_agent_schema
  assert adapter.agent_schema.state_type.__annotations__ == state_type.__annotations__
  assert adapter.agent_schema.params == (params if explicit else None)
  assert adapter.agent_schema.metrics == {}


def test_compiler_rejects_an_explicit_schema_with_the_wrong_state_type(lib, tmp_path):
  from ifed import AgentSchema, ServerState

  with pytest.raises(ValueError, match="Agent state types disagree"):
    Compiler(output_dir=str(tmp_path / "out")).compile(
      model=lib.Tiny, prepare=lib.prepare, aggregate=lib.aggregate,
      finalize=lib.finalize, agent_schema=AgentSchema(ServerState),
    )
