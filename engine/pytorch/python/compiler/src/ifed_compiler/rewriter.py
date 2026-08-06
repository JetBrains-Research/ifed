"""CST transformation logic for the plan compiler."""

import importlib.util
import inspect
import os
import sys
import textwrap

import libcst
import torch

from ifed_compiler.plan import _topo_sort, _is_local_path
from ifed_compiler.symbols import AnalysisResult, FreeFunctionSymbols, MethodSymbols


def _dict_tensor_ann() -> libcst.BaseExpression:
  return libcst.Subscript(
    value=libcst.Name("Dict"),
    slice=[
      libcst.SubscriptElement(libcst.Index(
        libcst.Tuple(elements=[
          libcst.Element(libcst.Name("str")),
          libcst.Element(libcst.Attribute(
            value=libcst.Name("torch"),
            attr=libcst.Name("Tensor"),
          )),
        ]),
      )),
    ],
  )


def _dataset_class_ann() -> libcst.BaseExpression:
  return libcst.Attribute(
    value=libcst.Attribute(
      value=libcst.Attribute(
        value=libcst.Name("torch"),
        attr=libcst.Name("classes"),
      ),
      attr=libcst.Name("ifed"),
    ),
    attr=libcst.Name("Dataset"),
  )


_DATASET_PASSTHROUGH = frozenset({"tensors", "filter", "select", "join", "join_on", "len", "get_float", "get_integer", "get_boolean", "get_categorical", "get_string", "strings", "floats", "integers", "categoricals", "booleans", "show", "__str__"})


def _rewrite_dataset_field(node, field_types, source_path=None):
  if not isinstance(node.value, libcst.Name) or node.value.value not in field_types:
    return None
  name_id = node.value.value
  attr_name = node.attr.value if isinstance(node.attr, libcst.Name) else str(node.attr)
  ft = field_types[name_id]
  if attr_name in ft:
    _DTYPE_TO_ACCESSOR = {
      "string": "get_string",
      "bool": "get_boolean",
      "categorical": "get_categorical",
    }
    method = _DTYPE_TO_ACCESSOR.get(ft[attr_name])
    if method is None:
      method = "get_float" if "float" in ft[attr_name] else "get_integer"
    return libcst.Call(
      func=libcst.Attribute(
        value=libcst.Name(name_id),
        attr=libcst.Name(method),
      ),
      args=[libcst.Arg(value=libcst.SimpleString(f'"{attr_name}"'))],
    )
  if attr_name not in _DATASET_PASSTHROUGH:
    loc = f'  File "{source_path}"\n' if source_path else ""
    raise ValueError(f"{loc}Field '{attr_name}' not declared in {name_id}'s schema")
  return None


def _validate_self_arg(call: libcst.Call, label: str) -> None:
  if not call.args:
    raise ValueError(f"{label} must take `self` as first arg; got no args")
  first = call.args[0]
  if not (isinstance(first.value, libcst.Name) and first.value.value == "self"):
    raise ValueError(
      f"{label} can only be called inline as `{label}(self, ...)` from a "
      f"method of the model class -- this call site has a non-`self` "
      f"first argument"
    )


def _cst_constant(value) -> libcst.BaseExpression:
  if isinstance(value, str):
    return libcst.SimpleString(f'"{value}"')
  if isinstance(value, float):
    return libcst.Float(str(value))
  if isinstance(value, bool):
    return libcst.Name("True" if value else "False")
  if isinstance(value, int):
    if value < 0:
      return libcst.UnaryOperation(
        operator=libcst.Minus(),
        expression=libcst.Integer(str(-value)),
      )
    return libcst.Integer(str(value))
  return libcst.Name("None")


def _propagate_dataset_alias(dataset_names: dict[str, dict[str, str]], node: libcst.Assign) -> None:
  if (isinstance(node.value, libcst.Name)
      and node.value.value in dataset_names
      and len(node.targets) == 1):
    target = node.targets[0].target
    if isinstance(target, libcst.Name):
      dataset_names[target.value] = dataset_names[node.value.value]


class PlanRewriter(libcst.CSTTransformer):

  def __init__(
    self,
    erased_params: dict[str, set[str]],
    erased_returns: dict[str, str],
    constants: dict[str, dict[str, object]],
    const_types: dict[str, str],
    qualifiers: set[str],
    macros: dict[str, object],
    macro_bare: set[str],
    method_symbols: dict[str, MethodSymbols] | None = None,
    source_path: str | None = None,
    model_class_name: str | None = None,
  ):
    super().__init__()
    self._erased = erased_params
    self._ret_erased = erased_returns
    self._constants = constants
    self._const_types = const_types
    self._qualifiers = qualifiers
    self._macros = macros
    self._macro_bare = macro_bare
    self._method_symbols = method_symbols or {}
    self._source_path = source_path
    self._model_class_name = model_class_name
    self._dataset_names: dict[str, dict[str, str]] = {}
    self._current_datasets: dict[str, object] = {}
    self._method: str | None = None
    self._depth = 0
    self._state_stack: list[tuple] = []
    self._remove_current = False
    self._class_stack: list[str] = []

  def visit_ClassDef(self, node: libcst.ClassDef) -> bool:
    self._class_stack.append(node.name.value)
    return True

  def leave_ClassDef(
    self, original_node: libcst.ClassDef, updated_node: libcst.ClassDef,
  ) -> libcst.ClassDef:
    self._class_stack.pop()
    return updated_node

  def visit_FunctionDef(self, node: libcst.FunctionDef) -> bool:
    for dec in node.decorators:
      dec_node = dec.decorator
      name = None
      if isinstance(dec_node, libcst.Name):
        name = dec_node.value
      elif isinstance(dec_node, libcst.Attribute):
        name = dec_node.attr.value
      if name in ("staticmethod", "classmethod"):
        self._remove_current = True
        return False

    self._remove_current = False
    self._state_stack.append((
      self._method, self._depth,
      dict(self._dataset_names), dict(self._current_datasets),
    ))
    top = self._depth == 0
    self._depth += 1
    if top:
      self._method = node.name.value
      method_sym = self._method_symbols.get(node.name.value)
      if method_sym and method_sym.datasets:
        self._dataset_names = {
          p: ds.field_types for p, ds in method_sym.datasets.items()
        }
        self._current_datasets = dict(method_sym.datasets)
      else:
        self._dataset_names = {}
        self._current_datasets = {}
    return True

  def leave_FunctionDef(
    self, original_node: libcst.FunctionDef, updated_node: libcst.FunctionDef,
  ) -> libcst.FunctionDef | libcst.RemovalSentinel:
    if self._remove_current:
      self._remove_current = False
      return libcst.RemovalSentinel.REMOVE

    prev_method, prev_depth, prev_ds, prev_cur = self._state_stack.pop()
    top = self._depth == prev_depth + 1
    self._depth = prev_depth

    new_params = list(updated_node.params.params)
    for i, param in enumerate(new_params):
      if param.annotation is not None:
        new_ann = self._rewrite_ann(param.name.value, param.annotation.annotation)
        if new_ann is not param.annotation.annotation:
          new_params[i] = param.with_changes(
            annotation=param.annotation.with_changes(annotation=new_ann)
          )

    if top and self._is_model_source(updated_node.name.value):
      new_params = self._order_source_params(new_params)

    new_returns = updated_node.returns
    if top and updated_node.name.value in self._ret_erased and updated_node.returns:
      new_returns = updated_node.returns.with_changes(annotation=_dict_tensor_ann())

    body = updated_node.body
    if isinstance(body, libcst.IndentedBlock):
      new_stmts = self._expand_body(list(body.body))
      if new_stmts is not None:
        body = body.with_changes(body=new_stmts)
    elif isinstance(body, libcst.SimpleStatementSuite):
      wrapped = [libcst.SimpleStatementLine(body=list(body.body))]
      new_stmts = self._expand_body(wrapped)
      if new_stmts is not None:
        body = libcst.IndentedBlock(body=new_stmts)

    result = updated_node.with_changes(
      params=updated_node.params.with_changes(params=new_params),
      returns=new_returns,
      body=body,
    )

    self._method = prev_method
    self._dataset_names = prev_ds
    self._current_datasets = prev_cur

    return result

  def leave_Assign(
    self, original_node: libcst.Assign, updated_node: libcst.Assign,
  ) -> libcst.Assign:
    _propagate_dataset_alias(self._dataset_names, updated_node)
    return updated_node

  def _is_model_source(self, method_name: str) -> bool:
    return (
      method_name == "source"
      and self._model_class_name is not None
      and self._class_stack[-1:] == [self._model_class_name]
    )

  def _order_source_params(self, params: list[libcst.Param]) -> list[libcst.Param]:
    # The agent reads config.json `datasets` through a std::map and binds
    # source() args positionally, so emit params sorted by dataset class name.
    slots = [i for i, p in enumerate(params) if p.name.value in self._current_datasets]
    if len(slots) < 2:
      return params
    ordered = sorted(
      (params[i].name.value for i in slots),
      key=lambda pname: self._current_datasets[pname].class_name,
    )
    result = list(params)
    for slot, pname in zip(slots, ordered):
      result[slot] = result[slot].with_changes(name=libcst.Name(pname))
    return result

  def _rewrite_ann(self, param: str, ann: libcst.BaseExpression) -> libcst.BaseExpression:
    if param in self._erased:
      return _dict_tensor_ann()
    if param in self._current_datasets:
      return _dataset_class_ann()
    if isinstance(ann, libcst.Name) and ann.value in self._const_types:
      return libcst.Name(self._const_types[ann.value])
    if (isinstance(ann, libcst.Attribute)
        and isinstance(ann.value, libcst.Name)
        and ann.value.value in self._qualifiers
        and ann.attr.value in self._const_types):
      return libcst.Name(self._const_types[ann.attr.value])
    return ann

  def leave_Attribute(
    self, original_node: libcst.Attribute, updated_node: libcst.Attribute,
  ) -> libcst.BaseExpression:
    attr_name = updated_node.attr.value if isinstance(updated_node.attr, libcst.Name) else str(updated_node.attr)
    if isinstance(updated_node.value, libcst.Name):
      name_id = updated_node.value.value
      if name_id in self._dataset_names:
        rewritten = _rewrite_dataset_field(updated_node, self._dataset_names, self._source_path)
        if rewritten is not None:
          return rewritten
      fields = self._erased.get(name_id)
      if fields and attr_name in fields:
        return libcst.Subscript(
          value=updated_node.value,
          slice=[libcst.SubscriptElement(libcst.Index(libcst.SimpleString(f'"{attr_name}"')))],
        )
      members = self._constants.get(name_id)
      if members and attr_name in members:
        return _cst_constant(members[attr_name])
    if (isinstance(updated_node.value, libcst.Attribute)
        and isinstance(updated_node.value.value, libcst.Name)
        and updated_node.value.value.value in self._qualifiers):
      inner_attr = updated_node.value.attr.value if isinstance(updated_node.value.attr, libcst.Name) else str(updated_node.value.attr)
      members = self._constants.get(inner_attr)
      if members and attr_name in members:
        return _cst_constant(members[attr_name])
    return updated_node

  def leave_Return(
    self, original_node: libcst.Return, updated_node: libcst.Return,
  ) -> libcst.Return:
    cls_name = self._ret_erased.get(self._method)
    if (cls_name and updated_node.value
        and isinstance(updated_node.value, libcst.Call)
        and isinstance(updated_node.value.func, libcst.Name)
        and updated_node.value.func.value == cls_name):
      call = updated_node.value
      if any(a.star == "**" for a in call.args):
        return updated_node
      positional = [a for a in call.args if a.keyword is None and a.star == ""]
      if positional:
        raise ValueError(
          f"Return of {cls_name}(...) must use keyword arguments only."
        )
      kw_args = [a for a in call.args if a.keyword is not None]
      elements = []
      for i, kw in enumerate(kw_args):
        el = libcst.DictElement(
          key=libcst.SimpleString(f'"{kw.keyword.value}"'),
          value=kw.value,
        )
        if i < len(kw_args) - 1:
          el = el.with_changes(comma=libcst.Comma(whitespace_after=libcst.SimpleWhitespace(" ")))
        elements.append(el)
      return updated_node.with_changes(
        value=libcst.Dict(elements),
      )
    return updated_node

  def _is_macro(self, call: libcst.Call, name: str) -> bool:
    if isinstance(call.func, libcst.Name) and call.func.value == name:
      return name in self._macro_bare
    if (isinstance(call.func, libcst.Attribute)
        and isinstance(call.func.value, libcst.Name)
        and call.func.value.value in self._qualifiers
        and call.func.attr.value == name):
      return True
    return False

  def _expand_body(self, body: list) -> list | None:
    out = []
    changed = False
    for stmt in body:
      call = self._extract_expr_call(stmt)
      if call is not None:
        expanded = False
        for name, macro in self._macros.items():
          if hasattr(macro, 'expand_stmt') and self._is_macro(call, name):
            expanded_stmts = macro.expand_stmt(call)
            out.extend(expanded_stmts)
            changed = True
            expanded = True
            break
        if not expanded:
          out.append(stmt)
      else:
        out.append(stmt)
    return out if changed else None

  def _extract_expr_call(self, stmt) -> libcst.Call | None:
    if isinstance(stmt, libcst.SimpleStatementLine):
      if len(stmt.body) == 1 and isinstance(stmt.body[0], libcst.Expr):
        val = stmt.body[0].value
        if isinstance(val, libcst.Call):
          return val
    return None

  def leave_Call(
    self, original_node: libcst.Call, updated_node: libcst.Call,
  ) -> libcst.BaseExpression:
    for name, macro in self._macros.items():
      if hasattr(macro, 'expand_expr') and self._is_macro(updated_node, name):
        return macro.expand_expr(updated_node)
    return updated_node


class _LoadMacro:
  def __init__(self, param_paths: list[str]):
    self._paths = param_paths

  def expand_stmt(self, call: libcst.Call) -> list:
    _validate_self_arg(call, "load_params")
    if len(call.args) < 2:
      raise ValueError("load_params(self, X) requires 2 args")
    arg_expr = call.args[1].value
    if not self._paths:
      return []
    # Guard the copies on a non-None source so an Optional/absent params dict
    # leaves the agent's compiled model weights untouched (iteration-1 seeding).
    tmp = libcst.Name("__ifed_load_params")
    assign = libcst.SimpleStatementLine(body=[
      libcst.Assign(targets=[libcst.AssignTarget(target=tmp)], value=arg_expr),
    ])
    guard = libcst.If(
      test=libcst.Comparison(
        left=tmp,
        comparisons=[libcst.ComparisonTarget(
          operator=libcst.IsNot(), comparator=libcst.Name("None"))],
      ),
      body=libcst.IndentedBlock(body=[_load_stmt(path, tmp) for path in self._paths]),
    )
    return [assign, guard]


class _DumpMacro:
  def __init__(self, param_paths: list[str], use_grads: bool):
    self._paths = param_paths
    self._grads = use_grads

  def expand_expr(self, call: libcst.Call) -> libcst.BaseExpression:
    _validate_self_arg(call, "dump_params")
    return _dump_dict_expr(self._paths, self._grads)


class _FreeFunctionRewriter(libcst.CSTTransformer):
  """Single pass over the module; dataset scope is keyed by function name."""

  def __init__(self, free_functions: dict[str, FreeFunctionSymbols], source_path: str | None = None):
    super().__init__()
    self._free_functions = free_functions
    self._source_path = source_path
    self._ds_params: set[str] = set()
    self._dataset_names: dict[str, dict[str, str]] = {}
    self._depth = 0
    self._state_stack: list[tuple] = []

  def visit_FunctionDef(self, node: libcst.FunctionDef) -> bool:
    self._state_stack.append((self._ds_params, dict(self._dataset_names)))
    top = self._depth == 0
    self._depth += 1
    if top:
      sym = self._free_functions.get(node.name.value)
      if sym is not None and sym.datasets:
        self._ds_params = set(sym.datasets.keys())
        self._dataset_names = {p: ds.field_types for p, ds in sym.datasets.items()}
      else:
        self._ds_params = set()
        self._dataset_names = {}
    return True

  def leave_FunctionDef(
    self, original_node: libcst.FunctionDef, updated_node: libcst.FunctionDef,
  ) -> libcst.FunctionDef:
    new_params = list(updated_node.params.params)
    changed = False
    for i, param in enumerate(new_params):
      if param.name.value in self._ds_params and param.annotation is not None:
        new_params[i] = param.with_changes(
          annotation=param.annotation.with_changes(annotation=_dataset_class_ann())
        )
        changed = True
    result = updated_node
    if changed:
      result = updated_node.with_changes(
        params=updated_node.params.with_changes(params=new_params)
      )
    self._ds_params, self._dataset_names = self._state_stack.pop()
    self._depth -= 1
    return result

  def leave_Assign(
    self, original_node: libcst.Assign, updated_node: libcst.Assign,
  ) -> libcst.Assign:
    _propagate_dataset_alias(self._dataset_names, updated_node)
    return updated_node

  def leave_Attribute(
    self, original_node: libcst.Attribute, updated_node: libcst.Attribute,
  ) -> libcst.BaseExpression:
    if isinstance(updated_node.value, libcst.Name):
      rewritten = _rewrite_dataset_field(updated_node, self._dataset_names, self._source_path)
      if rewritten is not None:
        return rewritten
    return updated_node


class _CalledNameCollector(libcst.CSTVisitor):
  def __init__(self):
    self.names: set[str] = set()

  def visit_Call(self, node: libcst.Call) -> None:
    if isinstance(node.func, libcst.Name):
      self.names.add(node.func.value)


def _collect_called_names(tree: libcst.Module) -> set[str]:
  collector = _CalledNameCollector()
  tree.visit(collector)
  return collector.names


def _is_plan_local(fn, plan_dir: str) -> bool:
  src_file = inspect.getsourcefile(fn)
  if not src_file:
    return False
  return _is_local_path(src_file, plan_dir)


def _scan_local_functions(plan_dir: str) -> dict[str, dict[str, object]]:
  funcs_by_mod: dict[str, dict[str, object]] = {}
  for mod in set(sys.modules.values()):
    src = getattr(mod, '__file__', None)
    if not src or not _is_local_path(src, plan_dir):
      continue
    mod_funcs: dict[str, object] = {}
    for name in dir(mod):
      obj = getattr(mod, name, None)
      if (callable(obj) and not isinstance(obj, type)
          and inspect.isfunction(obj)
          and _is_plan_local(obj, plan_dir)):
        mod_funcs[name] = obj
    if mod_funcs:
      funcs_by_mod[mod.__name__] = mod_funcs
  return funcs_by_mod


def _resolve_function(name: str, caller_mod: str, funcs_by_mod: dict[str, dict[str, object]]) -> object | None:
  mf = funcs_by_mod.get(caller_mod, {})
  if name in mf:
    return mf[name]
  for mf in funcs_by_mod.values():
    if name in mf:
      return mf[name]
  return None


def _discover_functions(
  entry_fns: list[object],
  plan_dir: str,
  caller_module: str | None = None,
  exclude_names: set[str] | None = None,
) -> list[tuple[str, object]]:
  funcs_by_mod = _scan_local_functions(plan_dir)
  if not funcs_by_mod:
    return []

  exclude = exclude_names or set()
  queue: list[tuple[str, str]] = []
  for fn in entry_fns:
    try:
      fn_source = textwrap.dedent(inspect.getsource(fn))
      fn_tree = libcst.parse_module(fn_source)
    except (OSError, TypeError):
      continue
    fn_mod = caller_module or getattr(fn, '__module__', '')
    for called in _collect_called_names(fn_tree):
      if called not in exclude:
        queue.append((called, fn_mod))

  needed: dict[str, object] = {}
  called_cache: dict[str, set[str]] = {}
  while queue:
    name, caller_mod = queue.pop()
    if name in needed:
      continue
    fn = _resolve_function(name, caller_mod, funcs_by_mod)
    if fn is None:
      continue
    needed[name] = fn
    try:
      fn_source = textwrap.dedent(inspect.getsource(fn))
      fn_tree = libcst.parse_module(fn_source)
    except (OSError, TypeError):
      called_cache[name] = set()
      continue
    calls = _collect_called_names(fn_tree)
    called_cache[name] = calls
    for child_name in calls:
      if child_name not in needed:
        queue.append((child_name, fn.__module__))

  if not needed:
    return []

  def _deps(name):
    return (called_cache.get(name, set()) & needed.keys()) - {name}

  return _topo_sort(
    {name: (name, fn) for name, fn in needed.items()},
    _deps,
  )


def _discover_free_functions(model_class, plan_module, plan_dir: str | None = None) -> list[tuple[str, object]]:
  if plan_module is None or not plan_dir:
    return []
  return _discover_functions(
    entry_fns=[model_class],
    plan_dir=plan_dir,
    caller_module=model_class.__module__,
  )


def _export_method(cls, method_name: str) -> None:
  method = getattr(cls, method_name)
  if not getattr(method, '_torchscript_modifier', None):
    setattr(cls, method_name, torch.jit.export(method))


def _generate_wrapper_from_analysis(model_class, analysis: AnalysisResult,
                                     plan_dir: str | None = None,
                                     compile_dir: str | None = None):
  import pathlib
  import shutil

  st = analysis.symbol_table

  if compile_dir is None:
    compile_dir = os.path.join(os.path.dirname(os.path.abspath(__file__)), ".compile")
  os.makedirs(compile_dir, exist_ok=True)

  erased_params: dict[str, set[str]] = {}
  erased_returns: dict[str, str] = {}
  for method_name, msym in st.methods.items():
    for pname, dc in msym.dataclasses.items():
      erased_params.setdefault(pname, set()).update(dc.field_names)
    if msym.return_dataclass is not None:
      erased_returns[method_name] = msym.return_dataclass

  constants: dict[str, dict[str, object]] = {
    name: es.members for name, es in st.enums.items()
  }

  macros: dict[str, object] = {}
  if st.macro_info is not None:
    macros["load_params"] = _LoadMacro(st.macro_info.param_paths)
    macros["dump_params"] = _DumpMacro(st.macro_info.param_paths, st.macro_info.use_grads)

  model_file = os.path.realpath(inspect.getsourcefile(model_class) or "")

  rewriter_args = dict(
    erased_params=erased_params,
    erased_returns=erased_returns,
    constants=constants,
    const_types=st.enum_types,
    qualifiers=st.qualifiers,
    macros=macros,
    macro_bare=st.macro_bare,
    method_symbols=st.methods,
    model_class_name=model_class.__name__,
  )
  dataset_fns = {name: s for name, s in analysis.free_functions.items() if s.datasets}

  for py_file in sorted(pathlib.Path(plan_dir).glob("*.py")):
    if py_file.name.startswith("_"):
      continue
    out_path = os.path.join(compile_dir, py_file.name)
    with open(str(py_file), "r") as f:
      tree = libcst.parse_module(f.read())
    src_path = str(py_file.resolve())
    tree = tree.visit(PlanRewriter(**rewriter_args, source_path=src_path))
    if dataset_fns:
      tree = tree.visit(_FreeFunctionRewriter(dataset_fns, source_path=src_path))
    with open(out_path, "w") as f:
      f.write(tree.code)

  model_mod_name = os.path.splitext(os.path.basename(model_file))[0]
  if compile_dir not in sys.path:
    sys.path.insert(0, compile_dir)
  wrapper_mod_name = f"_ifed_work_{model_mod_name}"
  spec = importlib.util.spec_from_file_location(
    wrapper_mod_name, os.path.join(compile_dir, os.path.basename(model_file)))
  mod = importlib.util.module_from_spec(spec)
  sys.modules[wrapper_mod_name] = mod
  spec.loader.exec_module(mod)
  wrapper_cls = getattr(mod, model_class.__name__)

  is_collect = analysis.config_json.get("flow", {}).get("kind") == "collect"
  if is_collect and 'forward' not in vars(wrapper_cls):
    def _dummy_forward(self) -> torch.Tensor:
      return torch.tensor(0)
    wrapper_cls.forward = _dummy_forward
  required_methods = ['source', 'load', 'dump'] if is_collect else ['source', 'loss', 'load', 'dump']
  for method_name in required_methods:
    assert hasattr(wrapper_cls, method_name), f"Generated wrapper missing required '{method_name}' method"
    _export_method(wrapper_cls, method_name)

  for method_name, msym in st.methods.items():
    if msym.datasets and hasattr(wrapper_cls, method_name):
      _export_method(wrapper_cls, method_name)

  if analysis.evaluate_present:
    assert hasattr(wrapper_cls, 'evaluate'), "Generated wrapper missing required 'evaluate' method"
    _export_method(wrapper_cls, 'evaluate')

  return wrapper_cls()


def _attr_chain(path: str) -> libcst.BaseExpression:
  node: libcst.BaseExpression = libcst.Name("self")
  for part in path.split("."):
    if part.isdigit():
      node = libcst.Subscript(
        value=node,
        slice=[libcst.SubscriptElement(libcst.Index(libcst.Integer(part)))],
      )
    else:
      node = libcst.Attribute(value=node, attr=libcst.Name(part))
  return node


def _load_stmt(path: str, arg_expr: libcst.BaseExpression) -> libcst.SimpleStatementLine:
  target = _attr_chain(path)
  return libcst.SimpleStatementLine(body=[
    libcst.Expr(value=libcst.Call(
      func=libcst.Attribute(
        value=libcst.Attribute(value=target, attr=libcst.Name("data")),
        attr=libcst.Name("copy_"),
      ),
      args=[libcst.Arg(value=libcst.Subscript(
        value=arg_expr,
        slice=[libcst.SubscriptElement(libcst.Index(libcst.SimpleString(f'"{path}"')))],
      ))],
    )),
  ])


def _detach_clone(expr: libcst.BaseExpression) -> libcst.BaseExpression:
  return libcst.Call(
    func=libcst.Attribute(
      value=libcst.Call(
        func=libcst.Attribute(value=expr, attr=libcst.Name("detach")),
        args=[],
      ),
      attr=libcst.Name("clone"),
    ),
    args=[],
  )


def _dump_dict_expr(param_paths: list[str], use_grads: bool) -> libcst.BaseExpression:
  elements: list[libcst.DictElement] = []
  for i, path in enumerate(param_paths):
    base = _attr_chain(path)
    if use_grads:
      target = libcst.Attribute(value=base, attr=libcst.Name("grad"))
    else:
      target = base
    el = libcst.DictElement(
      key=libcst.SimpleString(f'"{path}"'),
      value=_detach_clone(target),
    )
    if i < len(param_paths) - 1:
      el = el.with_changes(comma=libcst.Comma(whitespace_after=libcst.SimpleWhitespace(" ")))
    elements.append(el)
  return libcst.Dict(elements)
