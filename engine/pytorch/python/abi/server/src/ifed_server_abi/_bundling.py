"""Writer-side discovery of SDK attributes used by bundled functions.

The executor has no SDK installation. Reconstruct small module namespaces instead
of copying package dictionaries, which also contain client state and native handles.
"""

import builtins
import dis
import inspect
import types


def sdk_module(value) -> bool:
  return isinstance(value, types.ModuleType) and (
    value.__name__ == "ifed" or value.__name__.startswith("ifed.")
  )


class _Namespace:
  """An SDK reference whose attribute uses were inspected before serialization."""

  def __init__(self, module):
    self.module = module


class SdkAttributes:
  def __init__(self, client_only):
    self.names = {}
    self.version = 0
    self.client_only = client_only
    self.namespaces = {}

  def _namespace(self, value):
    if not sdk_module(value) or self.client_only(value.__name__):
      return value
    if value not in self.namespaces:
      self.namespaces[value] = _Namespace(value)
    return self.namespaces[value]

  def inspect_function(self, function, slots):
    closure = {}
    for name, cell in zip(function.__code__.co_freevars, function.__closure__ or ()):
      try:
        closure[name] = cell.cell_contents
      except ValueError:  # an empty closure cell has no module to capture
        pass
    if any(sdk_module(value) for value in (*function.__globals__.values(), *closure.values())):
      # cloudpickle extracts LOAD_GLOBAL references, but class bodies use
      # LOAD_NAME. Include SDK globals referenced only by nested class bodies.
      slots["__globals__"].update(self._inspect_code(function.__code__, function.__globals__, closure))
    # Authorize these exact references, not the module object everywhere in the
    # graph. Defaults, class attributes and containers must retain bare modules
    # so the pickler can reject uninspected accesses even after seeing a marker.
    slots["__globals__"] = {
      name: self._namespace(value) for name, value in slots["__globals__"].items()
    }
    if slots["__closure__"] is not None:
      slots["__closure__"] = tuple(
        types.CellType(self._namespace(closure[name])) if sdk_module(closure.get(name)) else cell
        for name, cell in zip(function.__code__.co_freevars, slots["__closure__"])
      )
    # cloudpickle guesses submodules from co_names. Our explicit attribute graph
    # supplies SDK submodules without accidentally including unrelated imports.
    slots["_cloudpickle_submodules"] = [
      module for module in slots["_cloudpickle_submodules"] if not sdk_module(module)
    ]

  def _inspect_code(self, code, globals_, closure):
    # dis has already resolved extended operands into argval. Prefixes are not
    # operations on values and must not interrupt an attribute or getattr chain.
    instructions = [i for i in dis.get_instructions(code) if i.opname != "EXTENDED_ARG"]
    sdk_globals = {}
    local_names = {i.argval for i in instructions if i.opname == "STORE_NAME"}
    for index, instruction in enumerate(instructions):
      if instruction.opname in ("LOAD_GLOBAL", "LOAD_NAME"):
        value = globals_.get(instruction.argval)
        if sdk_module(value):
          sdk_globals[instruction.argval] = value
      elif instruction.opname in ("LOAD_DEREF", "LOAD_CLASSDEREF", "LOAD_FROM_DICT_OR_DEREF"):
        value = closure.get(instruction.argval)
      else:
        continue
      if not sdk_module(value) or self.client_only(value.__name__):
        continue
      cursor = index + 1
      previous_index = index - 1
      # Class bodies use LOAD_NAME for the getter and may load their local
      # dictionary before a closure reference. Python 3.13 also inserts PUSH_NULL.
      while previous_index >= 0 and instructions[previous_index].opname in ("LOAD_LOCALS", "PUSH_NULL"):
        previous_index -= 1
      previous = instructions[previous_index] if previous_index >= 0 else None
      literal_getattr = (
        previous is not None and previous.opname in ("LOAD_GLOBAL", "LOAD_NAME")
        and not (previous.opname == "LOAD_NAME" and previous.argval in local_names)
        and globals_.get(previous.argval, getattr(builtins, previous.argval, None)) is getattr
      )
      while sdk_module(value) and not self.client_only(value.__name__):
        self.names.setdefault(value, set())
        next_ = instructions[cursor] if cursor < len(instructions) else None
        if next_ is not None and next_.opname in ("LOAD_ATTR", "LOAD_METHOD"):
          value = self._attribute(value, next_.argval, code)
          cursor += 1
          continue
        # getattr(sdk, "Name") is static too. A computed name or passing the
        # module to arbitrary code cannot be packaged as a finite namespace.
        if (literal_getattr and next_ is not None and next_.opname == "LOAD_CONST"
            and isinstance(next_.argval, str)):
          literal_getattr = False
          value = self._attribute(value, next_.argval, code)
          cursor += 1
          # Python 3.10 uses CALL_FUNCTION, 3.11 PRECALL/CALL, 3.12+ CALL.
          if cursor < len(instructions) and instructions[cursor].opname == "PRECALL":
            cursor += 1
          if cursor < len(instructions) and instructions[cursor].opname in ("CALL", "CALL_FUNCTION"):
            cursor += 1
            continue
          if not sdk_module(value):
            break
        raise ValueError(
          f"{code.co_filename}:{code.co_firstlineno} in {code.co_name}() uses SDK module "
          f"'{value.__name__}' dynamically. Use direct attributes such as "
          "'ifed.MetricsBundle', literal getattr names, or import the required names "
          "at module scope with 'from ifed import ...'."
        )
    for constant in code.co_consts:
      if isinstance(constant, types.CodeType):
        sdk_globals.update(self._inspect_code(constant, globals_, closure))
    return sdk_globals

  def _attribute(self, module, name, code):
    if name == "__dict__":
      raise ValueError(
        f"{code.co_filename}:{code.co_firstlineno} in {code.co_name}() inspects SDK module "
        f"'{module.__name__}.__dict__'. Import the required names explicitly instead."
      )
    names = self.names.setdefault(module, set())
    if name not in names:
      names.add(name)
      self.version += 1
    # Preserve missing attributes for dead branches and getattr(..., default).
    return vars(module).get(name)

  def state(self, module):
    return {
      name: self._namespace(vars(module)[name])
      for name in sorted(self.names.get(module, ())) if name in vars(module)
    }


def callback_context(phase, adapter):
  callback = inspect.unwrap(getattr(adapter, "callback", adapter))
  module = getattr(callback, "__module__", type(callback).__module__)
  name = getattr(callback, "__qualname__", type(callback).__qualname__)
  code = getattr(callback, "__code__", None)
  location = f" at {code.co_filename}:{code.co_firstlineno}" if code else ""
  return f"Cannot serialize {phase} callback '{module}.{name}'{location}"
