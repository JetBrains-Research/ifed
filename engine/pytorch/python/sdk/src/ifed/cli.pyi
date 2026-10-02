import argparse
from typing import Any, Callable, type_check_only

from ifed.task import FederatedDataset


class _Options(dict[str, Any]):
  def __getattr__(self, name: str) -> Any: ...
  def __setattr__(self, name: str, value: Any) -> None: ...
  def __delattr__(self, name: str) -> None: ...


@type_check_only
class _DatastoreOptions(_Options):
  server: str | None
  population: str
  cardinality: int
  assign_delta: int
  datasets: list[FederatedDataset] | None
  version: str | None
  cpu_count: int | None
  memory_mb: int | None
  disk_available_mb: int | None
  gpu: bool | None
  gpu_memory_mb: int | None
  gpu_name: str | list[str] | None
  gpu_device: str | None
  sandbox_heap_mb: int | None
  platform: str | list[str] | None
  arch: str | list[str] | None
  engine_version: list[str] | None
  runtime_version: str


@type_check_only
class _SessionOptions(_Options):
  attach_to: str | None
  metrics: str | None
  metrics_project: str | None
  keep: bool
  cancel_on_exit: bool
  device: str
  progress: bool | str


@type_check_only
class _SubmitOptions(_SessionOptions):
  iterations: int


@type_check_only
class _IfedNamespace(argparse.Namespace):
  debug: bool
  datastore: _DatastoreOptions
  submit: _SubmitOptions
  session: _SessionOptions


@type_check_only
class _ParsedArgs(argparse.Namespace):
  ifed: _IfedNamespace


def parse_args(parser: argparse.ArgumentParser | None = None, argv: list[str] | None = None) -> _ParsedArgs: ...


def run(main: Callable[[_ParsedArgs], int | None], *, parser: argparse.ArgumentParser | None = None,
        argv: list[str] | None = None) -> int: ...

def print_error(error: str | BaseException, *, server: str | None = None, debug: bool = False) -> None: ...
