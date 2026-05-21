"""Converter compilation: Dataset transformations -> TorchScript .pt files."""

import ast
import importlib.util
import inspect
import os
import sys
import textwrap
from typing import get_type_hints

import torch

from ifed_compiler.duck import is_dataset_class, is_dataset_meta
from ifed_compiler.rewriter import _ConverterRewriter, _dict_tensor_ann


def _topo_sort_converters(converters: dict) -> list[str]:
  targets_with_sources: dict[str, list[str]] = {}
  for name, info in converters.items():
    targets_with_sources[name] = [
      entry["dataset"] for entry in info.get("source_datasets", [])
    ]

  ordered: list[str] = []
  visited: set[str] = set()
  in_progress: set[str] = set()

  def _visit(name: str) -> None:
    if name in visited:
      return
    if name in in_progress:
      return
    in_progress.add(name)
    for src in targets_with_sources.get(name, []):
      if src in targets_with_sources:
        _visit(src)
    in_progress.discard(name)
    visited.add(name)
    ordered.append(name)

  for name in converters:
    _visit(name)

  return ordered


def _get_converter_dataset_params(callable_obj, is_class: bool) -> tuple[dict[str, set[str]], dict[str, set[str]]]:
  fn = callable_obj.__call__ if is_class else callable_obj
  try:
    hints = get_type_hints(fn)
  except Exception:
    hints = {}
  sig = inspect.signature(fn)
  result: dict[str, set[str]] = {}
  string_fields: dict[str, set[str]] = {}
  for pname, _ in sig.parameters.items():
    if pname == "self":
      continue
    phint = hints.get(pname)
    if phint is not None and is_dataset_meta(phint) and is_dataset_class(phint):
      result[pname] = {f.name for f in phint._get_fields()}
      str_names = {f.name for f in phint._get_fields() if f.dtype == str}
      if str_names:
        string_fields[pname] = str_names
  return result, string_fields


def _compile_converters(plan_module, converters: dict, record_classes: dict[str, type], output_dir: str) -> None:
  converters_dir = os.path.join(output_dir, "converters")
  os.makedirs(converters_dir, exist_ok=True)

  order = _topo_sort_converters(converters)

  for target_name in order:
    conv_info = converters[target_name]
    callable_name = conv_info["callable_name"]
    is_class = conv_info["is_class"]

    callable_obj = getattr(plan_module, callable_name, None)
    if callable_obj is None:
      raise ValueError(
        f"Converter '{callable_name}' for target '{target_name}' not found in plan module"
      )

    dataset_params, string_fields = _get_converter_dataset_params(callable_obj, is_class)

    try:
      if is_class:
        scripted = _compile_class_converter(
          callable_obj, callable_name, target_name, dataset_params, string_fields, converters_dir,
        )
      else:
        scripted = _compile_fn_converter(
          callable_obj, callable_name, target_name, dataset_params, string_fields, converters_dir,
        )

      pt_path = os.path.join(converters_dir, f"{target_name}.pt")
      torch.jit.save(scripted, pt_path)
      print(f"  Compiled converter: {callable_name} -> {pt_path}", file=sys.stderr)
    except Exception as e:
      err_msg = str(e).strip().split('\n')[0]
      raise ValueError(
        f"Failed to compile converter '{callable_name}' for '{target_name}' to TorchScript: {err_msg}"
      ) from e


def _compile_fn_converter(fn, callable_name: str, target_name: str,
                          dataset_params: dict[str, set[str]],
                          string_fields: dict[str, set[str]], output_dir: str):
  src = textwrap.dedent(inspect.getsource(fn))
  tree = ast.parse(src)

  multi_source = len(dataset_params) > 1
  rewriter = _ConverterRewriter(dataset_params, target_name, string_fields, multi_source=multi_source)
  tree = rewriter.visit(tree)
  ast.fix_missing_locations(tree)

  new_source = ast.unparse(tree)

  preamble = (
    "import torch\n"
    "from typing import Dict\n"
    "from ifed import StringColumn\n"
    "\n"
  )
  full_source = preamble + new_source

  src_path = os.path.join(output_dir, f"{target_name}.py")
  with open(src_path, "w") as f:
    f.write(full_source)

  spec = importlib.util.spec_from_file_location(f"_converter_{target_name}", src_path)
  mod = importlib.util.module_from_spec(spec)
  spec.loader.exec_module(mod)

  fn_obj = getattr(mod, callable_name)
  return torch.jit.script(fn_obj)


def _compile_class_converter(cls, callable_name: str, target_name: str,
                             dataset_params: dict[str, set[str]],
                             string_fields: dict[str, set[str]], output_dir: str):
  instance = cls()

  tensor_attrs: dict[str, torch.Tensor] = {}
  for attr_name in vars(instance):
    val = getattr(instance, attr_name)
    if isinstance(val, torch.Tensor):
      tensor_attrs[attr_name] = val

  call_method = getattr(cls, "__call__")
  call_src = textwrap.dedent(inspect.getsource(call_method))
  call_tree = ast.parse(call_src)

  multi_source = len(dataset_params) > 1
  rewriter = _ConverterRewriter(dataset_params, target_name, string_fields, multi_source=multi_source)
  call_tree = rewriter.visit(call_tree)
  ast.fix_missing_locations(call_tree)

  for node in ast.walk(call_tree):
    if isinstance(node, ast.FunctionDef) and node.name == "__call__":
      node.name = "forward"

  call_source = ast.unparse(call_tree)

  buffer_lines = []
  for attr_name, tensor_val in tensor_attrs.items():
    shape = list(tensor_val.shape)
    buffer_lines.append(f"        self.{attr_name}: torch.Tensor = torch.zeros({shape})")

  init_body = "        super().__init__()\n"
  if buffer_lines:
    init_body += "\n".join(buffer_lines) + "\n"
  else:
    init_body += "        pass\n"

  forward_indented = "\n".join("    " + line for line in call_source.strip().split("\n"))

  preamble = (
    "import torch\n"
    "import torch.nn as nn\n"
    "from typing import Dict\n"
    "from ifed import StringColumn\n"
    "\n"
  )
  class_source = (
    f"class Converter(nn.Module):\n"
    f"    def __init__(self):\n"
    f"{init_body}"
    f"{forward_indented}\n"
  )
  full_source = preamble + class_source

  src_path = os.path.join(output_dir, f"{target_name}.py")
  with open(src_path, "w") as f:
    f.write(full_source)

  spec = importlib.util.spec_from_file_location(f"_converter_{target_name}", src_path)
  mod = importlib.util.module_from_spec(spec)
  spec.loader.exec_module(mod)

  wrapper_instance = mod.Converter()
  for attr_name, tensor_val in tensor_attrs.items():
    getattr(wrapper_instance, attr_name).data.copy_(tensor_val)

  return torch.jit.script(wrapper_instance)
