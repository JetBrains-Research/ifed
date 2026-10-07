import hashlib
import importlib.util
import io
import json
import os
import shutil
from pathlib import Path
import subprocess
import tarfile
import tempfile
import unittest
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[2]
SCRIPTS = ROOT / "script/native"
spec = importlib.util.spec_from_file_location("hive_bridge", SCRIPTS / "hive-bridge.py")
hive = importlib.util.module_from_spec(spec)
spec.loader.exec_module(hive)


class BridgeBuildTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.directory = Path(self.temp.name)
        self.bin = self.directory / "bin"
        self.bin.mkdir()
        self.log = self.directory / "commands.jsonl"
        self.env = dict(os.environ, PATH=f"{self.bin}:{os.environ['PATH']}",
                        COMMAND_LOG=str(self.log), STATE=str(self.directory / "state"))

    def executable(self, name, body):
        path = self.bin / name
        path.write_text("#!/usr/bin/env python3\n" + body)
        path.chmod(0o755)

    def docker(self, pull_failures=0, cached="", compile_code=0, platform_inspection=True):
        self.executable("docker", f'''
import json, os, pathlib, sys
args = sys.argv[1:]
with open(os.environ["COMMAND_LOG"], "a") as log:
    log.write(json.dumps(args) + "\\n")
if args[:2] == ["image", "inspect"]:
    if "--platform" in args and not {platform_inspection!r}:
        sys.exit(1)
    state = pathlib.Path(os.environ["STATE"])
    pulls = int(state.read_text()) if state.exists() else 0
    actual = "linux/amd64" if pulls > {pull_failures} else {cached!r}
    if "--platform" in args and actual != args[args.index("--platform") + 1]:
        sys.exit(1)
    reference = "ubuntu@sha256:verified-image" if "RepoDigests" in args[args.index("--format") + 1] else "sha256:verified-image"
    print(actual + " " + reference if actual else "")
    sys.exit(0 if actual else 1)
if args[0] == "pull":
    state = pathlib.Path(os.environ["STATE"])
    count = int(state.read_text()) if state.exists() else 0
    state.write_text(str(count + 1))
    sys.exit(1 if count < {pull_failures} else 0)
if args[0] == "run":
    sys.exit({compile_code})
raise AssertionError(args)
''')
        self.executable("sleep", "pass\n")

    def run_linux(self):
        return subprocess.run(["sh", str(SCRIPTS / "build-python-bridge-linux.sh"),
                               "linux/amd64", "ubuntu:noble", str(self.directory / "src"),
                               str(self.directory / "output/lib.so"), "jni_bridge.cpp"],
                              env=self.env, capture_output=True, text=True)

    def commands(self):
        return [json.loads(line) for line in self.log.read_text().splitlines()]

    def test_pull_retries_then_compiles_once(self):
        self.docker(pull_failures=2)
        self.assertEqual(self.run_linux().returncode, 0)
        commands = self.commands()
        self.assertEqual(sum(command[0] == "pull" for command in commands), 3)
        runs = [command for command in commands if command[0] == "run"]
        self.assertEqual(len(runs), 1)
        self.assertIn("--pull=never", runs[0])
        self.assertIn("ubuntu@sha256:verified-image", runs[0])
        self.assertNotIn("ubuntu:noble", runs[0])
        self.assertIn("jni_bridge.cpp", runs[0])

    def test_pull_exhaustion_never_compiles(self):
        self.docker(pull_failures=3)
        self.assertNotEqual(self.run_linux().returncode, 0)
        self.assertEqual(sum(command[0] == "pull" for command in self.commands()), 3)
        self.assertFalse(any(command[0] == "run" for command in self.commands()))

    def test_cached_matching_platform_skips_pull(self):
        self.docker(cached="linux/amd64")
        self.assertEqual(self.run_linux().returncode, 0)
        self.assertFalse(any(command[0] == "pull" for command in self.commands()))

    def test_older_docker_uses_verified_cached_image_id(self):
        self.docker(cached="linux/amd64", platform_inspection=False)
        self.assertEqual(self.run_linux().returncode, 0)
        commands = self.commands()
        self.assertFalse(any(command[0] == "pull" for command in commands))
        run = next(command for command in commands if command[0] == "run")
        self.assertIn("sha256:verified-image", run)

    def test_wrong_cached_architecture_pulls_target(self):
        self.docker(cached="linux/arm64")
        self.assertEqual(self.run_linux().returncode, 0)
        self.assertEqual(sum(command[0] == "pull" for command in self.commands()), 1)

    def test_compiler_failure_is_not_retried(self):
        self.docker(cached="linux/amd64", compile_code=42)
        self.assertEqual(self.run_linux().returncode, 42)
        self.assertEqual(sum(command[0] == "run" for command in self.commands()), 1)

    def test_shared_compiler_enforces_dynamic_python_linking(self):
        self.executable("dpkg", 'print("amd64")\n')
        self.executable("python3-config", 'import sys\nassert sys.argv[1:] == ["--includes"]\nprint("-I/python/include")\n')
        self.executable("g++", """
import json, os, pathlib, sys
args = sys.argv[1:]
with open(os.environ["COMMAND_LOG"], "a") as log:
    log.write(json.dumps(["g++", *args]) + "\\n")
pathlib.Path(args[args.index("-o") + 1]).write_bytes(b"ELF")
""")
        self.executable("readelf", """
import json, os, sys
with open(os.environ["COMMAND_LOG"], "a") as log:
    log.write(json.dumps(["readelf", *sys.argv[1:]]) + "\\n")
print(os.environ.get("ELF_DEPENDENCIES", ""))
raise SystemExit(int(os.environ.get("READELF_CODE", "0")))
""")
        for dependencies, code in [("NEEDED libstdc++.so.6", 0), ("NEEDED libpython3.12.so.1.0", 1)]:
            with self.subTest(dependencies=dependencies):
                self.env["ELF_DEPENDENCIES"] = dependencies
                result = subprocess.run(["sh", str(SCRIPTS / "compile-python-bridge.sh"), "compile",
                                         str(self.directory / "src"), "meter_jni_bridge.cpp",
                                         str(self.directory / "out/libmeter.so")], env=self.env,
                                        capture_output=True, text=True)
                self.assertEqual(result.returncode, code, result.stderr)
        self.env["READELF_CODE"] = "42"
        failed = subprocess.run(["sh", str(SCRIPTS / "compile-python-bridge.sh"), "compile",
                                 str(self.directory / "src"), "meter_jni_bridge.cpp",
                                 str(self.directory / "out/libmeter.so")], env=self.env,
                                capture_output=True, text=True)
        self.assertEqual(failed.returncode, 42)
        compiler = self.commands()[0]
        self.assertIn("-Wl,--unresolved-symbols=ignore-all", compiler)
        self.assertIn("-I/usr/lib/jvm/java-17-openjdk-amd64/include", compiler)
        self.assertTrue(any(argument.endswith("/meter_jni_bridge.cpp") for argument in compiler))
        self.assertTrue(any(argument.endswith("/python_embed.cpp") for argument in compiler))

    def archive(self, name="./libtorch.so", kind=tarfile.REGTYPE):
        archive = self.directory / "bridge.tar.gz"
        with tarfile.open(archive, "w:gz") as target:
            info = tarfile.TarInfo(name)
            info.type = kind
            info.linkname = "outside"
            data = b"native bytes"
            info.size = len(data) if kind == tarfile.REGTYPE else 0
            target.addfile(info, io.BytesIO(data) if info.size else None)
        checksum = self.directory / "bridge.sha256"
        checksum.write_text(hashlib.sha256(archive.read_bytes()).hexdigest() + "\n")
        return archive, checksum

    def test_checked_archive_extracts(self):
        archive, checksum = self.archive()
        output = self.directory / "native"
        hive.unpack(archive, checksum, output)
        self.assertEqual((output / "libtorch.so").read_bytes(), b"native bytes")

    def test_corrupt_archive_fails_before_extraction(self):
        archive, checksum = self.archive()
        archive.write_bytes(archive.read_bytes() + b"corrupted")
        output = self.directory / "native"
        with self.assertRaisesRegex(ValueError, "checksum mismatch"):
            hive.unpack(archive, checksum, output)
        self.assertFalse(output.exists())

    def test_archive_rejects_links_and_traversal(self):
        for name, kind in [("../outside", tarfile.REGTYPE), ("/outside", tarfile.REGTYPE),
                           ("libtorch.so", tarfile.SYMTYPE), ("libtorch.so", tarfile.LNKTYPE)]:
            with self.subTest(name=name, kind=kind):
                archive, checksum = self.archive(name, kind)
                with self.assertRaisesRegex(ValueError, "invalid bridge archive entry"):
                    hive.unpack(archive, checksum, self.directory / "native")

    def seeded(self):
        native = self.directory / "native"
        native.mkdir()
        for name in ("libpytorch_agent_bridge-linux-x86_64.so",
                     "libpytorch_agent_bridge_play-linux-x86_64.so",
                     "libc10.so", "libtorch.so", "libtorch_cpu.so"):
            (native / name).write_bytes(b"library")
        version = self.directory / "version"
        expected = self.directory / "expected"
        version.write_text("7c4b0c80\n")
        expected.write_text("7c4b0c80")
        return native, version, expected

    def verify(self, paths):
        with patch.object(hive.platform, "system", return_value="Linux"), \
                patch.object(hive.platform, "machine", return_value="x86_64"):
            hive.verify(*paths)

    def test_seed_version_and_required_libraries(self):
        paths = self.seeded()
        self.verify(paths)
        (paths[0] / "libpytorch_agent_bridge_play-linux-x86_64.so").unlink()
        with self.assertRaisesRegex(ValueError, "missing seeded"):
            self.verify(paths)

    def test_seed_wrong_source_version_fails(self):
        paths = self.seeded()
        paths[1].write_text("00000000")
        with self.assertRaisesRegex(ValueError, "does not match"):
            self.verify(paths)

    def test_seed_wrong_architecture_fails(self):
        paths = self.seeded()
        with patch.object(hive.platform, "system", return_value="Linux"), \
                patch.object(hive.platform, "machine", return_value="aarch64"):
            with self.assertRaisesRegex(ValueError, "missing seeded"):
                hive.verify(*paths)

    def test_seed_rejects_empty_and_symlink_libraries(self):
        paths = self.seeded()
        extra = paths[0] / "extra.so"
        extra.touch()
        with self.assertRaisesRegex(ValueError, "invalid seeded"):
            self.verify(paths)
        extra.unlink()
        extra.symlink_to(paths[1])
        with self.assertRaisesRegex(ValueError, "invalid seeded"):
            self.verify(paths)

    def test_prepare_reuses_checked_tarball_and_published_play_wheel(self):
        fixture = self.directory / "repo"
        scripts = fixture / "script/native"
        scripts.mkdir(parents=True)
        for name in ("prepare-hive-bridge.sh", "hive-bridge.py"):
            shutil.copyfile(SCRIPTS / name, scripts / name)
        version_file = fixture / "engine/pytorch/agent/build/generated-resources/bridge-version.txt"
        version_file.parent.mkdir(parents=True)
        version_file.write_text("7c4b0c80")
        pyproject = fixture / "engine/pytorch/python/abi/agent/pyproject.toml"
        pyproject.parent.mkdir(parents=True)
        pyproject.write_text('[project]\nversion = "3.0.2"\n')
        archive, checksum = self.archive("libpytorch_agent_bridge-linux-x86_64.so")
        self.env.update(ARCHIVE=str(archive), CHECKSUM=str(checksum), IFED_DEPS_BASE_URL="https://deps.test/ifed")
        self.executable("curl", """
import json, os, shutil, sys
with open(os.environ["COMMAND_LOG"], "a") as log:
    log.write(json.dumps(sys.argv[1:]) + "\\n")
shutil.copyfile(os.environ["CHECKSUM" if sys.argv[sys.argv.index("-o") - 1].endswith(".sha256") else "ARCHIVE"], sys.argv[-1])
""")
        self.executable("uv", """
import json, os, pathlib, sys
args = sys.argv[1:]
with open(os.environ["COMMAND_LOG"], "a") as log:
    log.write(json.dumps(args) + "\\n")
assert "--no-deps" in args and "--only-binary" in args
assert args[args.index("--default-index") + 1] == "https://packages.jetbrains.team/pypi/p/fed/python/simple/"
assert args[args.index("--python-platform") + 1] == "x86_64-manylinux_2_28"
assert args[-1].startswith("ifed-agent-abi==")
output = pathlib.Path(args[args.index("--target") + 1]) / "ifed_agent_abi/_native"
output.mkdir(parents=True)
(output / "libpytorch_agent_bridge_play-linux-x86_64.so").write_bytes(b"published play bridge")
""")
        output = self.directory / "context"
        result = subprocess.run(["bash", str(scripts / "prepare-hive-bridge.sh"), str(output)],
                                env=self.env, capture_output=True, text=True)
        self.assertEqual(result.returncode, 0, result.stderr)
        unpacked = self.directory / "unpacked"
        hive.unpack(output / "bridge.tar.gz", output / "bridge.sha256", unpacked)
        self.assertEqual((unpacked / "libpytorch_agent_bridge_play-linux-x86_64.so").read_bytes(),
                         b"published play bridge")
        self.assertEqual((unpacked / "libpytorch_agent_bridge-linux-x86_64.so").read_bytes(), b"native bytes")
        version = version_file.read_text().strip()
        self.assertEqual((output / "bridge-version.txt").read_text().strip(), version)
        commands = self.commands()
        self.assertEqual(len(commands), 3)
        self.assertIn("--retry-all-errors", commands[0])
        self.assertIn("https://deps.test/ifed/deps/pytorch-agent-bridge/7c4b0c80/linux-x86_64-cpu.tar.gz", commands[0])
        checksum.write_text("0" * 64)
        failed = subprocess.run(["bash", str(scripts / "prepare-hive-bridge.sh"), str(self.directory / "bad-context")],
                                env=self.env, capture_output=True, text=True)
        self.assertNotEqual(failed.returncode, 0)
        self.assertFalse((self.directory / "bad-context").exists())
        self.assertEqual(len(self.commands()), 5)

    def test_ensure_image_passes_named_context_and_job_limit(self):
        self.executable("gcloud", "raise SystemExit(1)\n")
        self.executable("docker", """
import json, os, sys
with open(os.environ["COMMAND_LOG"], "a") as log:
    log.write(json.dumps(sys.argv[1:]) + "\\n")
""")
        self.env.update(IMAGE_URL="example.test/hive:tag")
        result = subprocess.run(["bash", "-c",
                                 'source script/common/upgrade.sh; ensure_image agent/hive/Dockerfile '
                                 '--build-arg IFED_BRIDGE=published --build-context "hivebridge=/tmp/context with spaces" '
                                 '--build-arg IFED_CMAKE_JOBS=4'], cwd=ROOT,
                                env=self.env, capture_output=True, text=True)
        self.assertEqual(result.returncode, 0, result.stderr)
        build = self.commands()[0]
        self.assertEqual(build[:2], ["buildx", "build"])
        self.assertIn("hivebridge=/tmp/context with spaces", build)
        self.assertIn("IFED_CMAKE_JOBS=4", build)
        self.assertIn("IFED_BRIDGE=published", build)
        self.assertEqual(self.commands()[1], ["push", "example.test/hive:tag"])

    def test_shared_compiler_recipe_used_by_images_and_gradle(self):
        for image in ("executor/server/Dockerfile", "meter/server/Dockerfile"):
            text = (ROOT / image).read_text()
            self.assertEqual(text.count("compile-python-bridge.sh compile"), 2)
            self.assertNotIn("--ldflags --embed", text)
            self.assertNotIn("RUN g++", text)
        for module in ("engine/pytorch/server", "meter/server"):
            text = (ROOT / module / "build.gradle.kts").read_text()
            self.assertEqual(text.count("tasks.register<CompilePythonBridgeLinux>"), 2)
            self.assertNotIn('"docker", "run"', text)
            self.assertNotIn("@get:OutputDirectory", text)

    def test_pure_wheel_build_failure_stops_the_package_loop(self):
        fixture = self.directory / "repo/engine/pytorch/python"
        fixture.mkdir(parents=True)
        shutil.copyfile(ROOT / "engine/pytorch/python/Makefile", fixture / "Makefile")
        (fixture / "VERSION").write_text("6.0.4")
        self.executable("uv", """
import json, os, sys
with open(os.environ["COMMAND_LOG"], "a") as log:
    log.write(json.dumps(sys.argv[1:]) + "\\n")
if sys.argv[1] == "build":
    assert sys.argv[2] == "abi/server"
    raise SystemExit(42)
""")
        result = subprocess.run(["make", "wheels-pure"], cwd=fixture, env=self.env,
                                capture_output=True, text=True)
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(self.commands(), [["run", "--no-project", "--python", "3.13", "python", "check_torch_versions.py"],
                                          ["run", "--no-project", "--python", "3.13", "python", "check_server_dependencies.py"],
                                          ["build", "abi/server", "--out-dir", "dist"]])

    def test_pure_wheels_have_no_native_prerequisite(self):
        text = (ROOT / "build.gradle.kts").read_text()
        target = text.split('tasks.register<Exec>("buildPytorchWheels") {', 1)[1].split("\n}", 1)[0]
        self.assertNotIn("dependsOn", target)
        self.assertIn('commandLine("make", "wheels-pure")', target)
        self.assertIn('rootProject.tasks.named("buildPytorchAgentAbiWheel")',
                      (ROOT / "tool/build.gradle.kts").read_text())

    def test_hive_seed_skips_native_build_and_preserves_compose(self):
        image = (ROOT / "agent/hive/Dockerfile").read_text()
        self.assertIn("ARG IFED_CMAKE_JOBS=1", image)
        self.assertIn("IFED_PREBUILT_NATIVE_DIR=/opt/prebuilt-bridge/native", image)
        self.assertIn("IFED_PREBUILT_NATIVE_VERSION_FILE=/opt/prebuilt-bridge/bridge-version.txt", image)
        self.assertIn("FROM alpine:3 AS bridge-seeded", image)
        self.assertIn("FROM alpine:3 AS bridge-published", image)
        self.assertIn("seedbridge: service:bridge-seed", (ROOT / "docker-compose.yaml").read_text())
        upgrade = (ROOT / "agent/hive/stgn/upgrade.sh").read_text()
        self.assertIn("--build-arg IFED_BRIDGE=published", upgrade)
        self.assertIn('--build-context "hivebridge=$bridge_context"', upgrade)
        self.assertIn('trap \'rm -rf "$bridge_context"\' EXIT', upgrade)


if __name__ == "__main__":
    unittest.main()
