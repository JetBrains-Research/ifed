import importlib.util
import hashlib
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
        self.gcc_licenses = self.root / "gcc-licenses"
        self.gcc_licenses.mkdir()
        gcc_texts = {"COPYING3": "GCC GPLv3 terms\n", "COPYING.RUNTIME": "GCC Runtime Library Exception\n"}
        for name, value in gcc_texts.items():
            (self.gcc_licenses / name).write_text(value)
        old_libgomp_hash = MODULE.GCC_LIBGOMP_SHA256
        old_license_hashes = MODULE.GCC_LICENSE_SHA256
        MODULE.GCC_LIBGOMP_SHA256 = hashlib.sha256(b"native library\n").hexdigest()
        MODULE.GCC_LICENSE_SHA256 = {
            name: hashlib.sha256(value.encode()).hexdigest() for name, value in gcc_texts.items()
        }
        self.addCleanup(setattr, MODULE, "GCC_LIBGOMP_SHA256", old_libgomp_hash)
        self.addCleanup(setattr, MODULE, "GCC_LICENSE_SHA256", old_license_hashes)

    def create(self):
        args = type("Args", (), {
            "version_file": self.version,
            "native_dir": self.native,
            "bridge_notices": self.bridge_notices,
            "torch_licenses": self.torch_licenses,
            "gcc_licenses": self.gcc_licenses,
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
            self.assertIn("GCC Runtime Library Exception", notices)
            self.assertIn(MODULE.GCC_SOURCE_SHA256, notices)
            self.assertNotIn("PyTorch is installed separately", notices)
            self.assertNotIn("libpytorch_agent_bridge_play-linux-x86_64.so", names)
        self.assertEqual((self.root / "dist/bridge-version.txt").read_text(), "7c4b0c80\n")

    def test_rejects_missing_bridge_library(self):
        (self.native / "libtorch_cpu.so").unlink()
        with self.assertRaisesRegex(ValueError, "missing native libraries"):
            self.create()

    def test_rejects_changed_libgomp(self):
        (self.native / "libgomp.so.1").write_bytes(b"different\n")
        with self.assertRaisesRegex(ValueError, "reviewed source build"):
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

    def release_inputs(self):
        linux_archive = self.create()
        linux = linux_archive.parent
        (linux / "torch-wheel.sha256").write_text("a" * 64 + "  torch-2.14.0+cpu-linux.whl\n")
        macos = self.root / "macos"
        macos.mkdir()
        for name in MODULE.required_libraries("osx-aarch64"):
            (self.native / name).write_bytes(b"macOS native library\n")
        args = type("Args", (), {
            "version_file": self.version,
            "native_dir": self.native,
            "bridge_notices": self.bridge_notices,
            "torch_licenses": self.torch_licenses,
            "gcc_licenses": self.gcc_licenses,
            "license": self.license,
            "output_dir": macos,
            "platform": "osx-aarch64",
        })()
        for path in self.native.glob("*.so*"):
            path.unlink()
        MODULE.create(args)
        (macos / "torch-wheel.sha256").write_text("b" * 64 + "  torch-2.14.0-macos.whl\n")
        return linux, macos

    def test_assembles_verified_platform_archives_and_provenance(self):
        linux, macos = self.release_inputs()
        output = self.root / "release"
        MODULE.assemble_release(linux, macos, output, "c" * 40, "2.14.0")
        self.assertEqual((output / "bridge-version.txt").read_text(), "7c4b0c80\n")
        self.assertEqual((output / "linux-x86_64-cpu.tar.gz").read_bytes(),
                         (linux / "linux-x86_64-cpu.tar.gz").read_bytes())
        self.assertEqual((output / "osx-aarch64-cpu.tar.gz").read_bytes(),
                         (macos / "osx-aarch64-cpu.tar.gz").read_bytes())
        self.assertIn("Source commit: " + "c" * 40, (output / "release-notes.md").read_text())
        self.assertIn(MODULE.GCC_SOURCE_NAME, (output / "release-notes.md").read_text())

    def test_release_rejects_mismatched_versions(self):
        linux, macos = self.release_inputs()
        (macos / "bridge-version.txt").write_text("00000000\n")
        with self.assertRaisesRegex(ValueError, "versions differ"):
            MODULE.assemble_release(linux, macos, self.root / "release", "c" * 40, "2.14.0")

    def test_release_rejects_changed_platform_archive(self):
        linux, macos = self.release_inputs()
        (macos / "osx-aarch64-cpu.tar.gz").write_bytes(b"changed")
        with self.assertRaisesRegex(ValueError, "checksum mismatch"):
            MODULE.assemble_release(linux, macos, self.root / "release", "c" * 40, "2.14.0")

    def test_release_rejects_wrong_wheel_version(self):
        linux, macos = self.release_inputs()
        (linux / "torch-wheel.sha256").write_text("a" * 64 + "  torch-2.13.0+cpu-linux.whl\n")
        with self.assertRaisesRegex(ValueError, "wrong linux-x86_64 PyTorch wheel version"):
            MODULE.assemble_release(linux, macos, self.root / "release", "c" * 40, "2.14.0")


if __name__ == "__main__":
    unittest.main()
