import hashlib
import json
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path


ROOT = Path(__file__).resolve().parents[2]
SCRIPT = ROOT / "script/release/manifest.py"
SOURCE = "a" * 40
IMAGE = "ghcr.io/jetbrains-research/ifed-driver@sha256:" + "b" * 64
TRAEFIK = "docker.io/library/traefik@sha256:" + "c" * 64


class ReleaseManifestTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.root = Path(self.temporary.name)
        self.archive = self.root / "ifed-1.tar.gz"
        self.archive.write_bytes(b"release payload")
        self.spec = {"files": [{"name": "cli", "version": "1", "path": str(self.archive),
                                "url": "https://github.com/JetBrains-Research/ifed/releases/download/v1/ifed-1.tar.gz"}],
                     "images": [{"name": "driver", "version": "1", "ref": IMAGE}]}
        self.spec_path = self.root / "spec.json"
        self.output = self.root / "release-manifest.json"

    def create(self):
        self.spec_path.write_text(json.dumps(self.spec))
        return subprocess.run([sys.executable, str(SCRIPT), "create", str(self.spec_path),
                               "--release", "v1", "--source-commit", SOURCE,
                               "--output", str(self.output)], capture_output=True, text=True)

    def test_creates_and_verifies_pinned_manifest(self):
        created = self.create()
        self.assertEqual(created.returncode, 0, created.stderr)
        checksum = hashlib.sha256(self.output.read_bytes()).hexdigest()
        self.assertEqual(created.stdout.strip(), checksum)
        manifest = json.loads(self.output.read_text())
        self.assertEqual(manifest["sourceCommit"], SOURCE)
        self.assertEqual(manifest["artifacts"][0]["sha256"], hashlib.sha256(self.archive.read_bytes()).hexdigest())
        self.assertEqual(manifest["artifacts"][1]["ref"], IMAGE)
        verified = subprocess.run([sys.executable, str(SCRIPT), "verify", str(self.output),
                                   "--sha256", checksum], capture_output=True, text=True)
        self.assertEqual(verified.returncode, 0, verified.stderr)
        self.output.write_bytes(self.output.read_bytes() + b" ")
        changed = subprocess.run([sys.executable, str(SCRIPT), "verify", str(self.output),
                                  "--sha256", checksum], capture_output=True, text=True)
        self.assertNotEqual(changed.returncode, 0)

    def test_rejects_private_artifact_source(self):
        self.spec["files"][0]["url"] = "https://packages.jetbrains.team/ifed-1.tar.gz"
        result = self.create()
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("approved public source", result.stderr)

    def test_rejects_mutable_image_tag(self):
        self.spec["images"][0]["ref"] = "ghcr.io/jetbrains-research/ifed-driver:v1"
        result = self.create()
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("immutable digest", result.stderr)

    def test_accepts_pinned_upstream_api_gateway(self):
        self.spec["images"] = [{"name": "api-gate", "version": "3.6.13", "ref": TRAEFIK}]
        result = self.create()
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(json.loads(self.output.read_text())["artifacts"][0]["ref"], TRAEFIK)

    def test_rejects_upstream_traefik_for_other_services(self):
        self.spec["images"][0]["ref"] = TRAEFIK
        result = self.create()
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("immutable digest", result.stderr)

    def test_rejects_mutable_upstream_gateway_tag(self):
        self.spec["images"] = [{"name": "api-gate", "version": "3.6.13", "ref": "docker.io/library/traefik:v3.6.13"}]
        result = self.create()
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("immutable digest", result.stderr)

    def test_rejects_duplicate_artifact(self):
        self.spec["images"][0]["name"] = "cli"
        result = self.create()
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("duplicate artifact", result.stderr)

    def test_rejects_missing_file(self):
        self.archive.unlink()
        result = self.create()
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("Missing or empty", result.stderr)


if __name__ == "__main__":
    unittest.main()
