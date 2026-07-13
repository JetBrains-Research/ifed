#!/usr/bin/env python3
"""`./version` probe for `pytorch-sdk` — the ifed authoring SDK at engine/pytorch/python/sdk.

The SDK is Python, so there's no Gradle surface task; this emits the surface.json shape by AST-walking the
public `ifed` API (the `__all__` re-exports + their signatures) WITHOUT importing torch — the Python analog of
the JVM probe's non-initializing reflection. Folds the native op-lib the compiled plans run against (libtorch
pin + a digest of the C++ op registry) as a patch-level dep, and re-exposes torch by its pinned semver.
Seeds at the package's current hand-maintained VERSION.

Fidelity note: a change inside a private helper a public symbol delegates to (e.g. `Optimizer.Sgd = _Sgd`'s
ctor) is caught by the impl-hash facet as a patch, not by the structural diff.
"""
import ast
import os
import re
import sys

_HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, _HERE)
import surface as S  # noqa: E402

ROOT = os.path.dirname(_HERE)
SDK = os.path.join(ROOT, "engine", "pytorch", "python", "sdk", "src", "ifed")
NATIVE_CPP = os.path.join(ROOT, "engine", "pytorch", "agent", "src", "main", "cpp")
PYPROJECT = os.path.join(ROOT, "engine", "pytorch", "python", "sdk", "pyproject.toml")
VERSION_FILE = os.path.join(ROOT, "engine", "pytorch", "python", "VERSION")


def _sig(fn: ast.FunctionDef) -> str:
    ret = f" -> {ast.unparse(fn.returns)}" if fn.returns else ""
    return f"({ast.unparse(fn.args)}){ret}"


def _class_members(node: ast.ClassDef) -> dict:
    """Public methods (+ the constructor), nested classes, and class-level fields/aliases."""
    m = {}
    for b in node.body:
        if isinstance(b, ast.FunctionDef):
            if b.name.startswith("_") and b.name != "__init__":
                continue
            m[b.name] = _sig(b)
        elif isinstance(b, ast.ClassDef):
            if not b.name.startswith("_"):
                m[b.name] = "class"
        elif isinstance(b, ast.AnnAssign) and isinstance(b.target, ast.Name):
            if not b.target.id.startswith("_"):
                m[b.target.id] = ast.unparse(b.annotation)
        elif isinstance(b, ast.Assign):
            for t in b.targets:
                if isinstance(t, ast.Name) and not t.id.startswith("_"):
                    m[t.id] = ast.unparse(b.value)[:80]
    return m


def _collect_defs() -> dict:
    """name -> ('class', ClassDef) | ('func', FunctionDef) | ('value', typestr) across the package's modules."""
    defs = {}
    for f in sorted(os.listdir(SDK)):
        if not f.endswith(".py"):
            continue
        tree = ast.parse(open(os.path.join(SDK, f)).read())
        for node in tree.body:
            if isinstance(node, ast.ClassDef):
                defs[node.name] = ("class", node)
            elif isinstance(node, ast.FunctionDef):
                defs[node.name] = ("func", node)
            elif isinstance(node, ast.AnnAssign) and isinstance(node.target, ast.Name):
                defs.setdefault(node.target.id, ("value", ast.unparse(node.annotation)))
            elif isinstance(node, ast.Assign):
                for t in node.targets:
                    if isinstance(t, ast.Name):
                        defs.setdefault(t.id, ("value", ast.unparse(node.value)[:80]))
    return defs


def _public_names() -> list:
    tree = ast.parse(open(os.path.join(SDK, "__init__.py")).read())
    for node in tree.body:
        if isinstance(node, ast.Assign) and any(getattr(t, "id", None) == "__all__" for t in node.targets):
            return [e.value for e in node.value.elts if isinstance(e, ast.Constant)]
    raise SystemExit("pytorch-sdk probe: no __all__ in ifed/__init__.py")


def _pin(name: str, default: str = "?") -> str:
    """The pinned/spec version of a dependency from the sdk pyproject."""
    text = open(PYPROJECT).read() if os.path.exists(PYPROJECT) else ""
    m = re.search(rf'"{re.escape(name)}\s*(==|>=|~=|<=|<|>)\s*([^"]+)"', text)
    return m.group(2).strip() if m else default


def main() -> int:
    if not os.path.isdir(SDK):  # mirror probe_apigate's input guard: clear message over a raw stack trace
        raise SystemExit(f"pytorch-sdk probe: no SDK package at {SDK}")
    defs = _collect_defs()
    surface = {}
    for name in _public_names():
        entry = defs.get(name)
        if entry is None:
            # exported but undiscoverable (e.g. re-exported from a dependency) — record presence only
            surface[f"ifed.{name}"] = S.structural({name: "external"})
            continue
        kind, node = entry
        if kind == "class":
            surface[f"ifed.{name}"] = S.structural(_class_members(node))
        elif kind == "func":
            surface[f"ifed.{name}"] = S.structural({name: _sig(node)})
        else:
            surface[f"ifed.{name}"] = S.structural({name: node})

    torch_ver = _pin("torch")
    surface["impl"] = S.impl(S.hashdir(SDK, exts=[".py", ".pyi"]))
    surface["reexposed"] = S.reexposed({"pypi:torch": torch_ver})  # API exposes torch types -> semver-classified
    surface["assembly"] = S.assembly({                             # the native op-lib compiled plans run against
        "libtorch": torch_ver,
        "native:torch_ops": S.hashdir(NATIVE_CPP, exts=[".cpp", ".h", ".hpp", ".cc"]),
        "pypi:numpy": _pin("numpy"),
        "pypi:safetensors": _pin("safetensors"),
    })

    version = open(VERSION_FILE).read().strip() if os.path.exists(VERSION_FILE) else None
    S.emit(surface, version)
    return 0


if __name__ == "__main__":
    sys.exit(main())
