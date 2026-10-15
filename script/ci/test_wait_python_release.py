import os
import pathlib
import subprocess
import tempfile
import unittest


SCRIPT = pathlib.Path(__file__).with_name("wait-python-release.sh")


class WaitPythonReleaseTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = pathlib.Path(self.temp.name)
        self.repo = self.root / "repo"
        self.repo.mkdir()
        self.bin_dir = self.root / "bin"
        self.bin_dir.mkdir()
        self.git("init", "--quiet", "--initial-branch=main")
        self.git("config", "user.name", "Test")
        self.git("config", "user.email", "test@example.invalid")
        self.git("config", "commit.gpgsign", "false")
        self.write("engine/pytorch/python/VERSION", "1\n")
        self.commit()
        self.release_sha = self.git("rev-parse", "HEAD").stdout.strip()
        (self.bin_dir / "gh").write_text(
            "#!/usr/bin/env python3\n"
            "import json, os, sys\n"
            "if '--status' in sys.argv:\n"
            "    print(json.dumps([{'databaseId': 1, 'headSha': os.environ['RELEASE_SHA']}]))\n"
            "else:\n"
            "    print(json.dumps([{'databaseId': 2, 'status': 'completed', 'conclusion': 'success'}] "
            "if os.environ['EXACT_SUCCESS'] == '1' else []))\n"
        )
        (self.bin_dir / "seq").write_text("#!/bin/sh\necho 660\n")
        for path in self.bin_dir.iterdir():
            path.chmod(0o755)

    def git(self, *args):
        return subprocess.run(
            ["git", *args], cwd=self.repo, text=True, capture_output=True, check=True
        )

    def write(self, name, content):
        path = self.repo / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(content)

    def commit(self):
        self.git("add", ".")
        self.git("commit", "--quiet", "-m", "test")

    def run_gate(self, exact_success=False):
        env = dict(
            os.environ,
            PATH=f"{self.bin_dir}:{os.environ['PATH']}",
            RELEASE_SHA=self.release_sha,
            EXACT_SUCCESS="1" if exact_success else "0",
        )
        source_sha = self.git("rev-parse", "HEAD").stdout.strip()
        return subprocess.run(
            ["bash", str(SCRIPT), source_sha],
            cwd=self.repo, env=env, text=True, capture_output=True,
        )

    def test_previous_release_covers_unrelated_commit(self):
        self.write("docs/note.md", "unrelated\n")
        self.commit()
        result = self.run_gate()
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("unchanged wheel inputs", result.stdout)

    def test_changed_wheel_input_requires_new_release(self):
        self.write("engine/pytorch/python/VERSION", "2\n")
        self.commit()
        result = self.run_gate()
        self.assertEqual(result.returncode, 1)
        self.assertIn("Timed out waiting", result.stderr)

    def test_exact_success_covers_changed_wheel_input(self):
        self.write("engine/pytorch/python/VERSION", "2\n")
        self.commit()
        result = self.run_gate(exact_success=True)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("Python release verified", result.stdout)


if __name__ == "__main__":
    unittest.main()
