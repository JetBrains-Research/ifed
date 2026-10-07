import json
import os
from pathlib import Path
import signal
import subprocess
import sys
import tempfile
import unittest


ROOT = Path(__file__).resolve().parents[2]


def render_chart(command, timeout=20):
    process = subprocess.Popen(command, cwd=ROOT, stdout=subprocess.PIPE,
                               stderr=subprocess.PIPE, text=True)
    try:
        stdout, stderr = process.communicate(timeout=timeout)
    except subprocess.TimeoutExpired:
        try:
            state = subprocess.run(
                ["ps", "-o", "pid,ppid,stat,etime,time,command", "-p", str(process.pid)],
                capture_output=True, text=True, timeout=2,
            ).stdout
        except (OSError, subprocess.TimeoutExpired) as error:
            state = str(error)
        process.send_signal(signal.SIGQUIT)
        try:
            stdout, stderr = process.communicate(timeout=2)
        except subprocess.TimeoutExpired:
            process.kill()
            stdout, stderr = process.communicate()
        raise AssertionError(
            f"Helm render timed out: {command!r}\nProcess state:\n{state}"
            f"\nStdout:\n{stdout[-20000:]}\nStderr and stack:\n{stderr[-20000:]}"
        )
    return subprocess.CompletedProcess(command, process.returncode, stdout, stderr)


MOCK_COMMAND = r'''
import json
import os
from pathlib import Path
import sys

command = Path(sys.argv[0]).name
args = sys.argv[1:]
log = Path(os.environ["DEPLOY_TEST_LOG"])
previous = [json.loads(line) for line in log.read_text().splitlines()] if log.exists() else []
with log.open("a") as output:
    output.write(json.dumps([command, *args]) + "\n")
scenario = os.environ["DEPLOY_TEST_SCENARIO"]
context = "gke_test-project_test-zone_ifed-" + os.environ["IFED_ENV"]

if command == "gcloud":
    if args[:3] == ["secrets", "versions", "access"]:
        reads = sum(call[:4] == ["gcloud", "secrets", "versions", "access"] for call in previous)
        if scenario in ("permission", "network", "missing") or (scenario == "second-read" and reads):
            print("secret fetch failed: " + scenario, file=sys.stderr)
            sys.exit(17)
        print("test-session-signing-key")
    elif args[:2] == ["secrets", "describe"]:
        sys.exit(17 if scenario in ("permission", "network", "missing") else 0)
    elif args[:3] != ["container", "images", "describe"]:
        sys.exit("unexpected gcloud call: " + repr(args))
elif command == "kubectl":
    if args[:2] in (["config", "get-contexts"], ["config", "current-context"]):
        print(context)
    elif args[:2] == ["create", "secret"]:
        if scenario == "create-secret":
            sys.exit(17)
        print("kind: Secret")
    elif args[:1] == ["apply"]:
        sys.stdin.read()
        if scenario == "apply-secret":
            sys.exit(17)
    elif args[:2] != ["config", "use-context"] and args[:1] != ["get"]:
        sys.exit("unexpected kubectl call: " + repr(args))
elif command == "helm":
    if args[:2] != ["upgrade", "--install"]:
        sys.exit("unexpected helm call: " + repr(args))
else:
    sys.exit("unexpected command: " + command)
'''


class SessionKeyDeployTest(unittest.TestCase):
    def run_deploy(self, environment, scenario):
        with tempfile.TemporaryDirectory() as tmp:
            directory = Path(tmp)
            for command in ("gcloud", "kubectl", "helm", "docker"):
                executable = directory / command
                executable.write_text(f"#!{sys.executable}\n" + MOCK_COMMAND)
                executable.chmod(0o755)
            log = directory / "calls.jsonl"
            result = subprocess.run(
                ["bash", str(ROOT / "auth/apikey" / environment / "upgrade.sh"), "test-image"],
                cwd=ROOT,
                env={
                    **os.environ,
                    "PATH": str(directory) + os.pathsep + os.environ["PATH"],
                    "DEPLOY_TEST_LOG": str(log),
                    "DEPLOY_TEST_SCENARIO": scenario,
                    "CLOUDSDK_CORE_ACCOUNT": "deploy-test@jetbrains.com",
                    "IFED_GCP_PROJECT": "test-project",
                    "IFED_CLUSTER_PROJECT": "test-project",
                    "IFED_CLUSTER_ZONE": "test-zone",
                    "IFED_STGN_CLUSTER_NAME": "ifed-stgn",
                    "IFED_PROD_CLUSTER_NAME": "ifed-prod",
                },
                capture_output=True, text=True, timeout=20,
            )
            calls = [json.loads(line) for line in log.read_text().splitlines()]
        return result, calls

    def test_secret_failures_stop_before_deployment(self):
        for environment in ("stgn", "prod"):
            for scenario in ("permission", "network", "missing", "second-read", "create-secret", "apply-secret"):
                with self.subTest(environment=environment, scenario=scenario):
                    result, calls = self.run_deploy(environment, scenario)
                    self.assertNotEqual(result.returncode, 0, result.stdout + result.stderr)
                    self.assertNotIn("Deployment successful", result.stdout)
                    self.assertFalse(any(call[0] in ("helm", "docker") for call in calls), calls)
                    self.assertFalse(any(call[:3] == ["gcloud", "container", "images"] for call in calls), calls)

    def test_success_syncs_the_environment_key_before_deployment(self):
        for environment in ("stgn", "prod"):
            with self.subTest(environment=environment):
                result, calls = self.run_deploy(environment, "success")
                self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
                self.assertIn("Deployment successful", result.stdout)
                reads = [call for call in calls if call[:4] == ["gcloud", "secrets", "versions", "access"]]
                self.assertTrue(reads, calls)
                for call in reads:
                    self.assertIn(f"--secret=ifed-{environment}-session-signing-key", call)
                    self.assertIn("--project=test-project", call)
                apply_index = next(i for i, call in enumerate(calls) if call[:2] == ["kubectl", "apply"])
                helm_index = next(i for i, call in enumerate(calls) if call[0] == "helm")
                self.assertLess(apply_index, helm_index)

    def test_rendered_deployment_requires_the_session_key(self):
        for environment in ("stgn", "prod"):
            with self.subTest(environment=environment):
                chart = ROOT / "auth/apikey/helm"
                result = render_chart([
                    "helm", "template", "oauth-apikey", str(chart),
                    "--values", str(chart / "defaults.yaml"),
                    "--values", str(ROOT / "auth/apikey" / environment / "values.yaml"),
                    "--set", "image.tag=test-image",
                    "--show-only", "templates/deployment.yaml",
                ])
                self.assertEqual(result.returncode, 0, result.stderr)
                self.assertIn("key: IFED_SESSION_SIGNING_KEY", result.stdout)
                self.assertIn("name: oauth-apikey-session", result.stdout)
                self.assertIn("optional: false", result.stdout)


if __name__ == "__main__":
    unittest.main()
