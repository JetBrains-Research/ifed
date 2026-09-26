import importlib.util
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest


ROOT = Path(__file__).resolve().parents[2]
spec = importlib.util.spec_from_file_location("docker_cache", Path(__file__).with_name("docker-cache.py"))
docker_cache = importlib.util.module_from_spec(spec)
spec.loader.exec_module(docker_cache)


class DockerCacheTest(unittest.TestCase):
    def test_image_names_and_independent_cache_scopes(self):
        compose = {"name": "queue", "services": {
            "app": {"build": {"context": "."}},
            "worker": {"build": {"context": "."}, "image": "worker:test"},
            "database": {"image": "postgres:17"},
        }}
        targets = docker_cache.cache_overrides(compose)["target"]
        self.assertEqual(set(targets), {"app", "worker"})
        self.assertEqual(targets["app"]["tags"], ["queue-app"])
        self.assertEqual(targets["worker"]["tags"], ["worker:test"])
        self.assertNotEqual(targets["app"]["cache-to"], targets["worker"]["cache-to"])
        for target in targets.values():
            self.assertEqual(target["platforms"], ["linux/amd64"])
            self.assertIn("mode=max", target["cache-to"][0])
            self.assertIn("ignore-error=true", target["cache-to"][0])
            self.assertEqual(target["cache-from"][0], target["cache-to"][0].split(",mode=")[0])

    def test_cache_scope_is_shared_across_checkout_names(self):
        def target(project):
            return docker_cache.cache_overrides({
                "name": project, "services": {"app": {"build": "."}},
            })["target"]["app"]
        self.assertEqual(target("main")["cache-from"], target("queue")["cache-from"])
        self.assertNotEqual(target("main")["tags"], target("queue")["tags"])

    def test_no_targets_fails(self):
        with self.assertRaises(ValueError):
            docker_cache.cache_overrides({"name": "empty", "services": {}})

    def test_real_bake_plan_preserves_compose_dependencies_and_secrets(self):
        def run(*args):
            return json.loads(subprocess.check_output(args, cwd=ROOT, text=True))

        with tempfile.TemporaryDirectory() as tmp:
            directory = Path(tmp)
            netrc = directory / "netrc"
            netrc.touch()
            secrets = directory / "secrets.yaml"
            secrets.write_text(json.dumps({"secrets": {"netrc": {"file": str(netrc)}}}))
            files = ("-f", "docker-compose.yaml", "-f", str(secrets))
            compose = run("docker", "compose", *files, "config", "--format", "json")
            baseline = run("docker", "buildx", "bake", *files, "--print")
            overrides = directory / "cache.json"
            overrides.write_text(json.dumps(docker_cache.cache_overrides(compose)))
            plan = run("docker", "buildx", "bake", *files,
                       "-f", str(overrides), "--load", "--print")
        self.assertEqual(plan["group"], baseline["group"])
        self.assertEqual(set(plan["target"]), set(baseline["target"]))
        for name, target in plan["target"].items():
            for key, value in baseline["target"][name].items():
                if key not in ("tags", "platforms", "cache-from", "cache-to", "output"):
                    self.assertEqual(target[key], value, (name, key))
            self.assertEqual(target["tags"], [f"{compose['name']}-{name}"])
            self.assertEqual(target["output"][0]["type"], "docker")

    def test_prebuilt_startup_never_rebuilds(self):
        source = (ROOT / "examples/test.sh").read_text()
        function = source.split("compose_build() {", 1)[1].split("\n}\n", 1)[0]
        harness = """
set -uo pipefail
DOCKER_BUILD_TIMEOUT=10
RED= NC=
docker() { printf '%s\\n' "$*" > "$CALL_LOG"; return "${DOCKER_EXIT:-0}"; }
sleep() { :; }
compose_build() {
""" + function + "\n}\ncompose_build\n"
        with tempfile.TemporaryDirectory() as tmp:
            log = Path(tmp) / "call"
            for prebuilt, flag, status in [("true", "--no-build --pull never", 0),
                                            ("false", "--build", 0),
                                            ("true", "--no-build --pull never", 17)]:
                result = subprocess.run(["bash", "-c", harness], env={
                    **os.environ, "CALL_LOG": str(log), "DOCKER_EXIT": str(status),
                    "IFED_COMPOSE_PREBUILT": prebuilt,
                }, capture_output=True, text=True)
                self.assertEqual(result.returncode, status, result.stderr)
                self.assertEqual(log.read_text().strip(), f"compose --progress plain up {flag} -d")

    def test_workflows_build_before_using_prebuilt_images(self):
        def yaml(path):
            return json.loads(subprocess.check_output(
                ["yq", "-o=json", ".", str(ROOT / path)], text=True))

        action = yaml(".github/actions/build-ci-images/action.yaml")
        steps = action["runs"]["steps"]
        builder = next(step for step in steps if "setup-buildx-action@" in step.get("uses", ""))
        self.assertEqual(builder["with"]["driver"], "docker-container")
        self.assertIn("max-parallelism = 1", builder["with"]["buildkitd-config-inline"])
        builds = [step for step in steps if "bake-action@" in step.get("uses", "")]
        self.assertEqual(len(builds), 2)
        self.assertTrue(builds[0]["continue-on-error"])
        self.assertEqual(builds[1]["if"], "steps.build.outcome == 'failure'")
        self.assertFalse(builds[1].get("continue-on-error", False))
        for step in builds:
            self.assertTrue(step["with"]["load"])
            self.assertEqual(step["with"]["source"], ".")
            self.assertIn("ifed-docker-cache.json", step["with"]["files"])

        ci = yaml(".github/workflows/ci.yaml")
        steps = ci["jobs"]["test-huge"]["steps"]
        build_index = next(i for i, step in enumerate(steps)
                           if step.get("uses") == "./.github/actions/build-ci-images")
        test_index = next(i for i, step in enumerate(steps) if step.get("name") == "Test")
        self.assertLess(build_index, test_index)
        self.assertFalse(steps[build_index].get("continue-on-error", False))
        self.assertNotIn("if", steps[test_index])
        self.assertEqual(steps[test_index]["env"]["IFED_COMPOSE_PREBUILT"], "true")
        seed = yaml(".github/workflows/docker-cache.yaml")
        self.assertEqual(seed["on"]["push"]["branches"], ["main"])
        self.assertIn("./.github/actions/build-ci-images",
                      [step.get("uses") for step in seed["jobs"]["images"]["steps"]])

    def test_runtime_images_are_pulled_and_failures_propagate(self):
        action = json.loads(subprocess.check_output([
            "yq", "-o=json", ".", str(ROOT / ".github/actions/build-ci-images/action.yaml"),
        ], text=True))
        step = action["runs"]["steps"][0]
        self.assertEqual(step["name"], "Pull runtime images")
        self.assertNotIn("if", step)
        self.assertFalse(step.get("continue-on-error", False))
        harness = """
set -euo pipefail
calls=0
docker() {
  calls=$((calls + 1))
  printf '%s\\n' "$*" >> "$CALL_LOG"
  if (( calls <= FAIL_CALLS )); then return 17; fi
}
sleep() { :; }
""" + step["run"]
        with tempfile.TemporaryDirectory() as tmp:
            log = Path(tmp) / "calls"
            for failures, status, attempts in [(0, 0, 1), (1, 0, 2), (2, 17, 2)]:
                log.write_text("")
                result = subprocess.run(["bash", "-c", harness], env={
                    **os.environ, "CALL_LOG": str(log), "FAIL_CALLS": str(failures),
                }, capture_output=True, text=True)
                self.assertEqual(result.returncode, status, result.stderr)
                self.assertEqual(log.read_text().splitlines(),
                                 ["compose pull --ignore-buildable --policy missing"] * attempts)


if __name__ == "__main__":
    unittest.main()
