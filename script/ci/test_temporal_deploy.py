import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest


ROOT = Path(__file__).resolve().parents[2]

MOCK_COMMAND = r'''
import json
import os
from pathlib import Path
import sys

command = Path(sys.argv[0]).name
args = sys.argv[1:]
with open(os.environ["DEPLOY_TEST_LOG"], "a") as output:
    output.write(json.dumps([command, *args]) + "\n")
scenario = os.environ["DEPLOY_TEST_SCENARIO"]

if command == "helm":
    if args[:2] == ["repo", "list"]:
        print("jetstack\ntemporal")
    elif args[:2] == ["upgrade", "--install"]:
        if args[2] == "reloader":
            if not Path(args[args.index("--values") + 1]).is_file():
                sys.exit("Reloader values file does not exist")
            if scenario == "reloader-failure":
                sys.exit(17)
    elif args[:1] != ["status"] and args[:2] != ["repo", "update"]:
        sys.exit("unexpected helm call: " + repr(args))
elif command == "gcloud":
    if args[:3] == ["secrets", "versions", "access"]:
        print("test-postgres-password")
    else:
        sys.exit("unexpected gcloud call: " + repr(args))
elif command == "kubectl":
    if args[:2] in (["config", "get-contexts"], ["config", "current-context"]):
        print("gke_test-project_test-zone_ifed-" + os.environ["IFED_ENV"])
    elif args[:2] == ["config", "use-context"]:
        pass
    elif args[:2] == ["create", "secret"]:
        print("kind: Secret")
    elif args[:1] == ["apply"]:
        sys.stdin.read()
    elif args[:1] == ["wait"]:
        if scenario in args or (scenario == "schema-failure" and "--for=condition=complete" in args):
            print("condition not met", file=sys.stderr)
            sys.exit(17)
    elif args[:2] == ["get", "jobs"]:
        print("job.batch/temporal-schema-9")
    elif args[:1] == ["logs"]:
        selector = args[args.index("-l") + 1]
        if selector != "app.kubernetes.io/instance=temporal,app.kubernetes.io/component=database":
            sys.exit("no matching schema pods")
        if "--all-containers=true" not in args:
            sys.exit("init-container logs were not requested")
        if "--ignore-errors=true" not in args:
            sys.exit("another container has no available logs")
        print("PREVIOUS_INIT_FAILURE" if "--previous" in args else "CURRENT_INIT_FAILURE")
    elif args[:2] == ["describe", "pods"]:
        print("Init Containers: create-default-namespace")
    elif args[:1] not in (["get"], ["exec"]):
        sys.exit("unexpected kubectl call: " + repr(args))
else:
    sys.exit("unexpected command: " + command)
'''


class TemporalDeployTest(unittest.TestCase):
    def run_deploy(self, environment, scenario):
        with tempfile.TemporaryDirectory() as tmp:
            directory = Path(tmp)
            for command in ("gcloud", "kubectl", "helm"):
                executable = directory / command
                executable.write_text(f"#!{sys.executable}\n" + MOCK_COMMAND)
                executable.chmod(0o755)
            log = directory / "calls.jsonl"
            result = subprocess.run(
                ["bash", str(ROOT / "temporal" / environment / "upgrade.sh")],
                cwd=ROOT,
                env={
                    **os.environ,
                    "PATH": str(directory) + os.pathsep + os.environ["PATH"],
                    "DEPLOY_TEST_LOG": str(log),
                    "DEPLOY_TEST_SCENARIO": scenario,
                    "CLOUDSDK_CORE_ACCOUNT": "deploy-test@jetbrains.com",
                    "IFED_CLUSTER_PROJECT": "test-project",
                    "IFED_CLUSTER_ZONE": "test-zone",
                    "IFED_STGN_CLUSTER_NAME": "ifed-stgn",
                    "IFED_PROD_CLUSTER_NAME": "ifed-prod",
                    "NAMESPACE": "default",
                },
                capture_output=True, text=True, timeout=20,
            )
            calls = [json.loads(line) for line in log.read_text().splitlines()]
        return result, calls

    def test_success_installs_reloader_and_waits_for_certificates_before_schema(self):
        for environment in ("stgn", "prod"):
            with self.subTest(environment=environment):
                result, calls = self.run_deploy(environment, "success")
                self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
                reloader = next(i for i, call in enumerate(calls) if call[:4] == ["helm", "upgrade", "--install", "reloader"])
                schema = next(i for i, call in enumerate(calls) if call[:4] == ["helm", "upgrade", "--install", "temporal"])
                self.assertLess(reloader, schema)
                for certificate in ("temporal-server-cert", "temporal-client-cert"):
                    index = next(i for i, call in enumerate(calls) if f"certificate/{certificate}" in call)
                    self.assertLess(reloader, index)
                    self.assertLess(index, schema)
                    self.assertEqual(calls[index][calls[index].index("-n") + 1], "default")
                self.assertIn("Schema setup complete", result.stdout)

    def test_certificate_failure_stops_before_database_changes(self):
        for environment in ("stgn", "prod"):
            for certificate in ("temporal-server-cert", "temporal-client-cert"):
                with self.subTest(environment=environment, certificate=certificate):
                    result, calls = self.run_deploy(environment, f"certificate/{certificate}")
                    self.assertNotEqual(result.returncode, 0)
                    self.assertNotIn("Certificate setup complete", result.stdout)
                    self.assertFalse(any(call[:4] == ["helm", "upgrade", "--install", "temporal"] for call in calls))
                    self.assertFalse(any(call[0] == "gcloud" for call in calls))

    def test_reloader_failure_stops_before_certificate_and_database_changes(self):
        for environment in ("stgn", "prod"):
            with self.subTest(environment=environment):
                result, calls = self.run_deploy(environment, "reloader-failure")
                self.assertNotEqual(result.returncode, 0)
                self.assertFalse(any(call[:2] == ["kubectl", "apply"] for call in calls))
                self.assertFalse(any(call[:4] == ["helm", "upgrade", "--install", "temporal"] for call in calls))

    def test_schema_failure_reports_current_and_previous_init_container_logs(self):
        for environment in ("stgn", "prod"):
            with self.subTest(environment=environment):
                result, calls = self.run_deploy(environment, "schema-failure")
                self.assertNotEqual(result.returncode, 0)
                self.assertIn("CURRENT_INIT_FAILURE", result.stdout)
                self.assertIn("PREVIOUS_INIT_FAILURE", result.stdout)
                self.assertIn("Init Containers: create-default-namespace", result.stdout)
                describe = next(call for call in calls if call[:3] == ["kubectl", "describe", "pods"])
                self.assertEqual(describe[describe.index("-l") + 1], "app.kubernetes.io/instance=temporal,app.kubernetes.io/component=database")
                self.assertNotIn("Deployment successful", result.stdout)


if __name__ == "__main__":
    unittest.main()
