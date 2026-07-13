"""Unit tests for the pytorch-sdk `./version` probe (version_probe): the AST introspection of the public ifed API.
Runs under the pytorch python suite (`make -C engine/pytorch/python test`)."""
import ast
import os
import sys

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))  # the sdk/ dir (version_probe.py)
import version_probe as VP


def test_sig_renders_args_and_return():
    fn = ast.parse("def f(a, b=1, *c, d=2) -> int: pass").body[0]
    assert VP._sig(fn) == "(a, b=1, *c, d=2) -> int"


def test_class_members_public_ctor_fields_nested():
    cls = ast.parse(
        "class C:\n"
        "    x: int = 0\n"
        "    Alias = _Priv\n"
        "    def pub(self, a): pass\n"
        "    def __init__(self, z): pass\n"
        "    def _hidden(self): pass\n"
        "    class Nested: pass\n"
        "    class _Skip: pass\n"
    ).body[0]
    m = VP._class_members(cls)
    assert "pub" in m and "__init__" in m       # public method + constructor
    assert "_hidden" not in m and "_Skip" not in m  # private excluded
    assert m["x"] == "int"                        # annotated field
    assert m["Alias"] == "_Priv"                  # class-level alias
    assert m["Nested"] == "class"


def test_public_api_surface_projects():
    surface = {}  # smoke: the real ifed __all__ projects with signatures, no torch import
    names = VP._public_names()
    assert "Dataset" in names and "FederateConfig" in names
    defs = VP._collect_defs()
    assert defs.get("Dataset", (None,))[0] == "class"
