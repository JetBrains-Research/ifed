import os
import re
from pathlib import Path

# {"_": ...} was the removed workaround for TorchScript's untypeable inline empty dict literal.
PHANTOM_METRIC_KEY = re.compile(r'\{\s*["\']_["\']\s*:')

PRUNED_DIR_NAMES = {".venv", ".build", "site-packages", "__pycache__"}


def _repo_root() -> Path:
  for parent in Path(__file__).resolve().parents:
    if (parent / ".git").exists():
      return parent
  raise RuntimeError("could not locate repo root above " + __file__)


def _shipped_plan_sources(repo_root: Path) -> list[Path]:
  scan_dirs = [
    repo_root / "examples",
    repo_root / "engine" / "pytorch" / "python" / "scaffold-task",
    repo_root / "engine" / "pytorch" / "python" / "diag-task",
  ]
  sources = []
  for scan_dir in scan_dirs:
    for dirpath, dirnames, filenames in os.walk(scan_dir):
      dirnames[:] = [d for d in dirnames if d not in PRUNED_DIR_NAMES]
      sources.extend(Path(dirpath) / name for name in filenames if name.endswith(".py"))
  return sources


def test_shipped_plans_have_no_phantom_underscore_scalar():
  repo_root = _repo_root()
  sources = _shipped_plan_sources(repo_root)
  assert sources, "expected to find shipped example/template plan sources under " + str(repo_root)
  offenders = sorted(
    str(p.relative_to(repo_root)) for p in sources if PHANTOM_METRIC_KEY.search(p.read_text(encoding="utf-8"))
  )
  assert not offenders, f"phantom '_' metric key reintroduced in: {offenders}"
