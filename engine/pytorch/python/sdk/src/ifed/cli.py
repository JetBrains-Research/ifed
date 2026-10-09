"""Shared command-line options for Python task scripts."""

import argparse
import dataclasses
import inspect
import json
import os
import socket
import ssl
import sys
import traceback
import urllib.error
import urllib.parse
import types
from typing import Literal, Union, get_args, get_origin

from ifed import task
from ifed.errors import DriverError, TaskFailed
from ifed._failures import AgentExecutionError


class _Options(dict):
  """Keyword arguments readable and writable as attributes."""

  def __getattr__(self, name):
    try:
      return self[name]
    except KeyError:
      raise AttributeError(name) from None

  def __setattr__(self, name, value):
    self[name] = value

  def __delattr__(self, name):
    try:
      del self[name]
    except KeyError:
      raise AttributeError(name) from None


_HELP = {
  "server": "prod, stgn, a server URL, or local",
  "population": "agent population",
  "cardinality": "agents per iteration",
  "assign_delta": "iterations an agent sits out after contributing",
  "datasets": "dataset requirements as JSON objects",
  "version": "population agent version range",
  "cpu_count": "minimum CPU cores",
  "memory_mb": "minimum RAM in MB",
  "disk_available_mb": "minimum free disk in MB",
  "gpu": "require GPU agents; --no-gpu requires CPU execution",
  "gpu_memory_mb": "minimum GPU memory in MB",
  "gpu_name": "allowed GPU names",
  "gpu_device": "required GPU backend: cuda or mps",
  "sandbox_heap_mb": "minimum sandbox heap in MB",
  "platform": "allowed operating systems",
  "arch": "allowed architectures",
  "engine_version": "agent engine version ranges",
  "runtime_version": "agent runtime version range",
  "attach_to": "existing task ID to attach to",
  "iterations": "number of iterations",
  "metrics": "remote metrics backend",
  "metrics_project": "metrics project name",
  "keep": "preserve temporary working files",
  "cancel_on_exit": "finish successful sessions or cancel unfinished remote work on close",
  "device": "local execution device",
  "progress": "progress display: auto, true, or false",
}


def _convert(value, annotation):
  origin = get_origin(annotation)
  if origin in (Union, types.UnionType):
    for candidate in get_args(annotation):
      try:
        return _convert(value, candidate)
      except (ValueError, TypeError):
        pass
    raise ValueError(f"expected {annotation}, got {value!r}")
  if annotation is type(None):
    if value is None:
      return None
    raise ValueError("expected null")
  if origin is Literal:
    if value in get_args(annotation):
      return value
    raise ValueError(f"expected one of {get_args(annotation)}")
  if dataclasses.is_dataclass(annotation):
    if not isinstance(value, dict):
      raise ValueError("expected a JSON object")
    fields = {field.name: field for field in dataclasses.fields(annotation)}
    unknown = value.keys() - fields.keys()
    if unknown:
      raise ValueError(f"unknown fields: {', '.join(sorted(unknown))}")
    return annotation(**{key: _convert(item, fields[key].type) for key, item in value.items()})
  if origin is list:
    if not isinstance(value, list):
      raise ValueError("expected a list")
    return [_convert(item, get_args(annotation)[0]) for item in value]
  if annotation is bool:
    if isinstance(value, bool):
      return value
    if isinstance(value, str) and value.lower() in ("true", "false"):
      return value.lower() == "true"
    raise ValueError("expected true or false")
  if annotation is str:
    if not isinstance(value, str):
      raise ValueError("expected text")
    return value
  if annotation in (int, float):
    if isinstance(value, bool) or (annotation is int and isinstance(value, float)):
      raise ValueError(f"expected {annotation.__name__}")
    return annotation(value)
  raise TypeError(f"unsupported CLI type: {annotation}")


def _argument_type(annotation):
  def parse(value):
    try:
      if dataclasses.is_dataclass(annotation):
        value = json.loads(value)
      return _convert(value, annotation)
    except (ValueError, TypeError) as error:
      raise argparse.ArgumentTypeError(str(error)) from error
  return parse


def _argument_options(annotation):
  variants = get_args(annotation) if get_origin(annotation) in (Union, types.UnionType) else (annotation,)
  variants = tuple(item for item in variants if item is not type(None))
  if variants == (bool,):
    return {"action": argparse.BooleanOptionalAction}
  lists = [item for item in variants if get_origin(item) is list]
  if lists:
    return {"nargs": "+", "type": _argument_type(get_args(lists[0])[0])}
  if len(variants) == 1:
    annotation = variants[0]
  options = {"type": _argument_type(annotation)}
  if get_origin(annotation) is Literal:
    options["choices"] = get_args(annotation)
  return options


def parse_args(parser: argparse.ArgumentParser | None = None, argv: list[str] | None = None) -> argparse.Namespace:
  """Parse script arguments and SDK options into args.ifed.datastore/submit/session mappings.

  Each SDK group supports attribute access and **kwargs unpacking.
  The CLI server default is None for local execution.
  SDK defaults can be overridden with parser.set_defaults(). IFED_SERVER and
  IFED_POPULATION override those defaults; explicit CLI options take precedence.
  args.ifed.debug controls CLI traceback reporting.
  The destinations and option names 'ifed' and 'debug' are reserved.
  """
  if parser is None:
    parser = argparse.ArgumentParser()
  targets = {"datastore": task.FederatedDatastore, "submit": task.submit, "session": task.session}
  groups = {
    name: {key: parameter for key, parameter in inspect.signature(target).parameters.items()
           if parameter.kind is inspect.Parameter.KEYWORD_ONLY}
    for name, target in targets.items()
  }
  parameters = {}
  for group in groups.values():
    for name, parameter in group.items():
      previous = parameters.get(name)
      if previous is not None and (previous.annotation != parameter.annotation or previous.default != parameter.default):
        raise ValueError(f"Conflicting SDK definitions for --{name.replace('_', '-')}")
      parameters[name] = parameter
  flags = {"--" + name.replace("_", "-") for name in parameters}
  flags.update("--no-" + name.replace("_", "-") for name, parameter in parameters.items()
               if _argument_options(parameter.annotation).get("action") is argparse.BooleanOptionalAction)
  for action in parser._actions:
    if action.dest == "debug" or "--debug" in action.option_strings:
      raise ValueError("'debug' is reserved for SDK CLI diagnostics")
    if action.dest == "ifed" or "--ifed" in action.option_strings:
      raise ValueError("'ifed' is reserved for SDK arguments")
    if action.dest in parameters:
      raise ValueError(f"{action.dest!r} is an SDK argument; use parser.set_defaults() to change its default")
    if flags.intersection(action.option_strings):
      raise ValueError(f"{action.option_strings!r} conflicts with an SDK option")
  if "ifed" in parser._defaults:
    raise ValueError("'ifed' is reserved for SDK arguments")

  sdk = parser.add_argument_group("IFED options")
  sdk.add_argument("--debug", action="store_true", default=parser._defaults.get("debug", False),
                   help="show full tracebacks for CLI errors")
  defaults = {}
  for name, parameter in parameters.items():
    flag = "--" + name.replace("_", "-")
    options = _argument_options(parameter.annotation)
    default = parser._defaults.get(name, None if name == "server" else parameter.default)
    if name in ("server", "population"):
      default = os.environ.get("IFED_" + name.upper(), default)
    if default is inspect.Parameter.empty:
      options["required"] = True
    else:
      defaults[name] = default
    options["default"] = argparse.SUPPRESS
    if name == "device":
      options["choices"] = ("auto", "cpu", "mps", "cuda")
    if name == "progress":
      options.update(type=str.lower, choices=("auto", "true", "false"))
    help_text = _HELP.get(name, name.replace("_", " "))
    if default is not inspect.Parameter.empty and default is not None:
      help_text += f" (default: {default})"
    sdk.add_argument(flag, help=help_text, **options)

  configured = {key: parser._defaults.pop(key) for key in parameters if key in parser._defaults}
  try:
    parsed = parser.parse_args(argv)
  finally:
    parser._defaults.update(configured)
  values = vars(parsed)
  supplied = {name: values.pop(name) for name in parameters if name in values}
  options = defaults | supplied
  options["progress"] = _convert(options["progress"], parameters["progress"].annotation)
  if options["server"] == "local":
    options["server"] = None
  _validate(parser, options, supplied)
  parsed.ifed = argparse.Namespace(debug=values.pop("debug"), **{
    name: _Options({key: options[key] for key in group}) for name, group in groups.items()
  })
  return parsed


def _validate(parser, options, supplied):
  for name in ("iterations", "cardinality"):
    if options[name] < 1:
      parser.error(f"--{name} must be positive")
  if options["assign_delta"] < 0:
    parser.error("--assign-delta must not be negative")
  if options["metrics_project"] and not options["metrics"]:
    parser.error("--metrics-project requires --metrics")
  if options["server"] is None:
    for name in ("population", "assign_delta", "runtime_version"):
      if name in supplied:
        parser.error(f"--{name.replace('_', '-')} requires a remote --server")
    for name in ("attach_to", "metrics", "gpu", "datasets", "version", "cpu_count", "memory_mb",
                 "disk_available_mb", "gpu_memory_mb", "gpu_name", "gpu_device", "sandbox_heap_mb", "platform",
                 "arch", "engine_version"):
      if options[name] is not None:
        parser.error(f"--{name.replace('_', '-')} requires a remote --server")
  elif options["device"] != "auto":
    parser.error("--device selects local execution; use --gpu/--no-gpu for remote agents")


def _server_address(server):
  if not server:
    return "the server"
  try:
    if "://" not in server:
      from ifed.remote._client import resolve_server
      server = resolve_server(server)
    endpoint = urllib.parse.urlsplit(server)
    return urllib.parse.urlunsplit((endpoint.scheme, endpoint.netloc.rsplit("@", 1)[-1], "", "", ""))
  except ValueError:
    return "the configured server"


def _error_message(error, server):
  if isinstance(error, KeyboardInterrupt):
    return "Interrupted."
  if isinstance(error, DriverError):
    from ifed.remote._auth import AuthError
    address = _server_address(error.url or server)
    if error.status == 401 or isinstance(error, AuthError):
      return f"Authentication failed: {address}"
    if error.status == 403:
      return f"Access denied: {address}"
    if error.status is not None:
      return f"Server request failed: {address} (HTTP {error.status})"
    cause = error.__cause__
    if isinstance(cause, urllib.error.URLError):
      cause = cause.reason
    if isinstance(cause, ssl.SSLError):
      return f"TLS connection failed: {address}"
    if isinstance(cause, (ConnectionError, TimeoutError, socket.gaierror)):
      return f"Server is inaccessible: {address}"
    return f"Request failed: {address}. Use --debug for details."
  if isinstance(error, AgentExecutionError):
    return str(error)
  if isinstance(error, TaskFailed):
    return "Task failed. Use --debug for details."
  if isinstance(error, TimeoutError):
    return "The operation timed out."
  if isinstance(error, (ValueError, OSError)):
    message = str(error)
    if server:
      message = message.replace(server, _server_address(server))
    lines = message.splitlines()
    return (lines[0][:500] if lines else type(error).__name__) + " Use --debug for details."
  return f"Unexpected error ({type(error).__name__}). Use --debug for details."


def print_error(error: str | BaseException, *, server: str | None = None, debug: bool = False) -> None:
  """Print a CLI error on stderr, with optional exception details."""
  from rich.console import Console
  from rich.text import Text

  console = Console(stderr=True, markup=False, highlight=False)
  message = error if isinstance(error, str) else _error_message(error, server)
  line = Text(f"Error: {message}", style="red")
  line.stylize("bold", 0, len("Error"))
  console.print(line)
  task_id = getattr(error, "task_id", None)
  if task_id:
    console.print(f"Task created: {task_id}. Use --attach-to {task_id} to resume.", style="red")
  if debug and isinstance(error, BaseException):
    traceback.print_exception(type(error), error, error.__traceback__, file=sys.stderr)


def run(main, *, parser: argparse.ArgumentParser | None = None, argv: list[str] | None = None) -> int:
  """Run main(parsed_args) with shared CLI diagnostics and exit codes."""
  parser = parser if parser is not None else argparse.ArgumentParser()
  previous_error = parser.__dict__.get("error")
  had_error = "error" in parser.__dict__

  def argument_error(message):
    parser.print_usage(sys.stderr)
    print_error(message)
    parser.exit(2)

  parser.error = argument_error
  args = None
  try:
    args = parse_args(parser, argv)
    result = main(args)
    return 0 if result is None else result
  except (Exception, KeyboardInterrupt) as error:
    print_error(error, server=args.ifed.datastore.server if args is not None else None)
    if args is not None and args.ifed.debug:
      raise
    return 130 if isinstance(error, KeyboardInterrupt) else 1
  finally:
    if had_error:
      parser.error = previous_error
    else:
      del parser.error
