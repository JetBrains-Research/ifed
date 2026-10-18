import json
import tempfile
import unittest
from pathlib import Path

from check_cli_inventory import check


class CliInventoryTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        directory = Path(self.temporary.name)
        self.resolved = directory / "resolved.txt"
        self.reviewed = directory / "reviewed.json"
        self.resolved.write_text("example:library:1.0\n")
        self.reviewed.write_text(json.dumps({
            "format": 1,
            "artifacts": {"example:library:1.0": {"licenses": [{"name": "MIT"}], "evidence": "upstream POM"}},
        }))

    def test_accepts_matching_reviewed_inventory(self):
        check(self.resolved, self.reviewed)

    def test_rejects_new_dependency(self):
        self.resolved.write_text("example:library:1.0\nexample:new:1.0\n")
        with self.assertRaisesRegex(ValueError, "example:new:1.0"):
            check(self.resolved, self.reviewed)

    def test_rejects_missing_license_evidence(self):
        self.reviewed.write_text(json.dumps({"format": 1, "artifacts": {"example:library:1.0": {"licenses": [], "evidence": ""}}}))
        with self.assertRaisesRegex(ValueError, "license evidence is missing"):
            check(self.resolved, self.reviewed)


if __name__ == "__main__":
    unittest.main()
