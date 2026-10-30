import importlib.util
from pathlib import Path
import tarfile
import tempfile
import unittest
import zipfile


MODULE_PATH = Path(__file__).with_name("native-bridge-candidate.py")
SPEC = importlib.util.spec_from_file_location("native_bridge_candidate", MODULE_PATH)
MODULE = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(MODULE)


class NativeBridgeCandidateTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.native = self.root / "native"
        self.native.mkdir()
        for name in MODULE.required_libraries("linux-x86_64"):
            (self.native / name).write_bytes(b"native library\n")
        (self.native / "libpytorch_agent_bridge_play-linux-x86_64.so").write_bytes(b"tool only\n")
        self.version = self.root / "bridge-version.txt"
        self.version.write_text("7c4b0c80\n")
        self.license = self.root / "LICENSE"
        self.license.write_text("Apache License Version 2.0\n")
        self.bridge_notices = self.root / "bridge-notices.txt"
        self.bridge_notices.write_text(
            "Third-party notices for the wheel\n\n"
            "PyTorch is installed separately.\n\n"
            "nlohmann/json 3.11.3 — MIT\nMIT License\n"
        )
        self.torch_licenses = self.root / "torch-licenses"
        self.torch_licenses.mkdir()
        (self.torch_licenses / "LICENSE").write_text("PyTorch license\n")

    def create(self):
        args = type("Args", (), {
            "version_file": self.version,
            "native_dir": self.native,
            "bridge_notices": self.bridge_notices,
            "torch_licenses": self.torch_licenses,
            "license": self.license,
            "output_dir": self.root / "dist",
            "platform": "linux-x86_64",
        })()
        MODULE.create(args)
        return args.output_dir / "linux-x86_64-cpu.tar.gz"

    def test_archive_contains_flat_runtime_files_and_notices(self):
        archive = self.create()
        with tarfile.open(archive, "r:gz") as source:
            names = set(source.getnames())
            self.assertEqual(names, MODULE.required_libraries("linux-x86_64") | {
                "LICENSE", "THIRD_PARTY_NOTICES.txt"
            })
            notices = source.extractfile("THIRD_PARTY_NOTICES.txt").read().decode()
            self.assertIn("PyTorch license", notices)
            self.assertIn("nlohmann/json 3.11.3", notices)
            self.assertNotIn("PyTorch is installed separately", notices)
            self.assertNotIn("libpytorch_agent_bridge_play-linux-x86_64.so", names)
        self.assertEqual((self.root / "dist/bridge-version.txt").read_text(), "7c4b0c80\n")

    def test_rejects_missing_bridge_library(self):
        (self.native / "libtorch_cpu.so").unlink()
        with self.assertRaisesRegex(ValueError, "missing native libraries"):
            self.create()

    def test_rejects_private_endpoint_in_payload(self):
        (self.native / "libtorch_cpu.so").write_bytes(b"packages.jetbrains.team")
        with self.assertRaisesRegex(ValueError, "private endpoint"):
            self.create()

    def test_rejects_changed_archive_checksum(self):
        archive = self.create()
        archive.write_bytes(archive.read_bytes() + b"changed")
        with self.assertRaisesRegex(ValueError, "checksum mismatch"):
            MODULE.verify(archive, Path(f"{archive}.sha256"), "linux-x86_64")

    def test_extracts_license_files_and_records_exact_wheel(self):
        wheel = self.root / "torch-2.14.0-py3-none-any.whl"
        with zipfile.ZipFile(wheel, "w") as target:
            target.writestr("torch-2.14.0.dist-info/METADATA", "Name: torch\nVersion: 2.14.0\n")
            target.writestr("torch-2.14.0.dist-info/licenses/LICENSE", "PyTorch terms\n")
            target.writestr("torch-2.14.0.dist-info/licenses/third_party/example/LICENSE", "Example terms\n")
        output = self.root / "extracted"
        record = self.root / "torch-wheel.sha256"
        MODULE.extract_licenses(wheel, "2.14.0", output, record)
        self.assertEqual((output / "third_party/example/LICENSE").read_text(), "Example terms\n")
        self.assertEqual(record.read_text(), f"{MODULE.sha256(wheel)}  {wheel.name}\n")

    def test_rejects_wrong_wheel_version(self):
        wheel = self.root / "torch-2.14.0-py3-none-any.whl"
        with zipfile.ZipFile(wheel, "w") as target:
            target.writestr("torch-2.14.0.dist-info/METADATA", "Name: torch\nVersion: 2.14.0\n")
            target.writestr("torch-2.14.0.dist-info/licenses/LICENSE", "PyTorch terms\n")
        with self.assertRaisesRegex(ValueError, "does not match"):
            MODULE.extract_licenses(wheel, "2.14.0+cpu", self.root / "extracted", self.root / "wheel.sha256")

    def test_rejects_wheel_license_path_escape(self):
        wheel = self.root / "torch-2.14.0-py3-none-any.whl"
        with zipfile.ZipFile(wheel, "w") as target:
            target.writestr("torch-2.14.0.dist-info/METADATA", "Name: torch\nVersion: 2.14.0\n")
            target.writestr("torch-2.14.0.dist-info/licenses/LICENSE", "PyTorch terms\n")
            target.writestr("torch-2.14.0.dist-info/licenses/../outside", "outside\n")
        with self.assertRaisesRegex(ValueError, "invalid wheel license path"):
            MODULE.extract_licenses(wheel, "2.14.0", self.root / "extracted", self.root / "wheel.sha256")


if __name__ == "__main__":
    unittest.main()
