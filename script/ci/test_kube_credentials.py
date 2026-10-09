import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest


ROOT = Path(__file__).resolve().parents[2]
OIDC_TIMEOUT = (
    "ERROR: There was a problem refreshing your current auth tokens: "
    "('Unable to retrieve Identity Pool subject token', "
    "'upstream connect error or disconnect/reset before headers. "
    "retried and the latest reset reason: connection timeout')"
)

MOCK_COMMAND = r'''
import json
import os
from pathlib import Path
import sys

command = Path(sys.argv[0]).name
args = sys.argv[1:]
log = Path(os.environ["CREDENTIAL_TEST_LOG"])
previous = [json.loads(line) for line in log.read_text().splitlines()] if log.exists() else []
with log.open("a") as output:
    output.write(json.dumps({
        "command": command, "args": args, "kubeconfig": os.environ["KUBECONFIG"],
    }) + "\n")

if command == "gcloud":
    if args[:3] != ["container", "clusters", "get-credentials"]:
        sys.exit("unexpected gcloud call: " + repr(args))
    attempts = sum(call["command"] == "gcloud" for call in previous)
    errors = json.loads(os.environ["CREDENTIAL_TEST_ERRORS"])
    if attempts < len(errors):
        print(errors[attempts], file=sys.stderr)
        sys.exit(17)
    Path(os.environ["KUBECONFIG"]).write_text("generated context")
    print("kubeconfig entry generated for " + args[3])
elif command == "kubectl":
    if args[:2] == ["config", "get-contexts"]:
        if os.environ["CREDENTIAL_TEST_CACHED"] == "1":
            print("gke_test-project_test-zone_ifed-" + os.environ["IFED_ENV"])
    elif args[:2] == ["config", "use-context"]:
        pass
    elif args[:2] == ["get", "deploy"]:
        print("example.test/assigner:main-candidate")
    else:
        sys.exit("unexpected kubectl call: " + repr(args))
elif command != "sleep":
    sys.exit("unexpected command: " + command)
'''


class KubeCredentialsTest(unittest.TestCase):
    def run_fetch(self, errors=(), environment="stgn", promotion=False, cached=False):
        with tempfile.TemporaryDirectory() as tmp:
            directory = Path(tmp)
            for command in ("gcloud", "kubectl", "sleep"):
                executable = directory / command
                executable.write_text(f"#!{sys.executable}\n" + MOCK_COMMAND)
                executable.chmod(0o755)
            runner = directory / "run.sh"
            runner.write_text('''#!/usr/bin/env bash
set -e
source "$CREDENTIAL_TEST_UPGRADE"
if [[ "$CREDENTIAL_TEST_PROMOTION" == 1 ]]; then
  RELEASE_NAME=assigner
  HELM_DIR="$CREDENTIAL_TEST_HELM_DIR"
  resolve_promotion_tag ""
  echo "PROMOTED=$IMAGE_TAG"
else
  ensure_kube_context
  echo READY
fi
''')
            (directory / "defaults.yaml").write_text("image:\n  repository: example.test/assigner\n")
            original_config = directory / "original-config"
            original_config.write_text("original context")
            log = directory / "calls.jsonl"
            result = subprocess.run(
                ["bash", str(runner)], cwd=ROOT,
                env={
                    **os.environ,
                    "PATH": str(directory) + os.pathsep + os.environ["PATH"],
                    "KUBECONFIG": str(original_config),
                    "CREDENTIAL_TEST_UPGRADE": str(ROOT / "script/common/upgrade.sh"),
                    "CREDENTIAL_TEST_HELM_DIR": str(directory),
                    "CREDENTIAL_TEST_LOG": str(log),
                    "CREDENTIAL_TEST_ERRORS": json.dumps(errors),
                    "CREDENTIAL_TEST_PROMOTION": "1" if promotion else "0",
                    "CREDENTIAL_TEST_CACHED": "1" if cached else "0",
                    "CLOUDSDK_CORE_ACCOUNT": "deploy-test@example.test",
                    "IFED_ENV": environment,
                    "IFED_CLUSTER_PROJECT": "test-project",
                    "IFED_CLUSTER_ZONE": "test-zone",
                    "IFED_STGN_CLUSTER_NAME": "ifed-stgn",
                    "IFED_PROD_CLUSTER_NAME": "ifed-prod",
                    "NAMESPACE": "default",
                },
                capture_output=True, text=True, timeout=20,
            )
            calls = [json.loads(line) for line in log.read_text().splitlines()]
            self.assertEqual(original_config.read_text(), "original context")
            for call in calls:
                self.assertNotEqual(call["kubeconfig"], str(original_config))
                self.assertFalse(Path(call["kubeconfig"]).exists(), "temporary kubeconfig leaked")
        return result, calls

    def test_success_needs_one_attempt_and_no_delay(self):
        for environment in ("stgn", "prod"):
            with self.subTest(environment=environment):
                result, calls = self.run_fetch(environment=environment)
                self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
                self.assertIn("READY", result.stdout)
                fetches = [call for call in calls if call["command"] == "gcloud"]
                self.assertEqual(len(fetches), 1)
                self.assertEqual(fetches[0]["args"], [
                    "container", "clusters", "get-credentials", "ifed-" + environment,
                    "--zone", "test-zone", "--project", "test-project", "--quiet",
                ])
                self.assertFalse(any(call["command"] == "sleep" for call in calls))

    def test_transient_oidc_failures_recover_with_backoff(self):
        result, calls = self.run_fetch([OIDC_TIMEOUT, OIDC_TIMEOUT])
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertIn("READY", result.stdout)
        self.assertEqual(sum(call["command"] == "gcloud" for call in calls), 3)
        self.assertEqual([call["args"] for call in calls if call["command"] == "sleep"], [["5"], ["10"]])
        self.assertEqual(result.stderr.count(OIDC_TIMEOUT), 2)
        self.assertEqual(len({call["kubeconfig"] for call in calls}), 1)

    def test_transient_failures_stop_after_five_attempts(self):
        result, calls = self.run_fetch([OIDC_TIMEOUT] * 5)
        self.assertEqual(result.returncode, 17, result.stdout + result.stderr)
        self.assertNotIn("READY", result.stdout)
        self.assertEqual(sum(call["command"] == "gcloud" for call in calls), 5)
        self.assertEqual([call["args"] for call in calls if call["command"] == "sleep"],
                         [["5"], ["10"], ["20"], ["40"]])

    def test_transport_and_temporary_http_failures_retry(self):
        for error in (
            "Read timed out", "Connection reset by peer", "Connection aborted",
            "Connection refused", "HTTPError 429", "HTTPError 500", "HTTPError 502",
            "HTTPError 503", "HTTPError 504", "Service unavailable",
        ):
            with self.subTest(error=error):
                result, calls = self.run_fetch([error])
                self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
                self.assertEqual(sum(call["command"] == "gcloud" for call in calls), 2)

    def test_permanent_errors_fail_without_retry(self):
        for error in (
            "HTTPError 401: invalid credentials", "HTTPError 403: Permission denied",
            "HTTPError 404: cluster not found", "invalid_grant: token expired",
            "Unable to retrieve Identity Pool subject token: invalid audience",
        ):
            with self.subTest(error=error):
                result, calls = self.run_fetch([error])
                self.assertEqual(result.returncode, 17, result.stdout + result.stderr)
                self.assertNotIn("READY", result.stdout)
                self.assertIn(error, result.stderr)
                self.assertEqual(sum(call["command"] == "gcloud" for call in calls), 1)
                self.assertFalse(any(call["command"] == "sleep" for call in calls))

    def test_cached_context_skips_credential_fetch(self):
        result, calls = self.run_fetch(cached=True)
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertFalse(any(call["command"] in ("gcloud", "sleep") for call in calls))
        self.assertTrue(any(call["args"][:2] == ["config", "use-context"] for call in calls))

    def test_promotion_recovers_and_cleans_up_the_temporary_context(self):
        result, calls = self.run_fetch([OIDC_TIMEOUT], environment="prod", promotion=True)
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertIn("PROMOTED=main-candidate", result.stdout)
        fetches = [call for call in calls if call["command"] == "gcloud"]
        self.assertEqual(len(fetches), 2)
        self.assertTrue(all(call["args"][3] == "ifed-stgn" for call in fetches))

    def test_promotion_stops_and_cleans_up_after_retry_exhaustion(self):
        result, calls = self.run_fetch([OIDC_TIMEOUT] * 5, environment="prod", promotion=True)
        self.assertNotEqual(result.returncode, 0)
        self.assertNotIn("PROMOTED=", result.stdout)
        self.assertEqual(sum(call["command"] == "gcloud" for call in calls), 5)
        self.assertFalse(any(call["command"] == "kubectl" for call in calls))


if __name__ == "__main__":
    unittest.main()
