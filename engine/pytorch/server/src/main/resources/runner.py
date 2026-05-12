"""Server-side phase runner. Writes state as a TorchScript zip-archive (via
torch.jit.save of a per-class wrapper module — _pickle_save rejects bare
Python NamedTuples). Reads BOTH its own zip writes and agent single-blob
writes (IFED magic + pickle_save) by sniffing the leading magic."""
import importlib.util
import inspect
import json
import os
import sys
from typing import get_type_hints

import torch


def _import_make_wrapper_class():
    # Deferred import: runner.py is loaded as inline source before
    # load_plan_module adds the plan-bundle's temp dir to sys.path.
    from ifed import _make_wrapper_class
    return _make_wrapper_class

_plan_cache = {}

# Cache keyed by id(state_cls); plan reload invalidates via clear().
_scripted_wrapper_cache: dict = {}

# Mirrors C++ MAX_TORCH_ARCHIVE_SIZE so server fails fast on hostile submissions.
MAX_STATE_FILE_BYTES = 16 * 1024 * 1024 * 1024


def load_plan_module(server_py_path):
    mtime = os.path.getmtime(server_py_path)
    cached = _plan_cache.get(server_py_path)
    if cached and cached[0] == mtime:
        return cached[1]
    plan_dir = os.path.dirname(os.path.realpath(server_py_path))
    _evict_stale_plan_modules(plan_dir)
    if plan_dir not in sys.path:
        sys.path.insert(0, plan_dir)
    spec = importlib.util.spec_from_file_location("plan", server_py_path)
    plan = importlib.util.module_from_spec(spec)
    sys.modules["plan"] = plan
    spec.loader.exec_module(plan)
    _plan_cache[server_py_path] = (mtime, plan)
    _scripted_wrapper_cache.clear()
    return plan


def _evict_stale_plan_modules(current_plan_dir):
    """Remove cached sibling modules (model, datasets, ...) that were loaded
    from a previous phase's plan dir; their AgentState would otherwise resolve
    to a stale path. Also drop those dirs from sys.path."""
    stale_paths = []
    for name, mod in list(sys.modules.items()):
        f = getattr(mod, "__file__", None)
        if not f:
            continue
        f = os.path.realpath(f)
        if "/server-plan" in f and not f.startswith(current_plan_dir + os.sep):
            del sys.modules[name]
            d = os.path.dirname(f)
            if d not in stale_paths:
                stale_paths.append(d)
    for d in stale_paths:
        if d in sys.path:
            sys.path.remove(d)


def _save_state(state, path, plan_module):
    """Serialize via torch.jit.save of a per-class _StateWrapper. Atomic
    .tmp → rename; rejects symlinks at both paths."""
    parent = os.path.dirname(os.path.abspath(path))
    if parent:
        os.makedirs(parent, exist_ok=True)
    tmp = path + ".tmp"
    for p in (path, tmp):
        if os.path.islink(p):
            raise ValueError(
                f"refusing to write through a symlink at {p}"
            )
    cls = type(state)
    scripted = _scripted_wrapper_cache.get(id(cls))
    if scripted is None:
        make_wrapper_class = _import_make_wrapper_class()
        wrapper_cls = make_wrapper_class(cls, plan_module)
        scripted = torch.jit.script(wrapper_cls(state))
        _scripted_wrapper_cache[id(cls)] = scripted
    else:
        scripted.state = state

    torch.jit.save(scripted, tmp)
    os.replace(tmp, path)


_ZIP_MAGIC = b"PK\x03\x04"
_IFED_MAGIC = b"IFED"
_IFED_HEADER_SIZE = 8


def _load_state(path, expected_cls=None):
    """Sniff first 4 bytes; dispatch to zip-archive (server-written, via
    torch.jit.load) or IFED single-blob (agent-written, via _pickle_load_obj
    after stripping the 8-byte header). Reconstruct user NamedTuple from
    the plain tuple loader returns. Size cap applies to both branches.

    Zip branch: assert the loaded module is a _StateWrapper and that it
    exposes a `state` attribute. Anything else falls under the IValue
    whitelist enforced server-side (or, for the agent, by validate_ivalue_whitelist)."""
    size = os.path.getsize(path)
    if size > MAX_STATE_FILE_BYTES:
        raise ValueError(
            f"state file too large: {size} bytes (cap: {MAX_STATE_FILE_BYTES})"
        )
    with open(path, "rb") as f:
        magic = f.read(4)

    if magic == _ZIP_MAGIC:
        module = torch.jit.load(path, map_location="cpu")
        original_name = getattr(module, "original_name", None)
        if original_name != "_StateWrapper":
            raise ValueError(
                f"Untrusted state archive contains unexpected module class: {original_name}"
            )
        if not hasattr(module, "state"):
            raise ValueError(
                "Untrusted state archive must expose a 'state' attribute"
            )
        loaded = module.get_state()
    elif magic == _IFED_MAGIC:
        with open(path, "rb") as f:
            buf = f.read()
        if len(buf) < _IFED_HEADER_SIZE:
            raise ValueError(
                f"State file at '{path}' has IFED magic but is shorter than "
                f"the {_IFED_HEADER_SIZE}-byte header."
            )
        loaded = torch._C._pickle_load_obj(buf[_IFED_HEADER_SIZE:])
    else:
        raise ValueError(
            f"unrecognized state file format at {path}; magic={magic!r}"
        )

    if expected_cls is None:
        return loaded
    if isinstance(expected_cls, type) and issubclass(expected_cls, tuple) and hasattr(expected_cls, "_fields"):
        try:
            return expected_cls(*loaded)
        except Exception:
            raise ValueError(
                f"Failed to reconstruct {expected_cls.__name__} from loaded state at "
                f"'{path}'. Loaded type was {type(loaded).__name__}; expected positional "
                f"fields {list(expected_cls._fields)}."
            )
    return loaded


def _get_param_type(plan, func_name, param_index=0):
    func = getattr(plan, func_name, None)
    if func is None:
        return None
    try:
        hints = get_type_hints(func)
    except Exception:
        hints = getattr(func, "__annotations__", {})
    params = list(inspect.signature(func).parameters.values())
    if param_index < len(params):
        return hints.get(params[param_index].name)
    return None


def _resolve_agent_state_cls(plan):
    """Resolve via aggregate(list[AgentState]); fall back to top-level AgentState."""
    func = getattr(plan, "aggregate", None)
    if func is not None:
        try:
            hints = get_type_hints(func)
        except Exception:
            hints = getattr(func, "__annotations__", {})
        params = list(inspect.signature(func).parameters.values())
        if params:
            ann = hints.get(params[0].name)
            if ann is not None:
                args = getattr(ann, "__args__", None)
                if args:
                    return args[0]
    return getattr(plan, "AgentState", None)


def run_phase(phase, server_py_path, context_json_str):
    context = json.loads(context_json_str)
    plan = load_plan_module(server_py_path)

    if phase == "init":
        model = torch.jit.load(context["model_pt_path"])
        state = plan.init(model)
        _save_state(state, context["server_state_path"], plan)
    elif phase == "prepare":
        server_state_type = _get_param_type(plan, "prepare", 0)
        server_state = _load_state(context["server_state_path"], server_state_type)
        agent_state, inter_state = plan.prepare(server_state)
        _save_state(agent_state, context["agent_state_path"], plan)
        _save_state(inter_state, context["inter_state_path"], plan)
    elif phase == "aggregate":
        agent_state_cls = _resolve_agent_state_cls(plan)
        agent_states = [_load_state(p, agent_state_cls) for p in context["agent_state_paths"]]
        aggr_state = plan.aggregate(agent_states)
        _save_state(aggr_state, context["aggr_state_path"], plan)
    elif phase == "finalize":
        aggr_type = _get_param_type(plan, "finalize", 0)
        inter_type = _get_param_type(plan, "finalize", 1)
        aggr_state = _load_state(context["aggr_state_path"], aggr_type)
        inter_state = _load_state(context["inter_state_path"], inter_type)
        server_state = plan.finalize(aggr_state, inter_state)
        _save_state(server_state, context["server_state_path"], plan)
    else:
        raise ValueError(f"Unknown phase: {phase}")
