"""Shared builders for non-Gradle `./version` probes (pytorch-sdk, api-gate).

Emit the same surface.json shape the Gradle `surface` task produces and cli.py classifies: a map of
`part -> facet`, where a facet is `structural` (member -> signature; remove/change=breaking, add=additive),
`impl` (a source-tree hash; changed=patch), `assembly` (bundled deps; version move=patch), or `reexposed`
(api-scoped third-party; classified by its own semver). Kept dependency-free (stdlib only) so the probes run
under `./test.sh --tiny` without a venv.
"""
import hashlib
import json
import os

_JUNK_SUFFIX = (".pyc", ".swp", "~")


def sha12(data) -> str:
    if isinstance(data, str):
        data = data.encode()
    return hashlib.sha256(data).hexdigest()[:12]


def hashdir(root: str, exts=None) -> str:
    """12-hex digest of a source tree (relative path + bytes), junk-filtered — mirrors SurfaceProbe.hashDir."""
    if not os.path.isdir(root):
        return "none"
    h = hashlib.sha256()
    files = []
    for dp, _dn, fn in os.walk(root):
        if "__pycache__" in dp:
            continue
        for f in fn:
            if f == ".DS_Store" or f.endswith(_JUNK_SUFFIX):
                continue
            if exts and not f.endswith(tuple(exts)):
                continue
            files.append(os.path.join(dp, f))
    for p in sorted(files, key=lambda x: os.path.relpath(x, root)):
        h.update(os.path.relpath(p, root).replace(os.sep, "/").encode())
        with open(p, "rb") as fh:
            h.update(fh.read())
    return h.hexdigest()[:12]


def structural(members: dict) -> dict:
    """`members`: name -> signature string. Adding a member is additive, removing/retyping is breaking."""
    return {"kind": "structural",
            "members": {k: {"type": str(v), "required": False} for k, v in sorted(members.items())}}


def impl(hash_: str) -> dict:
    return {"kind": "impl", "hash": hash_}


def assembly(deps: dict) -> dict:
    return {"kind": "assembly", "deps": dict(sorted(deps.items()))}


def reexposed(deps: dict) -> dict:
    return {"kind": "reexposed", "deps": dict(sorted(deps.items()))}


def emit(surface: dict, version=None) -> None:
    s = dict(surface)
    if version is not None:
        s["$version"] = version
    print(json.dumps(s, sort_keys=True, separators=(",", ":")))
