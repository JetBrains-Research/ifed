"""IFED runtime ABI — the executor-side contract a compiled server plan is loaded through.

It never imports ``ifed``: the SDK travels inside the plan bundle, this package does not.
``torch`` must be importable here but is deliberately undeclared, so a torch bump alone
never forces an ABI release.
"""

import json
import os
import sys

__all__ = [
  "CALLBACKS_NAME",
  "MAX_BUNDLE_BYTES",
  "NAMES",
  "BY_REFERENCE",
  "ServerAbi",
  "abi_tag",
  "channel",
  "check_phases",
  "python_tag",
  "torch_tag",
  "close_channel",
  "open_channel",
  "run_phase",
  "save",
]

CALLBACKS_NAME = "callbacks.pkl"

NAMES = ("prepare", "aggregate", "finalize")

# the bundle carries code, not data, so anything this big is not a plan
MAX_BUNDLE_BYTES = 64 * 1024 * 1024

# Top-level module names this ABI guarantees on the reader, so they may be named rather
# than embedded; everything else, the SDK included, travels inside the bundle. Part of the
# contract: changing it is a major release of this package. Import names, not distribution
# names, because
# that is what cloudpickle keys on and because packages_distributions() does not map
# editable installs. torch and numpy cannot be pickled by value at all, and cloudpickle
# pickling itself would recurse.
BY_REFERENCE = frozenset({
  "cloudpickle", "ifed_server_abi", "numpy", "torch",
})

# Client-only modules must never travel to the executor, even through a callback's
# globals or closure. This is separate from BY_REFERENCE: the reader has no SDK.
_CLIENT_ONLY = ("ifed.remote",)


def _client_only(name: str) -> bool:
  return any(name == root or name.startswith(root + ".") for root in _CLIENT_ONLY)


_CHANNEL = None


def open_channel() -> dict:
  global _CHANNEL
  _CHANNEL = {}
  return _CHANNEL


def close_channel():
  global _CHANNEL
  closed, _CHANNEL = _CHANNEL, None
  return closed


def channel():
  """The scratch dict of the phase in flight, or None. Keys are namespaced by their owner."""
  return _CHANNEL


class ServerAbi:
  """A compiled server plan: three adapters that move task state between paths."""

  def __init__(self, bundle):
    self.bundle_path = os.fspath(bundle)
    self.plan_dir = os.path.realpath(os.path.dirname(os.path.abspath(self.bundle_path)))
    self._phases = _load(self.bundle_path)

  @property
  def phases(self) -> dict:
    """The phase adapters by name. A copy, so the cached bundle stays immutable."""
    return dict(self._phases)

  def prepare(self, server_state, agent_state, inter_state, sink=None) -> None:
    self._run("prepare", {
      "server_state_path": os.fspath(server_state),
      "agent_state_path": os.fspath(agent_state),
      "inter_state_path": os.fspath(inter_state),
    }, sink)

  def aggregate(self, agent_states, aggr_state, sink=None) -> None:
    self._run("aggregate", {
      "agent_state_paths": [os.fspath(p) for p in agent_states],
      "aggr_state_path": os.fspath(aggr_state),
    }, sink)

  def finalize(self, aggr_state, inter_state, server_state, sink=None) -> None:
    self._run("finalize", {
      "aggr_state_path": os.fspath(aggr_state),
      "inter_state_path": os.fspath(inter_state),
      "server_state_path": os.fspath(server_state),
    }, sink)

  def _run(self, phase, paths, sink) -> None:
    scratch = open_channel()
    try:
      # plan_dir is how the adapter finds its own artifacts without the ABI naming them
      self._phases[phase](self.plan_dir, paths, scratch, sink)
    finally:
      # a leaked channel would cross-contaminate the next phase of a pooled worker
      close_channel()


def run_phase(phase, plan_dir, context_json) -> None:
  """The entry point the embedded-CPython bridge calls, once per phase.

  ``plan_dir`` is the unpacked server plan; the context JSON names only state paths.
  """
  if phase not in NAMES:
    raise ValueError(f"Unknown phase: {phase}")
  context = json.loads(context_json)
  abi = ServerAbi(os.path.join(plan_dir, CALLBACKS_NAME))
  sink = context.get("metrics_sink_path")
  if phase == "prepare":
    abi.prepare(
      context["server_state_path"],
      context["agent_state_path"],
      context["inter_state_path"],
      sink,
    )
  elif phase == "aggregate":
    abi.aggregate(context["agent_state_paths"], context["aggr_state_path"], sink)
  else:
    abi.finalize(
      context["aggr_state_path"],
      context["inter_state_path"],
      context["server_state_path"],
      sink,
    )


def abi_tag() -> str:
  """This package's version. Compatibility is keyed on major, so a patch or minor
  release never invalidates a bundle already compiled against it."""
  from importlib.metadata import version

  return version("ifed-server-abi")


def _abi_major(tag) -> str:
  return str(tag).split(".")[0]


def python_tag() -> str:
  """The interpreter minor. Bundles carry code objects, which are minor-specific."""
  return f"{sys.version_info.major}.{sys.version_info.minor}"


def torch_tag() -> str:
  """The torch minor that compiled the plan's TorchScript. Patch level does not matter."""
  import torch

  return ".".join(torch.__version__.split(".")[:2])


def save(phases: dict, path) -> None:
  """Write a plan bundle.

  Everything outside BY_REFERENCE travels inside the bundle, except client-only
  code and uninspected SDK module captures, which are rejected: the writer's own
  installation cannot answer what is installed on the reading side.

  Writing lives here so the envelope and the version marker come from the same place
  that validates them on read.
  """
  import io
  import types

  import cloudpickle
  from cloudpickle.cloudpickle import _should_pickle_by_reference, dynamic_subimport, subimport

  from ._bundling import SdkAttributes, _Namespace, callback_context, sdk_module

  class PlanPickler(cloudpickle.Pickler):
    def __init__(self, buffer, attributes, modules):
      super().__init__(buffer, protocol=4)
      self.attributes = attributes
      self.modules = modules

    def _dynamic_function_reduce(self, function):
      # cloudpickle is pinned by this ABI. Keep its function/closure handling,
      # but discover exactly which SDK module attributes that code needs.
      reduction = super()._dynamic_function_reduce(function)
      self.attributes.inspect_function(function, reduction[2][1])
      return reduction

    def reducer_override(self, obj):
      if isinstance(obj, _Namespace):
        self.modules.add(obj.module.__name__)
        return dynamic_subimport, (obj.module.__name__, self.attributes.state(obj.module))
      name = (obj.__name__ if isinstance(obj, types.ModuleType)
              else getattr(obj, "__module__", type(obj).__module__))
      if isinstance(name, str) and _client_only(name):
        raise ValueError(
          f"Cannot bundle client-only module '{name}'. "
          "Remove remote client objects from server callbacks and their dependencies."
        )
      if isinstance(obj, types.ModuleType):
        if name.split(".")[0] in BY_REFERENCE and sys.modules.get(name) is obj:
          # torch.classes/torch.ops are ModuleType subclasses; cloudpickle's
          # exact-type dispatch otherwise tries to pickle their native handles.
          return subimport, (name,)
        if name.split(".")[0] not in sys.stdlib_module_names:
          self.modules.add(name)
        if sdk_module(obj):
          raise ValueError(
            f"SDK module '{name}' is captured outside a direct module attribute access. "
            "Import the required names at module scope with 'from ifed import ...'."
          )
        if not _should_pickle_by_reference(obj):
          for value in vars(obj).values():
            if not sdk_module(value) or _client_only(value.__name__):
              continue
            # A user module is copied as a whole; its SDK bindings have not
            # been inspected as function globals. Name that containing module
            # and suggest an import that lets us inspect the helper function.
            raise ValueError(
              f"Cannot bundle helper module '{name}': its module globals capture "
              f"SDK module '{value.__name__}'. Import the required helpers by name "
              f"at module scope with 'from {name} import ...'."
            )
      return super().reducer_override(obj)

  def serialize(value, modules):
    attributes = SdkAttributes(_client_only)
    while True:
      version = attributes.version
      buffer = io.BytesIO()
      PlanPickler(buffer, attributes, modules).dump(value)
      # A later helper can add attributes to a namespace already written by this
      # pass. Repeat until every module was written with its complete namespace.
      if version == attributes.version:
        return buffer.getvalue()

  check_phases(phases, f"refusing to write '{path}'")
  embedded = _embedded_modules()
  registered = cloudpickle.list_registry_pickle_by_value()
  added = []
  try:
    for module in embedded:
      if module.__name__ not in registered:
        cloudpickle.register_pickle_by_value(module)
        added.append(module)
    # Skipping registration alone is insufficient: cloudpickle also embeds children
    # of a registered parent such as ifed. Check every object the graph reaches.
    try:
      payload = serialize({
        "abi": abi_tag(),
        "python": python_tag(),
        "torch": torch_tag(),
        "phases": dict(phases),
      }, set())
    except Exception as error:
      # Only on failure, isolate the offending phase without calling callbacks.
      # The successful path keeps one shared object graph across all phases.
      for phase, adapter in phases.items():
        modules = set()
        try:
          serialize(adapter, modules)
        except Exception as phase_error:
          captured = f"; captured modules: {', '.join(sorted(modules))}" if modules else ""
          raise ValueError(f"{callback_context(phase, adapter)}{captured}: {phase_error}") from phase_error
      raise ValueError(f"Cannot serialize server callbacks for '{path}': {error}") from error
  finally:
    for module in added:
      cloudpickle.unregister_pickle_by_value(module)
  parent = os.path.dirname(os.path.abspath(path))
  if parent:
    os.makedirs(parent, exist_ok=True)
  with open(path, "wb") as f:
    f.write(payload)


def _embedded_modules() -> list:
  """Registration is lazy — a module only costs bytes if the pickled graph reaches it."""
  import sys
  import types

  out, seen = [], set()
  for module in list(sys.modules.values()):
    if not isinstance(module, types.ModuleType) or id(module) in seen:
      continue
    name = getattr(module, "__name__", "") or ""
    # cloudpickle registers by name and rejects a name it cannot find in sys.modules
    if sys.modules.get(name) is not module:
      continue
    top = name.split(".")[0]
    if top in BY_REFERENCE or top in sys.stdlib_module_names or _client_only(name):
      continue
    # dunder roots are synthetic namespaces, not importable source: __main__ (already by
    # value to cloudpickle) and __torch__ (TorchScript's compilation unit)
    if top.startswith("__"):
      continue
    src = getattr(module, "__file__", None)
    # _codegen fabricates __file__, and the compiler chdirs into the plan dir
    if not src or not os.path.isfile(os.path.realpath(src)):
      continue
    seen.add(id(module))
    out.append(module)
  return out


_bundle_cache = {}


def _load(path) -> dict:
  import cloudpickle

  if not os.path.exists(path):
    raise ValueError(
      f"No server plan at '{path}'. The compiler emits it next to the state "
      f"codec; recompile the plan to produce it."
    )
  size = os.path.getsize(path)
  if size > MAX_BUNDLE_BYTES:
    raise ValueError(
      f"server plan at '{path}' is too large: {size} bytes (cap: {MAX_BUNDLE_BYTES})"
    )
  # every phase loads the plan, and unpickling executes code
  key = (path, os.path.getmtime(path))
  phases = _bundle_cache.get(key)
  if phases is None:
    with open(path, "rb") as f:
      # unpickling runs plan-owner code, the same trust the adapters themselves carry
      bundle = cloudpickle.loads(f.read())
    phases = _check(bundle, path)
    _bundle_cache[key] = phases
  return phases


def _check(bundle, path) -> dict:
  context = f"server plan at '{path}' is unusable"
  if not isinstance(bundle, dict):
    raise ValueError(f"{context}: expected a dict, got {type(bundle).__name__}.")
  version = bundle.get("abi")
  if version is None or _abi_major(version) != _abi_major(abi_tag()):
    raise ValueError(
      f"{context}: it declares ABI {version!r}, this runtime speaks {abi_tag()}. "
      f"Recompile the plan with an ifed client whose ifed-server-abi major matches, "
      f"then re-submit."
    )
  built_with = bundle.get("python")
  if built_with != python_tag():
    raise ValueError(
      f"{context}: it was compiled for Python {built_with}, this runtime is "
      f"{python_tag()}. A plan carries version-specific bytecode, so it must be "
      f"recompiled on the interpreter that will load it."
    )
  built_against = bundle.get("torch")
  if built_against != torch_tag():
    raise ValueError(
      f"{context}: its TorchScript was compiled against torch {built_against}, this "
      f"runtime has {torch_tag()}. Recompile the plan on a matching torch."
    )
  phases = bundle.get("phases")
  check_phases(phases, context)
  return phases


def check_phases(phases, context: str) -> None:
  """The shape both ends agree on: exactly the three names, each callable."""
  if not isinstance(phases, dict):
    raise ValueError(
      f"{context}: expected a dict of server callbacks, got {type(phases).__name__}."
    )
  if sorted(phases) != sorted(NAMES):
    raise ValueError(
      f"{context}: expected exactly {sorted(NAMES)}, got {sorted(phases)}."
    )
  for name in NAMES:
    if not callable(phases[name]):
      raise ValueError(
        f"{context}: '{name}' is {type(phases[name]).__name__}, not a callable."
      )
