import os
from pathlib import Path
import shutil
import subprocess
import sys
import zipfile

import pytest

from ifed_agent_abi._platform import bridge_library_name


PROJECT = Path(__file__).resolve().parents[2] / 'abi/agent'


@pytest.mark.parametrize('override', [None, '', 'override'])
def test_wheel_packages_selected_bridge_without_touching_source(tmp_path, override):
  project = tmp_path / 'repo/engine/pytorch/python/abi/agent'
  shutil.copytree(PROJECT, project, ignore=shutil.ignore_patterns('_native', '__pycache__', 'dist'))
  source_native = project / 'src/ifed_agent_abi/_native'
  source_native.mkdir()
  name = bridge_library_name()
  legacy = {name: b'stale source bridge', 'obsolete.so': b'obsolete source library'}
  for filename, content in legacy.items():
    (source_native / filename).write_bytes(content)

  default_build = tmp_path / 'repo/engine/pytorch/agent/build/native-libs'
  default_build.mkdir(parents=True)
  (default_build / name).write_bytes(b'default build bridge')
  selected_build = tmp_path / 'override'
  selected_build.mkdir()
  (selected_build / name).write_bytes(b'explicit build bridge')

  env = os.environ.copy()
  env.pop('IFED_BRIDGE_PATH', None)
  expected = b'default build bridge'
  if override is not None:
    env['IFED_BRIDGE_PATH'] = str(selected_build) if override else ''
    if override:
      expected = b'explicit build bridge'
  dist = tmp_path / 'dist'
  # Build isolation honors the package's hatchling<1.27 requirement, even when
  # the development workspace uses a newer Hatchling.
  result = subprocess.run(['uv', 'build', '--wheel', str(project), '--out-dir', str(dist)],
                          cwd=tmp_path, env=env, capture_output=True, text=True)
  assert result.returncode == 0, result.stdout + result.stderr
  wheel, = dist.glob('*.whl')
  installed = tmp_path / 'site-packages'
  with zipfile.ZipFile(wheel) as archive:
    payload = f'ifed_agent_abi/_native/{name}'
    assert [path for path in archive.namelist() if '/_native/' in path] == [payload]
    assert archive.read(payload) == expected
    archive.extractall(installed)
  assert {path.name: path.read_bytes() for path in source_native.iterdir()} == legacy

  # The installed wheel must resolve its bundle without the developer override
  # and importing the binding must not load Torch or the native library.
  env.pop('IFED_BRIDGE_PATH', None)
  subprocess.run([sys.executable, '-I', '-c', '''
import pathlib
import sys
sys.path.insert(0, sys.argv[1])
import ifed_agent_abi as abi
assert 'torch' not in sys.modules
assert abi._lib is None
assert pathlib.Path(abi._find_native_lib()).read_bytes() == bytes.fromhex(sys.argv[2])
''', str(installed), expected.hex()], cwd=tmp_path, env=env, check=True,
                 capture_output=True, text=True)
