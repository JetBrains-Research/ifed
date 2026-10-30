import hashlib
import io
import json
import os
import subprocess
import tarfile
import tempfile
import unittest
from pathlib import Path


ROOT = Path(__file__).resolve().parents[2]
INSTALL = ROOT / "tool/install.sh"
VERSION = "261016.a1b2c3d4"
CANDIDATE = "261017.b2c3d4e5"


class InstallTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.directory = Path(self.temporary.name)
        self.home = self.directory / "home"
        self.home.mkdir()
        self.assets = self.directory / "assets" / f"tool-v{VERSION}"
        self.assets.mkdir(parents=True)
        self.archive = self.assets / f"ifed-{VERSION}.tar.gz"
        with tarfile.open(self.archive, "w:gz") as bundle:
            launcher = b"#!/bin/sh\nexit 0\n"
            entry = tarfile.TarInfo("ifed/ifed")
            entry.mode = 0o755
            entry.size = len(launcher)
            bundle.addfile(entry, io.BytesIO(launcher))
        digest = hashlib.sha256(self.archive.read_bytes()).hexdigest()
        self.checksum = self.assets / (self.archive.name + ".sha256")
        self.checksum.write_text(f"{digest}  {self.archive.name}\n")
        self.releases = self.directory / "releases.json"
        self.releases.write_text(json.dumps([
            {"tag_name": "bridge-v999", "draft": False},
            {"tag_name": f"tool-v{CANDIDATE}", "draft": False, "prerelease": True},
            {"tag_name": f"tool-v{VERSION}", "draft": False, "prerelease": False},
        ]))
        self.release = self.directory / "release.json"
        self.release.write_text(json.dumps({"tag_name": f"tool-v{VERSION}", "draft": False, "prerelease": False}))
        self.bin = self.directory / "bin"
        self.bin.mkdir()
        self.request_log = self.directory / "requests"
        curl = self.bin / "curl"
        curl.write_text("""#!/bin/sh
if [ "${IFED_TEST_USE_GH:-}" = 1 ]; then exit 22; fi
while [ "$#" -gt 0 ]; do
  case "$1" in
    -o) output=$2; shift 2 ;;
    -*) shift ;;
    *) url=$1; shift ;;
  esac
done
printf '%s\n' "$url" >> "$IFED_TEST_REQUEST_LOG"
case "$url" in
  "$IFED_RELEASES_API_URL?page=1") cp "$IFED_TEST_RELEASES" "$output" ;;
  "$IFED_RELEASES_API_URL?page="*) printf '[]' > "$output" ;;
  */releases/tags/tool-v*) cp "$IFED_TEST_RELEASE" "$output" ;;
  "$IFED_RELEASE_DOWNLOAD_BASE"/*) cp "$IFED_TEST_ASSETS/${url##*/}" "$output" ;;
  *) exit 1 ;;
esac
""")
        curl.chmod(0o755)
        gh = self.bin / "gh"
        gh.write_text("""#!/bin/sh
case "$1" in
  api) cat "$IFED_TEST_RELEASES" ;;
  release)
    shift 2
    while [ "$#" -gt 0 ]; do
      case "$1" in
        --pattern) pattern=$2; shift 2 ;;
        --dir) directory=$2; shift 2 ;;
        *) shift ;;
      esac
    done
    cp "$IFED_TEST_ASSETS/$pattern" "$directory/$pattern" ;;
  *) exit 1 ;;
esac
""")
        gh.chmod(0o755)
        java = self.bin / "java"
        java.write_text("#!/bin/sh\necho 'openjdk version \"17.0.1\"' >&2\n")
        java.chmod(0o755)

    def install(self, **overrides):
        env = os.environ | {
            "HOME": str(self.home),
            "PATH": str(self.bin) + os.pathsep + os.environ["PATH"],
            "SHELL": "/bin/sh",
            "IFED_RELEASES_API_URL": "https://example.test/releases",
            "IFED_RELEASE_DOWNLOAD_BASE": "https://example.test/download",
            "IFED_TEST_RELEASES": str(self.releases),
            "IFED_TEST_RELEASE": str(self.release),
            "IFED_TEST_ASSETS": str(self.assets),
            "IFED_TEST_REQUEST_LOG": str(self.request_log),
        } | overrides
        return subprocess.run(["sh", str(INSTALL)], env=env, capture_output=True, text=True)

    def test_installs_latest_tool_release(self):
        result = self.install()
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertEqual((self.home / ".local/ifed/version.txt").read_text().strip(), VERSION)
        self.assertFalse((self.home / ".ifed/channel").exists())

    def test_staging_selects_prerelease_and_saves_channel(self):
        candidate_assets = self.directory / "assets" / f"tool-v{CANDIDATE}"
        candidate_assets.mkdir()
        candidate_archive = candidate_assets / f"ifed-{CANDIDATE}.tar.gz"
        candidate_archive.write_bytes(self.archive.read_bytes())
        digest = hashlib.sha256(candidate_archive.read_bytes()).hexdigest()
        (candidate_assets / (candidate_archive.name + ".sha256")).write_text(f"{digest}  {candidate_archive.name}\n")
        result = self.install(IFED_CHANNEL="stgn", IFED_TEST_ASSETS=str(candidate_assets))
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertEqual((self.home / ".local/ifed/version.txt").read_text().strip(), CANDIDATE)
        self.assertEqual((self.home / ".ifed/channel").read_text().strip(), "stgn")

    def test_rejects_bad_checksum_before_install(self):
        self.checksum.write_text("0" * 64 + f"  {self.archive.name}\n")
        result = self.install()
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("SHA-256 mismatch", result.stderr)
        self.assertFalse((self.home / ".local/ifed").exists())

    def test_rejects_wrong_archive_name(self):
        self.checksum.write_text("0" * 64 + "  ifed-wrong.tar.gz\n")
        result = self.install(IFED_VERSION=VERSION)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("Invalid checksum file", result.stderr)

    def test_reports_when_no_tool_release_exists(self):
        self.releases.write_text('[{"tag_name":"bridge-v999"}]')
        result = self.install()
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("No valid tool-v<version> release found", result.stderr)

    def test_stable_rejects_explicit_prerelease(self):
        self.release.write_text(json.dumps({"tag_name": f"tool-v{VERSION}", "draft": False, "prerelease": True}))
        result = self.install(IFED_VERSION=VERSION)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("not available on channel stable", result.stderr)

    def test_private_release_uses_authenticated_gh_fallback(self):
        result = self.install(IFED_TEST_USE_GH="1")
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertEqual((self.home / ".local/ifed/version.txt").read_text().strip(), VERSION)

    def test_pinned_version_uses_mirror_release_api(self):
        result = self.install(IFED_VERSION=VERSION)
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertIn("https://example.test/releases/tags/tool-v" + VERSION,
                      self.request_log.read_text().splitlines())


if __name__ == "__main__":
    unittest.main()
