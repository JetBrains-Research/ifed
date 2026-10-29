import ctypes
import json
import runpy
import subprocess
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import Mock

import pytest
import torch

import ifed_agent_abi as abi
from ifed_agent_abi import _bindings, _platform
from ifed import agent
from ifed._failures import AgentExecutionError

ROOT = Path(__file__).resolve().parents[5]
NATIVE = ROOT / 'engine/pytorch/agent'


def test_generated_interfaces_match_manifest():
  generator = runpy.run_path(str(NATIVE / 'generate_bindings.py'))
  header, bindings = generator['render'](json.loads((NATIVE / 'native-api.json').read_text()))
  assert (NATIVE / 'src/main/cpp/training_loop.h').read_text() == header
  assert Path(_bindings.__file__).read_text() == bindings


@pytest.mark.parametrize('stale', ['header.h', 'bindings.py'])
def test_check_rejects_stale_outputs_without_overwriting_them(tmp_path, stale):
  generate = runpy.run_path(str(NATIVE / 'generate_bindings.py'))['generate']
  header, bindings = tmp_path / 'header.h', tmp_path / 'bindings.py'
  args = (NATIVE / 'native-api.json', header, bindings)
  generate(*args)
  generate(*args, check=True)
  target = tmp_path / stale
  target.write_text('stale')
  with pytest.raises(SystemExit, match='is stale'):
    generate(*args, check=True)
  assert target.read_text() == 'stale'


def test_manifest_signature_changes_update_both_interfaces_and_identity():
  render = runpy.run_path(str(NATIVE / 'generate_bindings.py'))['render']
  manifest = json.loads((NATIVE / 'native-api.json').read_text())
  header, bindings = render(manifest)
  next(item for item in manifest['functions'] if item['name'] == 'pytorch_train')['args'].append(['seed', 'int'])
  new_header, new_bindings = render(manifest)
  assert 'int seed' in new_header and new_header != header
  before, after = {}, {}
  exec(bindings, before)
  exec(new_bindings, after)
  assert after['SIGNATURES']['pytorch_train'][1] == [*before['SIGNATURES']['pytorch_train'][1], ctypes.c_int]
  assert after['ABI'] != before['ABI']


@pytest.mark.parametrize('fault', ['unknown_type', 'void_argument', 'duplicate_function', 'duplicate_argument'])
def test_invalid_manifest_is_rejected(fault):
  render = runpy.run_path(str(NATIVE / 'generate_bindings.py'))['render']
  manifest = json.loads((NATIVE / 'native-api.json').read_text())
  train = next(item for item in manifest['functions'] if item['name'] == 'pytorch_train')
  if fault == 'unknown_type':
    train['returns'] = 'unknown'
  elif fault == 'void_argument':
    train['args'].append(['invalid', 'void'])
  elif fault == 'duplicate_function':
    manifest['functions'].append(train)
  else:
    train['args'].append(train['args'][0])
  with pytest.raises(ValueError, match='Unsupported type|Duplicate name'):
    render(manifest)


def test_header_is_usable_from_c():
  subprocess.run(['cc', '-x', 'c', '-fsyntax-only', '-'],
                 input=f'#include "{NATIVE / "src/main/cpp/training_loop.h"}"\n',
                 text=True, check=True, capture_output=True)


@pytest.mark.parametrize('system,machine,name', [
  ('Darwin', 'arm64', 'libpytorch_agent_bridge_play-osx-aarch64.dylib'),
  ('Linux', 'x86_64', 'libpytorch_agent_bridge_play-linux-x86_64.so'),
  ('Linux', 'amd64', 'libpytorch_agent_bridge_play-linux-x86_64.so'),
  ('Linux', 'aarch64', 'libpytorch_agent_bridge_play-linux-aarch64.so'),
  ('Linux', 'arm64', 'libpytorch_agent_bridge_play-linux-aarch64.so'),
])
def test_platform_selection_is_exact(monkeypatch, tmp_path, system, machine, name):
  monkeypatch.setattr(_platform.platform, 'system', lambda: system)
  monkeypatch.setattr(_platform.platform, 'machine', lambda: machine)
  monkeypatch.setenv('IFED_BRIDGE_PATH', str(tmp_path))
  (tmp_path / 'libpytorch_agent_bridge_play-old.so').touch()
  (tmp_path / 'libpytorch_agent_bridge_play-wrong.dylib').touch()
  with pytest.raises(FileNotFoundError):
    abi._find_native_lib()
  (tmp_path / name).touch()
  assert abi._find_native_lib() == str(tmp_path / name)


@pytest.mark.parametrize('system,machine', [('Darwin', 'x86_64'), ('Windows', 'AMD64'), ('Linux', 'riscv64')])
def test_unsupported_platform_fails_explicitly(monkeypatch, system, machine):
  monkeypatch.setattr(_platform.platform, 'system', lambda: system)
  monkeypatch.setattr(_platform.platform, 'machine', lambda: machine)
  with pytest.raises(RuntimeError, match='Unsupported platform'):
    abi._find_native_lib()


@pytest.mark.parametrize('override', [None, ''])
def test_wheel_uses_bundled_library(monkeypatch, tmp_path, override):
  set_override(monkeypatch, override)
  package = tmp_path / 'site-packages/ifed_agent_abi'
  monkeypatch.setattr(abi, '__file__', str(package / '__init__.py'))
  native = package / '_native'
  native.mkdir(parents=True)
  library = native / _platform.bridge_library_name()
  library.touch()
  assert abi._find_native_lib() == str(library)


def set_override(monkeypatch, override):
  if override is None:
    monkeypatch.delenv('IFED_BRIDGE_PATH', raising=False)
  else:
    monkeypatch.setenv('IFED_BRIDGE_PATH', override)


@pytest.fixture
def source_package(monkeypatch, tmp_path):
  workspace = tmp_path / 'repo/engine/pytorch/python'
  project = workspace / 'abi/agent'
  package = project / 'src/ifed_agent_abi'
  package.mkdir(parents=True)
  (project / 'pyproject.toml').touch()
  (project / 'hatch_build.py').touch()
  # Source detection must work outside the checkout, including through a symlink.
  link = tmp_path / 'source-link'
  link.symlink_to(package, target_is_directory=True)
  monkeypatch.setattr(abi, '__file__', str(link / '__init__.py'))
  monkeypatch.chdir(tmp_path)
  return package, workspace


@pytest.mark.parametrize('override', [None, ''])
@pytest.mark.parametrize('legacy', [False, True])
def test_source_requires_override_before_dlopen(monkeypatch, source_package, override, legacy):
  package, workspace = source_package
  native = package / '_native'
  if legacy:
    native.mkdir()
    (native / _platform.bridge_library_name()).write_bytes(b'stale bridge')
  set_override(monkeypatch, override)
  monkeypatch.setattr(abi, '_lib', None)
  load = Mock()
  monkeypatch.setattr(abi.ctypes, 'CDLL', load)
  with pytest.raises(RuntimeError, match='Source/editable.*requires IFED_BRIDGE_PATH') as error:
    abi.get_library()
  assert f'make -C "{workspace}" build-native' in str(error.value)
  assert str(workspace.parent / 'agent/build/native-libs') in str(error.value)
  assert ('can be removed' in str(error.value)) == legacy
  load.assert_not_called()
  assert abi._lib is None
  if legacy:
    assert (native / _platform.bridge_library_name()).read_bytes() == b'stale bridge'


def test_source_override_takes_precedence_and_does_not_fall_back(monkeypatch, source_package, tmp_path):
  package, _ = source_package
  native = package / '_native'
  native.mkdir()
  (native / _platform.bridge_library_name()).write_bytes(b'stale bridge')
  build = tmp_path / 'native-build'
  build.mkdir()
  monkeypatch.setenv('IFED_BRIDGE_PATH', str(build))
  with pytest.raises(FileNotFoundError):
    abi._find_native_lib()
  current = build / _platform.bridge_library_name()
  current.touch()
  assert abi._find_native_lib() == str(current)


def fake_library():
  lib = SimpleNamespace(**{name: (lambda *args: None) for name in _bindings.SIGNATURES})
  lib.pytorch_agent_abi = lambda: _bindings.ABI.encode()
  lib.pytorch_agent_torch_version = lambda: torch.__version__.split('+')[0].encode()
  return lib


@pytest.mark.parametrize('value', [None, b'old-contract'])
def test_mismatch_is_rejected_before_other_exports_are_bound(value):
  lib = SimpleNamespace(pytorch_agent_abi=lambda: value)
  with pytest.raises(RuntimeError, match='Incompatible IFED native ABI'):
    abi._check_library(lib, torch.__version__)


@pytest.mark.parametrize('missing', ['pytorch_agent_abi', 'pytorch_train', 'get_last_training_context'])
def test_missing_required_export_is_rejected(missing):
  lib = fake_library()
  delattr(lib, missing)
  with pytest.raises(RuntimeError, match='missing required ABI exports'):
    abi._check_library(lib, torch.__version__)


def test_incompatible_pytorch_version_is_rejected():
  lib = fake_library()
  lib.pytorch_agent_torch_version = lambda: b'1.0.0'
  with pytest.raises(RuntimeError, match='Incompatible native PyTorch version'):
    abi._check_library(lib, torch.__version__)


def test_failed_load_is_not_cached_and_can_be_retried(monkeypatch):
  good = fake_library()
  libraries = iter([SimpleNamespace(), good])
  loaded = []
  def load(path):
    loaded.append(path)
    return next(libraries)
  monkeypatch.setattr(abi, '_lib', None)
  monkeypatch.setattr(abi, '_find_native_lib', lambda: '/bridge')
  monkeypatch.setattr(abi.ctypes, 'CDLL', load)
  with pytest.raises(RuntimeError, match='missing required ABI exports'):
    abi.get_library()
  assert abi._lib is None
  assert abi.get_library() is good
  assert abi.get_library() is good
  assert loaded == ['/bridge', '/bridge']


def test_python_training_passes_exact_native_arguments(monkeypatch):
  received = []
  def train(model, config, state, dataset, output, device, progress, fallback):
    received.append((model, config, state, dataset, output, device, progress, fallback))
    return 0
  monkeypatch.setattr(agent, 'get_library', lambda: SimpleNamespace(pytorch_train=train, get_last_training_warnings=lambda: b"[]"))
  assert agent.train('model', 'config', 'input', 'dataset', 'output', device='cpu') == []
  assert received == [(b'model', b'config', b'input', b'dataset', b'output', b'cpu', 0, 0)]
  with pytest.raises(TypeError, match='cache_dir'):
    agent.train('model', 'config', 'input', 'dataset', 'output', cache_dir='/unused')


@pytest.mark.parametrize('declaration', ['', 'const char* pytorch_agent_abi(void) { return "old"; }'])
def test_real_incompatible_shared_library_fails_at_loader(monkeypatch, tmp_path, declaration):
  source = tmp_path / 'old.c'
  source.write_text(declaration + '\nint unrelated(void) { return 0; }\n')
  library = tmp_path / _platform.bridge_library_name()
  subprocess.run(['cc', '-shared', '-fPIC', str(source), '-o', str(library)], check=True, capture_output=True)
  monkeypatch.setattr(abi, '_lib', None)
  monkeypatch.setenv('IFED_BRIDGE_PATH', str(tmp_path))
  with pytest.raises(RuntimeError, match='missing required ABI exports|Incompatible IFED native ABI'):
    abi.get_library()
  assert abi._lib is None


def test_real_library_metadata_and_training_boundary(tmp_path):
  lib = abi.get_library()
  assert lib.pytorch_agent_abi() == _bindings.ABI.encode()
  assert lib.pytorch_agent_torch_version().decode() == torch.__version__.split('+')[0]
  assert lib.pytorch_train.argtypes == [ctypes.c_char_p] * 6 + [ctypes.c_int] * 2
  with pytest.raises(AgentExecutionError):
    agent.train(*(str(tmp_path / name) for name in ('missing-model', 'config', 'state', 'dataset', 'output')))
