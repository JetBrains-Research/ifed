#!/usr/bin/env python3
"""Verify the complete Python wheel set before public upload."""

import sys
import tomllib
from pathlib import Path
from zipfile import ZipFile


ROOT = Path(__file__).resolve().parents[2]
PYTHON = ROOT / "engine/pytorch/python"


def project_version(path):
    with (PYTHON / path / "pyproject.toml").open("rb") as source:
        project = tomllib.load(source)["project"]
    return project.get("version") or (PYTHON / "VERSION").read_text().strip()


def main(dist):
    expected = {
        f"ifed_server_abi-{project_version('abi/server')}-py3-none-any.whl",
        f"ifed-{project_version('sdk')}-py3-none-any.whl",
    }
    agent_version = project_version("abi/agent")
    expected.update(
        f"ifed_agent_abi-{agent_version}-py3-none-{platform}.whl"
        for platform in ("macosx_11_0_arm64", "manylinux_2_39_x86_64")
    )
    wheels = list(Path(dist).glob("*.whl"))
    actual = {wheel.name for wheel in wheels}
    if actual != expected or len(wheels) != len(expected):
        raise SystemExit(f"Unexpected release wheels: missing={expected - actual}, extra={actual - expected}")

    notices = (PYTHON / "abi/agent/THIRD_PARTY_NOTICES.txt").read_bytes()
    for wheel in wheels:
        with ZipFile(wheel) as archive:
            names = archive.namelist()
            if not any(name.endswith(".dist-info/licenses/LICENSE") for name in names):
                raise SystemExit(f"Missing IFED license: {wheel}")
            native = [name for name in names if "/_native/" in name and not name.endswith("/")]
            if wheel.name.startswith("ifed_agent_abi-"):
                if len(native) != 1 or not native[0].endswith((".dylib", ".so")):
                    raise SystemExit(f"Unexpected native payload: {wheel}: {native}")
                if archive.read("ifed_agent_abi/THIRD_PARTY_NOTICES.txt") != notices:
                    raise SystemExit(f"Outdated third-party notices: {wheel}")
                if any("libtorch" in name or "libc10" in name for name in names):
                    raise SystemExit(f"Bundled PyTorch library: {wheel}")
            elif native:
                raise SystemExit(f"Unexpected native payload: {wheel}: {native}")
    print(f"Verified {len(wheels)} Python release wheels")


if __name__ == "__main__":
    main(sys.argv[1])
