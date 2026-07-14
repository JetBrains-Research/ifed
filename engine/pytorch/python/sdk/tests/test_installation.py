"""Built SDK artifact coverage for the single public ``ifed`` namespace."""

import os
import subprocess
import sys
import zipfile
from pathlib import Path


SDK_DIR = Path(__file__).parents[1]


def test_sdk_wheel_exports_ifed_without_legacy_client(tmp_path):
  wheel_dir = tmp_path / "wheel"
  subprocess.run(
    ["uv", "build", "--wheel", "--out-dir", str(wheel_dir)],
    cwd=SDK_DIR,
    check=True,
    capture_output=True,
    text=True,
  )
  (wheel,) = wheel_dir.glob("ifed_sdk-*.whl")

  with zipfile.ZipFile(wheel) as archive:
    names = archive.namelist()
  assert any(name.startswith("ifed/") for name in names)
  assert not any(name.startswith("ifed_client/") for name in names)

  env = os.environ | {"PYTHONPATH": str(wheel)}
  result = subprocess.run(
    [
      sys.executable,
      "-c",
      "import ifed\n"
      "assert '.whl/ifed/' in ifed.__file__\n"
      "try:\n"
      "    import ifed_client\n"
      "except ModuleNotFoundError:\n"
      "    pass\n"
      "else:\n"
      "    raise AssertionError('ifed_client must not be installed')\n",
    ],
    cwd=tmp_path,
    env=env,
    check=True,
    capture_output=True,
    text=True,
  )
  assert result.stderr == ""