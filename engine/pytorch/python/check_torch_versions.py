"""Validate build dependencies and print the authoritative PyTorch version (Python 3.11+)."""

import argparse
from pathlib import Path
import re
import tomllib

ABI = Path("engine/pytorch/python/abi/agent/pyproject.toml")
CONSUMERS = (
    Path("engine/pytorch/python/sdk/pyproject.toml"),
    Path("engine/pytorch/server/src/main/resources/pyproject.toml"),
)


def read_version(path: Path) -> str:
    try:
        project = tomllib.loads(path.read_text())
    except tomllib.TOMLDecodeError as error:
        raise ValueError(f"{path}: invalid TOML: {error}") from error
    dependencies = project.get("project", {}).get("dependencies", [])
    if not isinstance(dependencies, list):
        raise ValueError(f"{path}: project.dependencies must be an array")
    torch = [dep for dep in dependencies if isinstance(dep, str)
             and re.match(r"\s*torch(?=[\s\[<>=!~;@]|$)", dep, re.I)]
    if len(torch) != 1:
        raise ValueError(f"{path}: expected exactly one torch dependency in project.dependencies")
    match = re.fullmatch(r"\s*torch\s*==\s*([0-9]+\.[0-9]+\.[0-9]+)\s*", torch[0], re.I)
    if not match:
        raise ValueError(f"{path}: expected an exact torch==X.Y.Z release dependency, found {torch[0]!r}")
    return match[1]


def check(root: Path) -> str:
    expected = read_version(root / ABI)
    for path in CONSUMERS:
        actual = read_version(root / path)
        if actual != expected:
            raise ValueError(f"{path}: expected torch=={expected} from {ABI}, found torch=={actual}")
    return expected


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", type=Path, default=Path(__file__).resolve().parents[3])
    args = parser.parse_args()
    try:
        print(check(args.root))
    except (OSError, ValueError) as error:
        parser.exit(1, f"{error}\n")


if __name__ == "__main__":
    main()
