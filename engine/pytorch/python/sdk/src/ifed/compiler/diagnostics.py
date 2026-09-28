"""Retain public schema names and original source locations for agent failures."""

import ast
import os
from pathlib import Path
import re

import torch

_NAME = re.compile(r"[A-Za-z_][A-Za-z0-9_.-]{0,127}\Z")
_FRAME = re.compile(r'\s*File "([^"]+)", line (\d+)\n')
_SDK = Path(__file__).resolve().parents[1]


def _nodes(block):
  for node in list(block.nodes()):
    yield node
    for child in node.blocks():
      yield from _nodes(child)


def prepare(scripted, root=None):
  root = Path(root or os.getcwd()).resolve()
  sources, locations, outputs = {}, {}, set()

  def location(node):
    match = _FRAME.match(str(node.sourceRange()))
    if not match:
      return None
    path, line = Path(match[1]), int(match[2])
    if not path.is_absolute() or not path.is_relative_to(root) or _SDK in path.parents or 'site-packages' in path.parts:
      return None
    if path not in sources:
      try:
        tree = ast.parse(path.read_text())
        functions = [n for n in ast.walk(tree) if isinstance(n, (ast.FunctionDef, ast.AsyncFunctionDef))]
        public = path.relative_to(root).as_posix()
        if len(public) > 256 or not all(p not in ('.', '..') and re.fullmatch(r'[A-Za-z0-9_.-]+', p) for p in public.split('/')):
          sources[path] = None
          return None
        sources[path] = (public, functions)
      except (OSError, SyntaxError, UnicodeError):
        sources[path] = None
    if sources[path] is None:
      return None
    public, functions = sources[path]
    candidates = [f for f in functions if f.lineno <= line <= f.end_lineno]
    if not candidates:
      return None
    fn = max(candidates, key=lambda f: f.lineno)
    if not _NAME.fullmatch(fn.name):
      return None
    token = f'{path}:{line}'
    locations[token] = {'file': public, 'function': fn.name, 'line': line}
    return token

  for module in scripted.modules():
    for method in module._c._method_names():
      graph = module._c._get_method(method).graph
      torch._C._jit_pass_inline(graph)
      for node in _nodes(graph):
        token = location(node)
        if method == 'source' and node.kind() == 'prim::DictConstruct' and str(node.output().type()) == 'Dict[str, Tensor]':
          for key in list(node.inputs())[::2]:
            value = key.toIValue()
            if isinstance(value, str) and _NAME.fullmatch(value):
              outputs.add(value)
        if method == 'source' and node.kind() == 'aten::_set_item' and str(node.inputsAt(0).type()) == 'Dict[str, Tensor]':
          value = node.inputsAt(1).toIValue()
          if isinstance(value, str) and _NAME.fullmatch(value):
            outputs.add(value)
        if token and node.kind() == 'prim::RaiseException' and not node.hasAttribute('ifed_location'):
          node.i_('ifed_location', 1)
          with graph.insert_point_guard(node):
            argument = graph.insertConstant(token)
            marker = graph.create('ifed::failure_location', [argument], 0)
            graph.insertNode(marker)
      graph.lint()
  return {'locations': locations, 'outputs': sorted(outputs)}
