"""IFED native libs for PyTorch."""

import ctypes
import os
from pathlib import Path
from threading import Lock

from ._bindings import ABI, bind
from ._platform import bridge_library_name


def _is_source_package(package_dir: Path) -> bool:
  project = package_dir.parent.parent
  return (package_dir.parent.name == 'src'
          and (project / 'pyproject.toml').is_file()
          and (project / 'hatch_build.py').is_file())


def _find_native_lib() -> str:
  name = bridge_library_name()
  override = os.environ.get('IFED_BRIDGE_PATH')
  package_dir = Path(__file__).resolve().parent
  if override:
    directory = Path(override)
  else:
    directory = package_dir / '_native'
    if _is_source_package(package_dir):
      workspace = package_dir.parents[3]
      native_build = workspace.parent / 'agent/build/native-libs'
      legacy = f' Legacy source payload at {directory} is unused and can be removed.' if directory.exists() else ''
      raise RuntimeError(
        'Source/editable ifed-agent-abi requires IFED_BRIDGE_PATH. '
        f'Run make -C "{workspace}" build-native, then set IFED_BRIDGE_PATH to {native_build}.'
        + legacy
      )
  library = directory / name
  if not library.is_file():
    raise FileNotFoundError(f'{library.name} not found in {directory}. Set IFED_BRIDGE_PATH.')
  return str(library)


_lib = None
_load_lock = Lock()


def _check_library(lib, torch_version):
  try:
    query = lib.pytorch_agent_abi
    query.argtypes = []
    query.restype = ctypes.c_char_p
    actual = query()
    if actual != ABI.encode('ascii'):
      raise RuntimeError('Incompatible IFED native ABI. Rebuild or install matching ifed-agent-abi and native libraries.')
    bind(lib)
    native_torch = lib.pytorch_agent_torch_version()
    if native_torch != torch_version.split('+', 1)[0].encode('ascii'):
      raise RuntimeError('Incompatible native PyTorch version. Install the PyTorch version required by ifed-agent-abi.')
  except AttributeError as error:
    raise RuntimeError('IFED native library is missing required ABI exports. Rebuild or install matching native libraries.') from error


def get_library():
  global _lib
  with _load_lock:
    if _lib is None:
      import torch
      lib = ctypes.CDLL(_find_native_lib())
      _check_library(lib, torch.__version__)
      _lib = lib
    return _lib
