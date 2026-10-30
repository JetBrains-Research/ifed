import base64
import hashlib
import io
import json
import os
import subprocess
import tempfile
import unittest
import urllib.error
import zipfile
from pathlib import Path
from unittest.mock import patch

import agent_sdk_central_bundle as bundle
import upload_agent_sdk_central as portal


VERSION = "0.0.0"


def fixture(stage: Path) -> Path:
    directory = stage / bundle.GROUP_PATH / VERSION
    directory.mkdir(parents=True)
    base = directory / f"agent-sdk-{VERSION}"
    worker_bytes = io.BytesIO()
    with zipfile.ZipFile(worker_bytes, "w") as worker:
        worker.writestr("worker.txt", "worker")
    for suffix in (".jar", "-sources.jar", "-javadoc.jar"):
        with zipfile.ZipFile(f"{base}{suffix}", "w") as jar:
            jar.writestr("META-INF/ifed/LICENSE", (bundle.ROOT / "LICENSE").read_bytes())
            jar.writestr("META-INF/ifed/THIRD_PARTY_NOTICES.txt", (bundle.ROOT / "agent/factory/THIRD_PARTY_NOTICES.txt").read_bytes())
            if suffix == ".jar":
                jar.writestr("embedded/agent-worker.jar", worker_bytes.getvalue())
    Path(f"{base}.pom").write_text(
        '<project xmlns="http://maven.apache.org/POM/4.0.0">'
        '<groupId>org.jetbrains.ifed</groupId><artifactId>agent-sdk</artifactId>'
        f"<version>{VERSION}</version></project>"
    )
    return directory


class CentralBundleTest(unittest.TestCase):
    def test_stage_rejects_unpublished_module_metadata(self):
        with tempfile.TemporaryDirectory() as temp:
            stage = Path(temp)
            directory = fixture(stage)
            (directory / f"agent-sdk-{VERSION}.module").write_text("{}")
            with self.assertRaisesRegex(ValueError, "exactly the four"):
                bundle.verify_stage(stage, VERSION)

    def test_signs_four_files_and_checksums(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            stage = root / "stage"
            fixture(stage)
            home = root / "gpg"
            home.mkdir(mode=0o700)

            def gpg(args, data=None):
                return subprocess.run(
                    ["gpg", "--homedir", str(home), "--batch", "--yes", *args],
                    input=data, capture_output=True, check=True,
                ).stdout

            gpg(["--pinentry-mode", "loopback", "--passphrase-fd", "0", "--quick-generate-key",
                 "IFED Test <ifed-test@example.org>", "rsa2048", "sign", "0"], b"test-passphrase\n")
            listing = gpg(["--with-colons", "--list-secret-keys"]).decode()
            fingerprint = next(line.split(":")[9] for line in listing.splitlines() if line.startswith("fpr:"))
            key = gpg(["--pinentry-mode", "loopback", "--passphrase-fd", "0", "--export-secret-keys", fingerprint],
                      b"test-passphrase\n")
            output = root / "bundle.zip"
            secrets = {
                "IFED_CENTRAL_GPG_PRIVATE_KEY_B64": base64.b64encode(key).decode(),
                "IFED_CENTRAL_GPG_PASSPHRASE": "test-passphrase",
                "IFED_CENTRAL_GPG_FINGERPRINT": fingerprint,
            }
            with patch.dict(os.environ, secrets):
                bundle.signed_bundle(stage, VERSION, output)
            with zipfile.ZipFile(output) as archive:
                names = archive.namelist()
                self.assertEqual(len(names), 20)
                jar = f"{bundle.GROUP_PATH}/{VERSION}/agent-sdk-{VERSION}.jar"
                self.assertEqual(archive.read(jar + ".sha256").decode(), hashlib.sha256(archive.read(jar)).hexdigest())
                self.assertIn(jar + ".asc", names)

    def test_portal_upload_uses_manual_publication(self):
        deployment_id = "28570f16-da32-4c14-bd2e-c1acc0782365"
        with tempfile.TemporaryDirectory() as temp:
            candidate = Path(temp) / "bundle.zip"
            candidate.write_bytes(b"bundle")
            calls = []

            def request(url, token, data, content_type=None):
                calls.append((url, data, content_type))
                if url.endswith("/status?id=" + deployment_id):
                    return json.dumps({"deploymentId": deployment_id, "deploymentState": "VALIDATED"}).encode()
                return deployment_id.encode()

            with patch.dict(os.environ, {"IFED_CENTRAL_PORTAL_USERNAME": "user", "IFED_CENTRAL_PORTAL_PASSWORD": "pass"}), \
                 patch.object(portal, "portal_request", request):
                self.assertEqual(portal.upload(candidate, VERSION), deployment_id)
            self.assertIn("publishingType=USER_MANAGED", calls[0][0])
            self.assertIn(b"name=\"bundle\"", calls[0][1])
            self.assertTrue(calls[0][2].startswith("multipart/form-data; boundary="))

    def test_public_version_check_rejects_existing_release(self):
        with patch.object(portal.urllib.request, "urlopen"):
            with self.assertRaisesRegex(ValueError, "already on Maven Central"):
                portal.check_public_version(VERSION)
        with patch.object(portal.urllib.request, "urlopen", side_effect=urllib.error.HTTPError("url", 404, "", {}, None)):
            portal.check_public_version(VERSION)

    def test_portal_version_check_finds_existing_deployment_on_later_page(self):
        responses = [
            {"deployments": [{"deploymentId": "other", "deploymentName": "other"}], "pageCount": 2},
            {"deployments": [{"deploymentId": "existing", "deploymentName": "custom", "deploymentComponents": [
                {"purl": f"pkg:maven/org.jetbrains.ifed/agent-sdk@{VERSION}"}
            ]}], "pageCount": 2},
        ]
        requests = []

        def get(request, timeout):
            requests.append(request.full_url)
            return io.BytesIO(json.dumps(responses[len(requests) - 1]).encode())

        with patch.dict(os.environ, {"IFED_CENTRAL_PORTAL_USERNAME": "user", "IFED_CENTRAL_PORTAL_PASSWORD": "pass"}), \
             patch.object(portal.urllib.request, "urlopen", side_effect=get):
            with self.assertRaisesRegex(ValueError, "existing"):
                portal.check_portal_version(VERSION)
        self.assertIn("page=1", requests[1])

    def test_portal_version_check_allows_unrelated_deployments(self):
        listing = {"deployments": [{"deploymentId": "other", "deploymentName": "agent-sdk-1.2.3",
                                   "deploymentComponents": [{"purl": "pkg:maven/org.jetbrains.ifed/other@0.0.0"}]}],
                   "pageCount": 1}
        with patch.dict(os.environ, {"IFED_CENTRAL_PORTAL_USERNAME": "user", "IFED_CENTRAL_PORTAL_PASSWORD": "pass"}), \
             patch.object(portal.urllib.request, "urlopen", return_value=io.BytesIO(json.dumps(listing).encode())):
            portal.check_portal_version(VERSION)


if __name__ == "__main__":
    unittest.main()
