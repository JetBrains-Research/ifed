import argparse
import ast
import inspect
from pathlib import Path

import pytest

import ifed
from ifed import cli, task


@pytest.fixture(autouse=True)
def clean_environment(monkeypatch):
  monkeypatch.delenv("IFED_SERVER", raising=False)
  monkeypatch.delenv("IFED_POPULATION", raising=False)


def test_groups_forward_directly_to_the_existing_signatures():
  parser = argparse.ArgumentParser()
  parser.add_argument("--optimizer", default="adamw")
  parser.add_argument("--output", default="model.pt")
  args = cli.parse_args(parser, ["--server", "https://ifed.example.org", "--iterations", "10", "--progress", "false", "--no-cancel-on-exit"])
  assert vars(args).keys() == {"optimizer", "output", "ifed"}
  assert args.optimizer == "adamw" and args.output == "model.pt"
  store = ifed.FederatedDatastore(**args.ifed.datastore)
  assert store.cardinality == 1 and store.server == "https://ifed.example.org"
  assert args.ifed.submit["iterations"] == 10
  assert "iterations" not in args.ifed.session
  assert args.ifed.submit["progress"] is False
  assert args.ifed.session["cancel_on_exit"] is False
  inspect.signature(ifed.submit).bind(object(), store, **args.ifed.submit)
  inspect.signature(ifed.session).bind(object(), store, **args.ifed.session)
  args.ifed.submit["progress"] = True
  assert args.ifed.session["progress"] is False


def test_gpu_backend_option_reaches_sdk_datastore():
  args = cli.parse_args(argv=["--server", "https://ifed.example.org", "--gpu-device", "cuda"])
  assert ifed.FederatedDatastore(**args.ifed.datastore).gpu_device == "cuda"


def test_attributes_and_mapping_entries_stay_in_sync():
  args = cli.parse_args(argv=[])
  for group in (args.ifed.datastore, args.ifed.submit, args.ifed.session):
    for key, value in group.items():
      assert getattr(group, key) == value
    assert not hasattr(group, "missing")
    with pytest.raises(AttributeError):
      del group.missing
  args.ifed.datastore.server = "https://staging.example.org"
  assert ifed.FederatedDatastore(**args.ifed.datastore).server == "https://staging.example.org"
  args.ifed.submit.cancel_on_exit = False
  assert args.ifed.submit["cancel_on_exit"] is False
  assert args.ifed.session.cancel_on_exit is True
  args.ifed.session["keep"] = True
  assert args.ifed.session.keep is True
  del args.ifed.submit.keep
  assert "keep" not in args.ifed.submit
  assert not hasattr(args.ifed.submit, "keep")


@pytest.mark.parametrize("value,expected", [("auto", "auto"), ("true", True), ("false", False)])
def test_progress_cli_values(value, expected):
  args = cli.parse_args(argv=["--progress", value])
  assert args.ifed.submit.progress == expected
  assert type(args.ifed.submit.progress) is type(expected)


def test_completion_stub_matches_sdk_parameters():
  stub = ast.parse(Path(cli.__file__).with_suffix(".pyi").read_text())
  classes = {node.name: node for node in stub.body if isinstance(node, ast.ClassDef)}

  def fields(name):
    node = classes[name]
    result = {}
    for base in node.bases:
      if isinstance(base, ast.Name) and base.id in classes:
        result.update(fields(base.id))
    for field in node.body:
      if isinstance(field, ast.AnnAssign):
        result[field.target.id] = eval(compile(ast.Expression(field.annotation), "cli.pyi", "eval"), vars(task))
    return result

  for name, target in (("_DatastoreOptions", task.FederatedDatastore),
                       ("_SubmitOptions", task.submit), ("_SessionOptions", task.session)):
    expected = {name: parameter.annotation for name, parameter in inspect.signature(target).parameters.items()
                if parameter.kind is inspect.Parameter.KEYWORD_ONLY}
    if name == "_DatastoreOptions":
      expected["server"] = str | None
    assert fields(name) == expected


def test_defaults_environment_and_cli_precedence(monkeypatch):
  monkeypatch.setenv("IFED_SERVER", "https://staging.example.org")
  monkeypatch.setenv("IFED_POPULATION", "/environment")
  parser = argparse.ArgumentParser()
  parser.set_defaults(server="local", population="/code", iterations=3, cardinality=4)
  args = cli.parse_args(parser, ["--population", "/cli", "--iterations", "5"])
  assert args.ifed.datastore["server"] == "https://staging.example.org"
  assert args.ifed.datastore["population"] == "/cli"
  assert args.ifed.datastore["cardinality"] == 4
  assert args.ifed.submit["iterations"] == 5
  explicit = cli.parse_args(argv=["--server", "https://explicit.example.org"])
  assert explicit.ifed.datastore.server == "https://explicit.example.org"


def test_future_typed_sdk_parameter_is_discovered(monkeypatch):
  signature = inspect.signature(task.submit)
  parameter = inspect.Parameter("timeout", inspect.Parameter.KEYWORD_ONLY, default=None, annotation=float | None)
  monkeypatch.setattr(task.submit, "__signature__", signature.replace(parameters=[*signature.parameters.values(), parameter]), raising=False)
  args = cli.parse_args(argv=["--timeout", "2.5"])
  assert args.ifed.submit["timeout"] == 2.5
  assert "timeout" not in args.ifed.datastore
  assert "timeout" not in args.ifed.session


@pytest.mark.parametrize("kind", [inspect.Parameter.POSITIONAL_ONLY, inspect.Parameter.POSITIONAL_OR_KEYWORD])
def test_new_positional_inputs_do_not_become_cli_options(monkeypatch, kind):
  signature = inspect.signature(task.submit)
  parameter = inspect.Parameter("inputs", kind, annotation=str)
  monkeypatch.setattr(task.submit, "__signature__", signature.replace(parameters=[parameter, *signature.parameters.values()]), raising=False)
  args = cli.parse_args(argv=[])
  assert "inputs" not in args.ifed.submit
  with pytest.raises(SystemExit) as error:
    cli.parse_args(argv=["--inputs", "data"])
  assert error.value.code == 2


def test_dataset_objects_and_list_filters():
  args = cli.parse_args(argv=[
    "--server", "https://ifed.example.org",
    "--datasets", '{"name":"Flowers","alias":"Iris","min_count":10,"slice":100,"version":"1.*"}',
    '{"name":"Other"}', "--engine-version", "3.*", "4.*",
    "--platform", "linux", "macos", "--arch", "amd64", "aarch64", "--no-gpu",
  ])
  store = ifed.FederatedDatastore(**args.ifed.datastore)
  assert store.datasets == [ifed.FederatedDataset("Flowers", min_count=10, slice=100, version="1.*", alias="Iris"),
                            ifed.FederatedDataset("Other")]
  assert store.engine_version == ["3.*", "4.*"]
  assert store.platform == ["linux", "macos"]
  assert store.arch == ["amd64", "aarch64"]
  assert store.gpu is False


@pytest.mark.parametrize("configure", [
  lambda p: p.add_argument("--ifed"),
  lambda p: p.add_argument("ifed"),
  lambda p: p.add_argument("--other", dest="ifed"),
  lambda p: p.add_argument("--ifed", dest="other"),
  lambda p: p.set_defaults(ifed={}),
])
def test_ifed_namespace_is_reserved(configure):
  parser = argparse.ArgumentParser()
  configure(parser)
  with pytest.raises(ValueError, match="reserved"):
    cli.parse_args(parser, [])


def test_sdk_destination_cannot_be_shadowed():
  parser = argparse.ArgumentParser()
  parser.add_argument("--count", dest="iterations")
  with pytest.raises(ValueError, match="set_defaults"):
    cli.parse_args(parser, [])


@pytest.mark.parametrize("flag", ["--server", "--no-gpu"])
def test_sdk_flags_cannot_be_overridden_by_conflict_resolution(flag):
  parser = argparse.ArgumentParser(conflict_handler="resolve")
  parser.add_argument(flag, dest="custom")
  with pytest.raises(ValueError, match="conflicts"):
    cli.parse_args(parser, [])


@pytest.mark.parametrize("argv", [
  ["--unknown"], ["--iterations", "0"], ["--cardinality", "0"], ["--assign-delta", "-1"],
  ["--metrics-project", "demo"], ["--device", "gpu"], ["--progress", "maybe"],
  ["--server", "https://staging.example.org", "--device", "cpu"], ["--server", "local", "--gpu"],
  ["--server", "local", "--attach-to", "task"], ["--server", "local", "--population", "/hive"],
  ["--datasets", "[]"], ["--datasets", "broken"], ["--datasets", '{"name":"Iris","unknown":1}'],
  ["--datasets", '{"name":"Iris","min_count":true}'], ["--datasets", '{"name":"Iris","slice":1.5}'],
])
def test_bad_arguments_fail_before_execution(argv):
  with pytest.raises(SystemExit) as error:
    cli.parse_args(argv=argv)
  assert error.value.code == 2


def test_local_defaults_keep_population_available_for_remote_runs():
  parser = argparse.ArgumentParser()
  parser.set_defaults(population="/hive")
  args = cli.parse_args(parser, [])
  assert args.ifed.datastore.server is None
  assert args.ifed.datastore["population"] == "/hive"


@pytest.mark.parametrize("argv", [[], ["--server", "local"]])
def test_local_selection_uses_none(argv):
  args = cli.parse_args(argv=[*argv, "--device", "cpu"])
  assert args.ifed.datastore.server is None
  assert args.ifed.submit.device == "cpu"


def test_local_environment_alias_uses_none(monkeypatch):
  monkeypatch.setenv("IFED_SERVER", "local")
  assert cli.parse_args(argv=[]).ifed.datastore.server is None


def test_help_includes_script_and_sdk_options(capsys):
  parser = argparse.ArgumentParser()
  parser.add_argument("--optimizer")
  with pytest.raises(SystemExit) as error:
    cli.parse_args(parser, ["--help"])
  assert error.value.code == 0
  help_text = capsys.readouterr().out
  assert "--progress {auto,true,false}" in help_text
  for option in ("--optimizer", "--server", "--iterations", "--no-gpu", "--no-cancel-on-exit", "--datasets"):
    assert option in help_text
