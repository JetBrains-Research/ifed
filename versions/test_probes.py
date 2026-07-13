#!/usr/bin/env python3
"""Unit + smoke tests for the non-Gradle `./version` probes: surface.py helpers, probe_apigate (routing.yml
route parsing), probe_pysdk (AST introspection of the ifed SDK). Pure stdlib — no venv, no Gradle, no torch.

Run: `python3 versions/test_probes.py`  (or `python3 -m unittest versions.test_probes`).
"""
import ast
import json
import os
import subprocess
import sys
import unittest

_HERE = os.path.dirname(os.path.abspath(__file__))
_ROOT = os.path.dirname(_HERE)
sys.path.insert(0, _HERE)
import surface as S          # noqa: E402
import probe_apigate as AG   # noqa: E402
import probe_pysdk as PS     # noqa: E402


class SurfaceHelpersTest(unittest.TestCase):
    def test_sha12_stable_short_distinct(self):
        self.assertEqual(S.sha12("x"), S.sha12("x"))
        self.assertNotEqual(S.sha12("x"), S.sha12("y"))
        self.assertEqual(len(S.sha12("x")), 12)

    def test_structural_sorted_and_shaped(self):
        p = S.structural({"b": "B", "a": "A"})
        self.assertEqual(p["kind"], "structural")
        self.assertEqual(list(p["members"]), ["a", "b"])  # sorted
        self.assertEqual(p["members"]["a"], {"type": "A", "required": False})

    def test_hashdir_missing_is_none(self):
        self.assertEqual(S.hashdir(os.path.join(_ROOT, "no", "such", "dir")), "none")


_APIGATE_YAML = '''\
http:
  middlewares:
    auth:
      forwardAuth:
        maxResponseBodySize: 4096
  routers:
    a-route:
      rule: "PathPrefix(`/a/`)"
      service: alpha
      entryPoints: [ web ]
{{- if ne (env "X") "true" }}
      middlewares:
        - auth
{{- end }}
    b-route:
      rule: "Path(`/b:go`)"
      service: beta
      priority: 100
  services:
    alpha:
      loadBalancer:
        servers:
          - url: {{env "A_URL"}}
'''


class ApiGateRoutersTest(unittest.TestCase):
    def setUp(self):
        self.r = AG.routers(_APIGATE_YAML)

    def test_extracts_exactly_the_routers(self):
        self.assertEqual(set(self.r), {"a-route", "b-route"})

    def test_rule_and_service_joined(self):
        self.assertEqual(self.r["a-route"], "PathPrefix(`/a/`) -> alpha")
        self.assertEqual(self.r["b-route"], "Path(`/b:go`) -> beta")  # a colon inside the rule survives

    def test_noise_excluded(self):
        # middleware name (before routers:), backend service name (after routers:), list items — none are routers
        self.assertNotIn("auth", self.r)
        self.assertNotIn("alpha", self.r)
        self.assertNotIn("middlewares", self.r)


class PysdkAstTest(unittest.TestCase):
    def test_sig_renders_args_and_return(self):
        fn = ast.parse("def f(a, b=1, *c, d=2) -> int: pass").body[0]
        self.assertEqual(PS._sig(fn), "(a, b=1, *c, d=2) -> int")

    def test_class_members_public_ctor_fields_nested(self):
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
        m = PS._class_members(cls)
        self.assertIn("pub", m)
        self.assertIn("__init__", m)         # constructor IS part of the contract
        self.assertNotIn("_hidden", m)       # private method excluded
        self.assertEqual(m["x"], "int")      # annotated field -> its type
        self.assertEqual(m["Alias"], "_Priv")  # class-level alias captured
        self.assertEqual(m["Nested"], "class")
        self.assertNotIn("_Skip", m)         # private nested class excluded


class ProbeSmokeTest(unittest.TestCase):
    """Run the real probes against the repo and assert the surface shape cli.py will classify."""

    def _run(self, script):
        r = subprocess.run([sys.executable, os.path.join(_HERE, script)],
                           cwd=_ROOT, capture_output=True, text=True)
        self.assertEqual(r.returncode, 0, r.stderr)
        return json.loads(r.stdout)

    def test_apigate_surface(self):
        s = self._run("probe_apigate.py")
        self.assertEqual(s["routes"]["kind"], "structural")
        self.assertIn("driver-route", s["routes"]["members"])
        self.assertEqual(s["impl"]["kind"], "impl")

    def test_pysdk_surface(self):
        s = self._run("probe_pysdk.py")
        ver = open(os.path.join(_ROOT, "engine", "pytorch", "python", "VERSION")).read().strip()
        self.assertEqual(s.get("$version"), ver)          # seeds at the package's hand-maintained VERSION
        self.assertIn("ifed.Dataset", s)
        self.assertIn("ifed.FederateConfig", s)
        self.assertEqual(s["reexposed"]["deps"]["pypi:torch"], PS._pin("torch"))
        self.assertIn("libtorch", s["assembly"]["deps"])
        self.assertIn("native:torch_ops", s["assembly"]["deps"])  # the folded native op-lib


if __name__ == "__main__":
    unittest.main(verbosity=2)
