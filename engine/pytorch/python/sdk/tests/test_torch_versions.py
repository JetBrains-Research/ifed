import json
from pathlib import Path
import runpy
import subprocess
import sys

import pytest

pytest.importorskip("tomllib", reason="PyTorch build tooling requires Python 3.11+")

ROOT = Path(__file__).resolve().parents[5]
SCRIPT = ROOT / "engine/pytorch/python/check_torch_versions.py"
CHECKER = runpy.run_path(str(SCRIPT))


def write(root, path, dependencies=("torch==2.15.1",)):
    target = root / path
    target.parent.mkdir(parents=True, exist_ok=True)
    target.write_text('[tool.example]\nversion = "9.9.9"\ndependencies = ["torch==0.0.1"]\n'
                      f'[project]\ndependencies = {json.dumps(dependencies)}\n')
    return target


def matching_projects(root):
    for path in (CHECKER["ABI"], *CHECKER["CONSUMERS"]):
        write(root, path)


def test_reads_only_project_torch_dependency(tmp_path):
    target = write(tmp_path, CHECKER["ABI"], ["torchvision==0.1.0", " Torch == 2.15.1 "])
    assert CHECKER["read_version"](target) == "2.15.1"


@pytest.mark.parametrize("consumer", CHECKER["CONSUMERS"])
def test_mismatch_identifies_file_and_versions(tmp_path, consumer):
    matching_projects(tmp_path)
    write(tmp_path, consumer, ["torch==2.14.0"])
    with pytest.raises(ValueError, match="expected torch==2.15.1.*found torch==2.14.0") as caught:
        CHECKER["check"](tmp_path)
    assert str(consumer) in str(caught.value)


@pytest.mark.parametrize("dependencies", [
    [], ["torchvision==1.0.0"], ["torch"], ["torch>=2.14.0"], ["torch==2.14.*"],
    ["torch==2.14.0; sys_platform == 'linux'"], ["torch==2.14.0", "torch==2.15.0"],
    "torch==2.14.0",
])
def test_rejects_missing_ambiguous_and_non_exact_dependencies(tmp_path, dependencies):
    target = write(tmp_path, CHECKER["ABI"], dependencies)
    with pytest.raises(ValueError, match="project.dependencies|exact torch==X.Y.Z"):
        CHECKER["read_version"](target)


def test_cli_prints_only_version_on_success_and_fails_on_mismatch(tmp_path):
    matching_projects(tmp_path)
    command = [sys.executable, str(SCRIPT), "--root", str(tmp_path)]
    result = subprocess.run(command, capture_output=True, text=True)
    assert result.returncode == 0
    assert result.stdout == "2.15.1\n" and result.stderr == ""
    write(tmp_path, CHECKER["CONSUMERS"][0], ["torch==2.14.0"])
    result = subprocess.run(command, capture_output=True, text=True)
    assert result.returncode != 0 and result.stdout == ""
    assert "expected torch==2.15.1" in result.stderr


def test_repository_pins_agree():
    assert CHECKER["check"](ROOT) == CHECKER["read_version"](ROOT / CHECKER["ABI"])


def test_invalid_toml_names_the_file(tmp_path):
    target = write(tmp_path, CHECKER["ABI"])
    target.write_text("[project\n")
    with pytest.raises(ValueError, match="invalid TOML") as caught:
        CHECKER["read_version"](target)
    assert str(target) in str(caught.value)
