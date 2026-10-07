import http.server
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import threading
import unittest


ROOT = Path(__file__).resolve().parents[2]
TOKEN = 'publish-test-secret-"\\$value'


class PublishCredentialsTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.root = Path(self.temporary.name)
        for name in ("tool", "script/common", "engine/pytorch/agent", "gradle/wrapper", "bin", "payload"):
            (self.root / name).mkdir(parents=True)
        for name in (
            "tool/deploy.sh", "tool/install.sh", "script/common/deploy-dep.sh",
            "script/common/gcloud-account.sh", "script/common/publish-curl.sh",
            "engine/pytorch/agent/deploy.sh",
        ):
            shutil.copy2(ROOT / name, self.root / name)
        (self.root / "gradle/wrapper/gradle-wrapper.jar").touch()
        (self.root / "payload/data").write_text("artifact contents")
        self.write_executable("gradlew", """#!/usr/bin/env bash
mkdir -p tool/build/libs
printf 'jar contents' > tool/build/libs/tool-test-all.jar
mkdir -p engine/pytorch/agent/build/generated-resources
printf '1.0.0' > engine/pytorch/agent/build/generated-resources/bridge-version.txt
""")
        self.write_executable("bin/sleep", "#!/usr/bin/env bash\nexit 0\n")
        self.write_executable("bin/gsutil", """#!/usr/bin/env python3
import pathlib, sys
if 'cp' in sys.argv and not sys.argv[-1].startswith('gs://'):
    pathlib.Path(sys.argv[-1]).write_text('mirrored contents')
""")
        self.write_executable("bin/curl", """#!/usr/bin/env python3
import json, os, pathlib, sys
args = sys.argv[1:]
assert os.environ['CURL_TEST_TOKEN'] not in '\\0'.join(args), 'token in argv'
if '-sfI' in args:
    sys.exit(22)
assert 'FEDOR_PUBLISH_TOKEN' not in os.environ, 'token inherited by curl'
assert args[:2] == ['--header', '@-'], args
header = sys.stdin.read()
assert header == 'Authorization: Bearer ' + os.environ['CURL_TEST_TOKEN'] + '\\n', 'wrong header'
path = pathlib.Path(os.environ['CURL_TEST_LOG'])
calls = json.loads(path.read_text()) if path.exists() else []
upload = pathlib.Path(args[args.index('-T') + 1])
assert upload.is_file(), 'missing artifact'
calls.append({'args': args, 'header': header, 'upload': str(upload.resolve())})
path.write_text(json.dumps(calls))
codes = json.loads(os.environ['CURL_TEST_CODES'])
code = codes[min(len(calls) - 1, len(codes) - 1)]
if '-w' in args:
    print(code, end='')
sys.exit(0 if code == 200 else 22)
""")

    def write_executable(self, name, content):
        path = self.root / name
        path.write_text(content)
        path.chmod(0o755)

    def run_deploy(self, kind, codes=(200,), token=TOKEN):
        log = self.root / "curl.json"
        log.unlink(missing_ok=True)
        env = {
            **os.environ,
            "PATH": f"{self.root / 'bin'}:{os.environ['PATH']}",
            "FEDOR_PUBLISH_TOKEN": token,
            "CURL_TEST_TOKEN": TOKEN,
            "CURL_TEST_LOG": str(log),
            "CURL_TEST_CODES": json.dumps(codes),
            "IFED_DEPS_GCS_BUCKET": "test-bucket",
            "CLOUDSDK_CORE_ACCOUNT": "test@jetbrains.com",
        }
        if kind == "tool":
            command = ["bash", "-x", "tool/deploy.sh", "stgn", "--no-deps"]
        elif kind == "mirror":
            command = ["bash", "-x", "engine/pytorch/agent/deploy.sh", "linux-x86_64"]
        else:
            command = ["bash", "-x", "script/common/deploy-dep.sh",
                       "bridge", "1.0.0", "linux", "cpu", "payload"]
        result = subprocess.run(command, cwd=self.root, env=env, capture_output=True,
                                text=True, timeout=30)
        self.assertNotIn(TOKEN, result.stdout + result.stderr)
        calls = json.loads(log.read_text()) if log.exists() else []
        for call in calls:
            self.assertEqual(f"Authorization: Bearer {TOKEN}\n", call["header"])
            if kind in ("dependency", "mirror"):
                self.assertFalse(Path(call["upload"]).exists(), "temporary upload not removed")
        return result, calls

    def test_uploads_send_header_without_exposing_token(self):
        for kind, expected in (("tool", 4), ("dependency", 2), ("mirror", 2)):
            with self.subTest(kind=kind):
                result, calls = self.run_deploy(kind)
                self.assertEqual(0, result.returncode, result.stderr)
                self.assertEqual(expected, len(calls))

    def test_transient_failure_retries_with_authentication(self):
        for kind, expected in (("tool", 5), ("dependency", 3)):
            with self.subTest(kind=kind):
                result, calls = self.run_deploy(kind, codes=(503, 200))
                self.assertEqual(0, result.returncode, result.stderr)
                self.assertEqual(expected, len(calls))

    def test_permanent_failure_propagates(self):
        for kind, attempts in (("tool", 3), ("dependency", 5), ("mirror", 1)):
            with self.subTest(kind=kind):
                result, calls = self.run_deploy(kind, codes=(503,))
                self.assertNotEqual(0, result.returncode)
                self.assertEqual(attempts, len(calls))

    def test_missing_token_never_invokes_curl(self):
        for kind in ("tool", "dependency", "mirror"):
            with self.subTest(kind=kind):
                result, calls = self.run_deploy(kind, token="")
                self.assertNotEqual(0, result.returncode)
                self.assertIn("FEDOR_PUBLISH_TOKEN is not set", result.stderr)
                self.assertEqual([], calls)

    def test_header_injection_is_rejected_without_logging_token(self):
        for kind in ("tool", "dependency", "mirror"):
            with self.subTest(kind=kind):
                result, calls = self.run_deploy(kind, token=TOKEN + "\r\nInjected: yes")
                self.assertNotEqual(0, result.returncode)
                self.assertIn("must not contain line breaks", result.stderr)
                self.assertEqual([], calls)

    def test_real_curl_sends_authorization_and_artifact(self):
        received = []

        class Handler(http.server.BaseHTTPRequestHandler):
            def do_PUT(self):
                received.append((self.headers["Authorization"],
                                 self.rfile.read(int(self.headers["Content-Length"]))))
                self.send_response(200)
                self.end_headers()

            def log_message(self, *args):
                pass

        server = http.server.HTTPServer(("127.0.0.1", 0), Handler)
        worker = threading.Thread(target=server.serve_forever, daemon=True)
        worker.start()
        try:
            result = subprocess.run(
                ["bash", "-xc", 'source "$1"; publish_curl -fsS --noproxy "*" "$2" -T "$3"',
                 "publish-test", str(ROOT / "script/common/publish-curl.sh"),
                 f"http://127.0.0.1:{server.server_port}/artifact", str(self.root / "payload/data")],
                env={**os.environ, "FEDOR_PUBLISH_TOKEN": TOKEN},
                capture_output=True, text=True, timeout=10,
            )
            self.assertEqual(0, result.returncode, result.stderr)
            self.assertNotIn(TOKEN, result.stdout + result.stderr)
            self.assertEqual([(f"Bearer {TOKEN}", b"artifact contents")], received)
        finally:
            server.shutdown()
            server.server_close()
            worker.join(timeout=5)


if __name__ == "__main__":
    unittest.main()
