import importlib.util
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch


spec = importlib.util.spec_from_file_location("native_bridge", Path(__file__).with_name("native-bridge.py"))
bridge = importlib.util.module_from_spec(spec)
spec.loader.exec_module(bridge)


class NativeBridgeTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name) / "repo"
        for name in bridge.INPUTS:
            path = self.root / name
            if path.suffix or path.name == "gradlew":
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_text("original")
            else:
                path.mkdir(parents=True, exist_ok=True)
                (path / "input").write_text("original")
        self.directory = Path(self.temp.name) / "native"
        self.directory.mkdir()
        self.identity = bridge.context(self.root)
        self.identity["toolchain"] = {"cxx": "test compiler"}
        self.identity["flags"] = {}
        for name in bridge.required_libraries(self.identity):
            (self.directory / name).write_bytes(b"native library bytes")
        self.key = bridge.digest(bridge.encoded(self.identity))
        bridge.seal(self.directory, self.identity)

    def verify(self):
        bridge.verify(self.directory, self.key, self.root)

    def test_round_trip_without_compiler_on_consumer(self):
        with patch.object(bridge.subprocess, "check_output", side_effect=AssertionError("compiler invoked")):
            self.verify()

    def test_python_and_workflow_changes_keep_source_fingerprint(self):
        for name in ("engine/pytorch/python/sdk/src/ifed/task.py", "engine/pytorch/python/Makefile",
                     ".github/workflows/ci.yaml", ".github/actions/prepare-native/action.yaml"):
            path = self.root / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text("unrelated edit")
        self.verify()

    def test_native_build_inputs_invalidate(self):
        for name in bridge.INPUTS:
            path = self.root / name
            target = path / "input" if path.is_dir() else path
            with self.subTest(name=name):
                original = target.read_bytes()
                target.write_bytes(b"changed")
                with self.assertRaisesRegex(ValueError, "sources"):
                    self.verify()
                target.write_bytes(original)

    def test_tokenizer_and_abi_inputs_are_fingerprinted(self):
        for name in (
            "engine/pytorch/agent/src/main/java/NativeBridge.java",
            "engine/pytorch/agent/src/main/rust/Cargo.toml",
            "engine/pytorch/agent/src/main/rust/Cargo.lock",
            "engine/pytorch/agent/src/main/rust/src/lib.rs",
            "engine/pytorch/agent/native-api.json",
            "engine/pytorch/agent/generate_bindings.py",
            "engine/pytorch/python/abi/agent/pyproject.toml",
            "engine/pytorch/python/abi/agent/src/ifed_agent_abi/_bindings.py",
        ):
            with self.subTest(name=name):
                path = self.root / name
                path.parent.mkdir(parents=True, exist_ok=True)
                original = path.read_bytes() if path.exists() else None
                path.write_bytes(b"changed")
                with self.assertRaisesRegex(ValueError, "sources"):
                    self.verify()
                if original is None:
                    path.unlink()
                else:
                    path.write_bytes(original)

    def test_added_and_removed_sources_invalidate(self):
        path = self.root / "engine/pytorch/agent/src/main/cpp/new.cpp"
        path.write_text("new source")
        with self.assertRaisesRegex(ValueError, "sources"):
            self.verify()
        path.unlink()
        self.verify()
        (path.parent / "input").unlink()
        with self.assertRaisesRegex(ValueError, "sources"):
            self.verify()

    def test_wrong_expected_fingerprint_fails(self):
        with self.assertRaisesRegex(ValueError, "fingerprint"):
            bridge.verify(self.directory, "0" * 64, self.root)

    def test_platform_and_variant_mismatch_fail(self):
        for field in ("system", "arch", "variant", "os"):
            with self.subTest(field=field):
                current = bridge.context(self.root)
                current[field] = "different"
                with patch.object(bridge, "context", return_value=current):
                    with self.assertRaisesRegex(ValueError, field):
                        self.verify()

    def test_toolchain_change_changes_key(self):
        with patch.object(bridge.subprocess, "check_output", return_value="tool v1"):
            original = bridge.build_identity(self.root)
        with patch.object(bridge.subprocess, "check_output", return_value="tool v2"):
            changed = bridge.build_identity(self.root)
        self.assertNotEqual(bridge.digest(bridge.encoded(original)), bridge.digest(bridge.encoded(changed)))

    def test_corrupt_or_missing_library_fails(self):
        path = self.directory / sorted(bridge.required_libraries(self.identity))[0]
        path.write_bytes(b"corrupt")
        with self.assertRaisesRegex(ValueError, "checksums"):
            self.verify()
        path.unlink()
        with self.assertRaisesRegex(ValueError, "missing native"):
            self.verify()

    def test_extra_library_fails(self):
        (self.directory / "stale-library.so").write_bytes(b"stale")
        with self.assertRaisesRegex(ValueError, "checksums"):
            self.verify()

    def test_empty_or_symlink_library_fails(self):
        path = self.directory / "extra.so"
        path.touch()
        with self.assertRaisesRegex(ValueError, "invalid native"):
            self.verify()
        path.unlink()
        path.symlink_to(self.root / "gradlew")
        with self.assertRaisesRegex(ValueError, "invalid native"):
            self.verify()

    def test_incomplete_payload_cannot_be_sealed(self):
        (self.directory / "libc10.so" if self.identity["system"] == "Linux"
         else self.directory / "libc10.dylib").unlink()
        with self.assertRaisesRegex(ValueError, "missing native"):
            bridge.seal(self.directory, self.identity)

    def test_missing_manifest_fails(self):
        (self.directory / bridge.MANIFEST).unlink()
        with self.assertRaises(FileNotFoundError):
            self.verify()

    def test_manifest_cannot_redirect_library_checks(self):
        path = self.directory / bridge.MANIFEST
        manifest = json.loads(path.read_text())
        manifest["files"] = {"../outside": "ignored"}
        path.write_text(json.dumps(manifest))
        with self.assertRaisesRegex(ValueError, "checksums"):
            self.verify()


if __name__ == "__main__":
    unittest.main()
