#!/usr/bin/env python3
"""Integration test for the Gradle `surface` probe (buildSrc SurfaceTask/SurfaceProbe).

Runs the REAL `:versions:fixtures:surface` task against a synthetic Kotlin module (versions/fixtures/) and
asserts the emitted surface reflects different Kotlin constructs distinctly. Slow (invokes Gradle once).
Run from anywhere: `python3 versions/test_surface.py`  (or `python3 -m unittest versions.test_surface`).
"""
import json
import os
import subprocess
import unittest

_ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
_SURFACE = os.path.join(_ROOT, "versions", "fixtures", "build", "surface.json")
_FX = "org.jetbrains.ifed.fixture."


def _run_surface():
    r = subprocess.run(["./gradlew", "-q", ":versions:fixtures:surface"], cwd=_ROOT,
                       capture_output=True, text=True)
    if r.returncode != 0:
        raise AssertionError("gradle :versions:fixtures:surface failed:\n" + (r.stderr or r.stdout))
    with open(_SURFACE) as f:
        return json.load(f)


class SurfaceProbeIntegrationTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.s = _run_surface()

    def members(self, part):
        return self.s.get(_FX + part, {}).get("members", {})

    def test_public_members_reflected_private_excluded(self):
        m = self.members("PublicClass")
        self.assertIn("visible", m)           # public method
        self.assertIn("getField", m)          # a Kotlin `val` -> public getter (backing field is private)
        self.assertNotIn("hidden", m)         # private method excluded
        self.assertNotIn("field", m)          # the private backing field is NOT part of the api

    def test_abstract_method_is_required(self):
        m = self.members("AbstractApi")
        self.assertTrue(m["required"]["required"], "interface (abstract) method should be required=true")

    def test_data_class_noise_dropped(self):
        m = self.members("Dto")
        self.assertIn("getA", m)   # `val a` -> getter
        self.assertIn("getB", m)
        self.assertNotIn("copy", m)
        self.assertFalse([k for k in m if k.startswith("component")], "componentN() must be dropped")

    def test_top_level_private_class_excluded(self):
        self.assertNotIn(_FX + "Hidden", self.s)

    def test_impl_facet_present_and_hashed(self):
        self.assertEqual(self.s["impl"]["kind"], "impl")
        self.assertTrue(self.s["impl"]["hash"])

    def test_reexposed_api_dep(self):  # `api(...)` third-party -> reexposed facet, classified by its own semver
        self.assertEqual(self.s.get("reexposed", {}).get("deps", {}).get("org.slf4j:slf4j-api"), "2.0.9")

    def test_bundled_impl_dep_in_assembly(self):  # `implementation(...)` third-party -> assembly facet (patch)
        self.assertEqual(self.s["assembly"]["deps"].get("com.google.guava:guava"), "33.0.0-jre")


if __name__ == "__main__":
    unittest.main(verbosity=2)
