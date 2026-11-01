import hashlib
import io
import subprocess
import tarfile
import tempfile
import unittest
import zipfile
from pathlib import Path


ROOT = Path(__file__).resolve().parents[2]
PACKAGE = ROOT / "script/release/package-cli.sh"
CHECK = ROOT / "script/release/check-cli.py"


class CliArchiveTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.directory = Path(self.temporary.name)
        self.jar = self.directory / "cli.jar"
        self.notices = self.directory / "notices.txt"
        self.notices.write_text("Reviewed fixture dependency notice\n")
        self.mac_bridge = self.directory / "libpytorch_bridge-osx-aarch64.dylib"
        self.mac_bridge.write_bytes(b"mac bridge")
        self.linux_bridge = self.directory / "libpytorch_bridge-linux-x86_64.so"
        self.linux_bridge.write_bytes(b"linux bridge")

    def package(self, payload=b"public code", worker=True, worker_payload=b"worker code", agent_payload=b"agent code"):
        with zipfile.ZipFile(self.jar, "w") as jar:
            jar.writestr("org/example/Main.class", payload)
            if worker:
                nested = io.BytesIO()
                with zipfile.ZipFile(nested, "w") as worker_jar:
                    worker_jar.writestr("org/example/Worker.class", worker_payload)
                jar.writestr("embedded/server-worker.jar", nested.getvalue())
            nested = io.BytesIO()
            with zipfile.ZipFile(nested, "w") as agent_jar:
                agent_jar.writestr("org/example/Agent.class", agent_payload)
            jar.writestr("embedded/agent-worker.jar", nested.getvalue())
        return subprocess.run(
            ["bash", str(PACKAGE), str(self.jar), str(self.mac_bridge), str(self.linux_bridge),
             str(self.notices), str(self.directory / "dist")],
            cwd=ROOT, capture_output=True, text=True,
        )

    def test_packages_versioned_archive_with_checksum(self):
        result = self.package()
        self.assertEqual(result.returncode, 0, result.stderr)
        archive = Path(result.stdout.strip())
        version = (archive.parent / "version.txt").read_text().strip()
        self.assertRegex(version, r"^\d{6}\.[0-9a-f]{8}$")
        with tarfile.open(archive) as bundle:
            self.assertEqual(
                {member.name for member in bundle if member.isfile()},
                {"ifed/ifed", "ifed/ifed.jar", "ifed/LICENSE", "ifed/THIRD_PARTY_NOTICES.txt"},
            )
            with zipfile.ZipFile(bundle.extractfile("ifed/ifed.jar")) as jar:
                self.assertEqual(jar.read("libpytorch_bridge-osx-aarch64.dylib"), b"mac bridge")
                self.assertEqual(jar.read("libpytorch_bridge-linux-x86_64.so"), b"linux bridge")
                with zipfile.ZipFile(io.BytesIO(jar.read("embedded/server-worker.jar"))) as worker:
                    self.assertEqual(worker.read("libpytorch_bridge-osx-aarch64.dylib"), b"mac bridge")
                    self.assertEqual(worker.read("libpytorch_bridge-linux-x86_64.so"), b"linux bridge")
                self.assertEqual(version.split(".")[1], hashlib.sha256(bundle.extractfile("ifed/ifed.jar").read()).hexdigest()[:8])

    def test_requires_nested_worker_jar(self):
        result = self.package(worker=False)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("Missing embedded/server-worker.jar", result.stderr)

    def test_rejects_private_endpoint_in_jar(self):
        result = self.package(b"https://packages.jetbrains.team/private")
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("Private endpoint in CLI JAR", result.stderr)
        self.assertEqual(list((self.directory / "dist").iterdir()), [])

    def test_rejects_hosted_server_domain_in_jar(self):
        result = self.package(b"https://stgn.ifed.jbf.app")
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("Private endpoint in CLI JAR", result.stderr)
        self.assertEqual(list((self.directory / "dist").iterdir()), [])

    def test_rejects_private_endpoint_in_nested_worker(self):
        result = self.package(worker_payload=b"https://packages.jetbrains.team/private")
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("Private endpoint in embedded/server-worker.jar", result.stderr)

    def test_rejects_private_endpoint_in_agent_worker(self):
        result = self.package(agent_payload=b"https://packages.jetbrains.team/private")
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("Private endpoint in embedded/agent-worker.jar", result.stderr)

    def test_rejects_tampered_archive(self):
        result = self.package()
        self.assertEqual(result.returncode, 0, result.stderr)
        archive = Path(result.stdout.strip())
        archive.write_bytes(archive.read_bytes() + b"tampered")
        check = subprocess.run(["python3", str(CHECK), str(archive)], capture_output=True, text=True)
        self.assertNotEqual(check.returncode, 0)
        self.assertIn("checksum mismatch", check.stderr)

    def test_requires_notices(self):
        self.notices.unlink()
        result = self.package()
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("Missing reviewed third-party notices", result.stderr)

    def test_requires_both_bridges(self):
        self.linux_bridge.unlink()
        result = self.package()
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("Missing server bridge", result.stderr)


if __name__ == "__main__":
    unittest.main()
