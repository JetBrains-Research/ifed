#!/usr/bin/env python3
"""Tests for the versioning engine (cli.py) — classifier severities + the recursive surface-digest ripple.

Pure-Python (no Gradle): imports cli, feeds synthetic component surfaces via a stubbed `_run_probe`, and
asserts how versions move. Run from this dir: `python3 -m unittest test_cli` (or `python3 test_cli.py`).
"""
import copy
import json
import os
import sys
import tempfile
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))  # so `import cli` finds the sibling module
import cli as V  # noqa: E402


def struct(members):  # members: name -> (type, required)
    return {"kind": "structural", "members": {n: {"type": t, "required": r} for n, (t, r) in members.items()}}


def cls_of(prev_parts, cur_parts):
    return V._classify(prev_parts, cur_parts)[0]


class ClassifyTest(unittest.TestCase):
    """The four inputs and their severities (own api / own impl / impl dep / api dep)."""

    def one(self, prev, cur):  # single part named "p"
        return cls_of({"p": prev}, {"p": cur})

    # own api — detailed: add=minor, remove/change=major
    def test_add_optional_member_additive(self):
        self.assertEqual(self.one(struct({"a": ("method", False)}),
                                  struct({"a": ("method", False), "b": ("method", False)})), "additive")

    def test_add_required_member_breaking(self):
        self.assertEqual(self.one(struct({"a": ("method", False)}),
                                  struct({"a": ("method", False), "b": ("method", True)})), "breaking")

    def test_remove_member_breaking(self):
        self.assertEqual(self.one(struct({"a": ("method", False), "b": ("method", False)}),
                                  struct({"a": ("method", False)})), "breaking")

    def test_signature_change_breaking(self):  # the type field carries the signature (e.g. a native op decl)
        self.assertEqual(self.one(struct({"len": ("int64_t len() const", False)}),
                                  struct({"len": ("int64_t len(bool x) const", False)})), "breaking")

    def test_added_part_additive(self):
        self.assertEqual(cls_of({}, {"p": struct({"a": ("method", False)})}), "additive")

    def test_removed_part_breaking(self):
        self.assertEqual(cls_of({"p": struct({"a": ("method", False)})}, {}), "breaking")

    # own impl — boolean: changed=patch
    def test_impl_change_patch(self):
        self.assertEqual(cls_of({"impl": {"kind": "impl", "hash": "x"}}, {"impl": {"kind": "impl", "hash": "y"}}), "patch")

    def test_impl_unchanged_none(self):
        self.assertEqual(cls_of({"impl": {"kind": "impl", "hash": "x"}}, {"impl": {"kind": "impl", "hash": "x"}}), "none")

    # impl dep (assembly) — boolean: changed=patch
    def test_assembly_dep_change_patch(self):
        self.assertEqual(cls_of({"assembly": {"kind": "assembly", "deps": {"d": "1"}}},
                                {"assembly": {"kind": "assembly", "deps": {"d": "2"}}}), "patch")

    # api dep (reexposed) — its own semver
    def test_reexposed_major(self):
        self.assertEqual(cls_of({"reexposed": {"kind": "reexposed", "deps": {"x": "1.0"}}},
                                {"reexposed": {"kind": "reexposed", "deps": {"x": "2.0"}}}), "breaking")

    def test_reexposed_minor(self):
        self.assertEqual(cls_of({"reexposed": {"kind": "reexposed", "deps": {"x": "1.0"}}},
                                {"reexposed": {"kind": "reexposed", "deps": {"x": "1.1"}}}), "additive")

    # max severity wins across facets
    def test_max_severity_wins(self):
        prev = {"p": struct({"a": ("method", False)}), "impl": {"kind": "impl", "hash": "x"}}
        cur = {"p": struct({}), "impl": {"kind": "impl", "hash": "y"}}  # remove member (major) + impl change (patch)
        self.assertEqual(cls_of(prev, cur), "breaking")


def surface(pkg, members, impl, deps):
    return {pkg: struct(members), "impl": {"kind": "impl", "hash": impl},
            "assembly": {"kind": "assembly", "deps": dict(deps)}}


class RecursiveDigestTest(unittest.TestCase):
    """A -> B -> C: a dependency component is referenced by its full surface-DIGEST, so any change ripples up."""

    def setUp(self):
        self.tmp = tempfile.mkdtemp()
        with open(os.path.join(self.tmp, "registry.json"), "w") as f:
            json.dump({"A": {"probe": "A", "module": ":a"},
                       "B": {"probe": "B", "module": ":b"},
                       "C": {"probe": "C", "module": ":c"}}, f)
        self.surf = {  # A bundles :b (=B); B bundles :c (=C) + a third-party; C is a leaf
            "A": surface("pkg.A", {"a": ("method", False)}, "A1", {":b": "jarB"}),
            "B": surface("pkg.B", {"b": ("method", False)}, "B1", {":c": "jarC", "ext:x": "2.0"}),
            "C": surface("pkg.C", {"c": ("method", False)}, "C1", {"ext:lib": "1.0"}),
        }

    def plan(self):
        V._run_probe = lambda cmd: copy.deepcopy(self.surf[cmd])
        return {r["comp"]: r for r in V._plan(self.tmp, "1.0.0")}

    def bless(self):  # seed goldens from the current surfaces (parts = the EFFECTIVE surface with dep-digests)
        for c, r in self.plan().items():
            with open(os.path.join(self.tmp, c + ".json"), "w") as f:
                json.dump({"version": r.get("proposed", "1.0.0"), "parts": r["surface"], "history": []}, f)

    def test_seed(self):
        self.assertEqual({c: self.plan()[c]["status"] for c in "ABC"},
                         {"A": "seed", "B": "seed", "C": "seed"})

    def test_no_change_clean(self):
        self.bless()
        self.assertTrue(all(self.plan()[c]["status"] == "clean" for c in "ABC"))

    def test_leaf_impl_ripples_up_recursively(self):  # the closed gap: a pure impl edit deep in the tree
        self.bless()
        self.surf["C"]["impl"]["hash"] = "C2"
        rows = self.plan()
        self.assertEqual(rows["C"]["cls"], "patch")   # own impl
        self.assertEqual(rows["B"]["cls"], "patch")   # B's assembly[:c] = C's digest moved
        self.assertEqual(rows["A"]["cls"], "patch")   # A's assembly[:b] = B's digest moved

    def test_leaf_api_removal_is_major_locally_patch_upstream(self):
        self.bless()
        del self.surf["C"]["pkg.C"]["members"]["c"]
        rows = self.plan()
        self.assertEqual(rows["C"]["cls"], "breaking")  # inclusion != severity
        self.assertEqual(rows["B"]["cls"], "patch")
        self.assertEqual(rows["A"]["cls"], "patch")

    def test_mid_api_add_minor_local_patch_upstream_sibling_clean(self):
        self.bless()
        self.surf["B"]["pkg.B"]["members"]["b2"] = {"type": "method", "required": False}
        rows = self.plan()
        self.assertEqual(rows["B"]["cls"], "additive")
        self.assertEqual(rows["A"]["cls"], "patch")
        self.assertEqual(rows["C"]["status"], "clean")  # a change upstream doesn't touch a leaf

    def test_thirdparty_dep_bump_is_patch(self):
        self.bless()
        self.surf["B"]["assembly"]["deps"]["ext:x"] = "3.0"  # bundled third-party (not re-exposed) -> patch
        rows = self.plan()
        self.assertEqual(rows["B"]["cls"], "patch")
        self.assertEqual(rows["A"]["cls"], "patch")


class ContractCellTest(unittest.TestCase):
    """The `./version live` contracts cell: agree -> single/plain; diverge -> 'lo <-> hi' yellow(minor)/red(major)."""

    def test_none_deployed(self):
        self.assertEqual(V._contract_cell(["", ""]), ("—", None))

    def test_sides_agree(self):
        self.assertEqual(V._contract_cell(["1.2.3", "1.2.3"]), ("1.2.3", None))

    def test_minor_drift_is_yellow(self):
        self.assertEqual(V._contract_cell(["1.2.3", "1.3.4"]), ("1.2.3 <-> 1.3.4", "33"))

    def test_major_drift_is_red(self):
        self.assertEqual(V._contract_cell(["1.2.3", "2.0.0"]), ("1.2.3 <-> 2.0.0", "31"))

    def test_one_side_missing(self):  # only one carrier resolved -> show it (no false divergence)
        self.assertEqual(V._contract_cell(["1.2.3", ""]), ("1.2.3", None))


_BUF = os.environ.get("IFED_BUF") or __import__("shutil").which("buf")
_W1 = 'syntax = "proto2";\nmessage M {\n  required int32 a = 1;\n}\n'
_W_ADD = 'syntax = "proto2";\nmessage M {\n  required int32 a = 1;\n  optional int32 b = 2;\n}\n'
_W_TYPE = 'syntax = "proto2";\nmessage M {\n  required string a = 1;\n}\n'


class WireClassifyTest(unittest.TestCase):
    """The `wire` facet: identical=none; else buf classifies (additive vs breaking). buf-gated tests skip without buf."""

    def test_identical_is_none(self):
        self.assertEqual(V._classify_wire("w", _W1, _W1), [])

    def test_buf_unavailable_is_conservative_breaking(self):
        old = os.environ.pop("IFED_BUF", None)
        try:
            import shutil
            real = shutil.which
            shutil.which = lambda _n: None  # simulate no buf on PATH
            try:
                cls = [c for c, _ in V._classify_wire("w", _W1, _W_ADD)]
            finally:
                shutil.which = real
        finally:
            if old is not None:
                os.environ["IFED_BUF"] = old
        self.assertEqual(cls, ["breaking"])  # unclassified wire change -> conservative

    @unittest.skipUnless(_BUF, "buf not available")
    def test_additive_optional_field(self):
        self.assertEqual([c for c, _ in V._classify_wire("w", _W1, _W_ADD)], ["additive"])

    @unittest.skipUnless(_BUF, "buf not available")
    def test_breaking_type_change(self):
        self.assertEqual([c for c, _ in V._classify_wire("w", _W1, _W_TYPE)], ["breaking"])


if __name__ == "__main__":
    unittest.main(verbosity=2)
