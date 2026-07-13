#!/usr/bin/env python3
"""`./version` probe for the pytorch-sdk component — owned here, in the SDK package it describes (the versioning
engine only references it). Emits the surface.json shape by AST-walking the public `ifed` API (the `__all__`
re-exports + signatures) WITHOUT importing torch — the analog of the JVM probe's non-initializing reflection.
Folds the native op-lib the compiled plans run against (libtorch pin + a digest of the C++ op registry) and
re-exposes torch. Seeds at the package's hand-maintained VERSION. Self-contained (stdlib only): run from the
repo root as `python3 engine/pytorch/python/sdk/version_probe.py`.
"""
import ast
import hashlib
import json
import os
import re
import sys

_HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.abspath(os.path.join(_HERE, "..", "..", "..", ".."))  # repo root
SDK = os.path.join(_HERE, "src", "ifed")
NATIVE_CPP = os.path.join(ROOT, "engine", "pytorch", "agent", "src", "main", "cpp")
PYPROJECT = os.path.join(_HERE, "pyproject.toml")
VERSION_FILE = os.path.join(_HERE, "..", "VERSION")

_JUNK = (".pyc", ".swp", "~")


# --- surface-shape helpers (vendored: the probe is self-contained, not coupled to the versioning engine) ---
def _sha12(data):
    return hashlib.sha256(data.encode() if isinstance(data, str) else data).hexdigest()[:12]


def _hashdir(root, exts):
    if not os.path.isdir(root):
        return "none"
    h, files = hashlib.sha256(), []
    for dp, _dn, fn in os.walk(root):
        if "__pycache__" in dp:
            continue
        for f in fn:
            if f == ".DS_Store" or f.endswith(_JUNK) or not f.endswith(tuple(exts)):
                continue
            files.append(os.path.join(dp, f))
    for p in sorted(files, key=lambda x: os.path.relpath(x, root)):
        h.update(os.path.relpath(p, root).replace(os.sep, "/").encode())
        with open(p, "rb") as fh:
            h.update(fh.read())
    return h.hexdigest()[:12]


def _structural(members):
    return {"kind": "structural", "members": {k: {"type": str(v), "required": False} for k, v in sorted(members.items())}}


# --- ifed public-API introspection ---
def _sig(fn):
    ret = f" -> {ast.unparse(fn.returns)}" if fn.returns else ""
    return f"({ast.unparse(fn.args)}){ret}"


def _class_members(node):
    m = {}
    for b in node.body:
        if isinstance(b, ast.FunctionDef):
            if not b.name.startswith("_") or b.name == "__init__":
                m[b.name] = _sig(b)
        elif isinstance(b, ast.ClassDef) and not b.name.startswith("_"):
            m[b.name] = "class"
        elif isinstance(b, ast.AnnAssign) and isinstance(b.target, ast.Name) and not b.target.id.startswith("_"):
            m[b.target.id] = ast.unparse(b.annotation)
        elif isinstance(b, ast.Assign):
            for t in b.targets:
                if isinstance(t, ast.Name) and not t.id.startswith("_"):
                    m[t.id] = ast.unparse(b.value)[:80]
    return m


def _collect_defs():
    defs = {}
    for f in sorted(os.listdir(SDK)):
        if not f.endswith(".py"):
            continue
        for node in ast.parse(open(os.path.join(SDK, f)).read()).body:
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


def _public_names():
    for node in ast.parse(open(os.path.join(SDK, "__init__.py")).read()).body:
        if isinstance(node, ast.Assign) and any(getattr(t, "id", None) == "__all__" for t in node.targets):
            return [e.value for e in node.value.elts if isinstance(e, ast.Constant)]
    raise SystemExit("pytorch-sdk probe: no __all__ in ifed/__init__.py")


def _pin(name, default="?"):
    text = open(PYPROJECT).read() if os.path.exists(PYPROJECT) else ""
    m = re.search(rf'"{re.escape(name)}\s*(==|>=|~=|<=|<|>)\s*([^"]+)"', text)
    return m.group(2).strip() if m else default


def main():
    if not os.path.isdir(SDK):
        raise SystemExit(f"pytorch-sdk probe: no SDK package at {SDK}")
    defs = _collect_defs()
    surface = {}
    for name in _public_names():
        entry = defs.get(name)
        if entry is None:
            surface[f"ifed.{name}"] = _structural({name: "external"})
            continue
        kind, node = entry
        if kind == "class":
            surface[f"ifed.{name}"] = _structural(_class_members(node))
        elif kind == "func":
            surface[f"ifed.{name}"] = _structural({name: _sig(node)})
        else:
            surface[f"ifed.{name}"] = _structural({name: node})

    torch_ver = _pin("torch")
    surface["impl"] = {"kind": "impl", "hash": _hashdir(SDK, [".py", ".pyi"])}
    surface["reexposed"] = {"kind": "reexposed", "deps": {"pypi:torch": torch_ver}}
    surface["assembly"] = {"kind": "assembly", "deps": dict(sorted({
        "libtorch": torch_ver,
        "native:torch_ops": _hashdir(NATIVE_CPP, [".cpp", ".h", ".hpp", ".cc"]),
        "pypi:numpy": _pin("numpy"),
        "pypi:safetensors": _pin("safetensors"),
    }.items()))}

    version = open(VERSION_FILE).read().strip() if os.path.exists(VERSION_FILE) else None
    out = dict(surface)
    if version is not None:
        out["$version"] = version
    print(json.dumps(out, sort_keys=True, separators=(",", ":")))
    return 0


if __name__ == "__main__":
    sys.exit(main())
