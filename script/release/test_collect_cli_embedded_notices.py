import json
import tempfile
import unittest
from pathlib import Path
from zipfile import ZipFile

from collect_cli_embedded_notices import render


class EmbeddedNoticeTest(unittest.TestCase):
    def test_collects_exact_artifacts_and_deduplicates_text(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            inventory = root / "inventory.json"
            inventory.write_text(json.dumps({"artifacts": {"org.example:a:1": {}, "org.example:b:1": {}}}))
            report = root / "artifacts.tsv"
            lines = []
            for name in ("a", "b"):
                jar = root / f"{name}.jar"
                with ZipFile(jar, "w") as archive:
                    archive.writestr("META-INF/NOTICE", "Copyright Example\r\nPermission granted\r\n")
                    archive.writestr("org/example/NoticeReference.class", b"binary")
                lines.append(f"org.example:{name}:1\t{jar}")
            report.write_text("\n".join(lines) + "\n")

            result = render(report, inventory)
            self.assertEqual(result.count("Copyright Example"), 1)
            self.assertIn("org.example:a:1 :: META-INF/NOTICE", result)
            self.assertIn("org.example:b:1 :: META-INF/NOTICE", result)
            self.assertNotIn("NoticeReference.class", result)
            self.assertNotIn("\r", result)

    def test_rejects_missing_artifacts(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            inventory = root / "inventory.json"
            inventory.write_text(json.dumps({"artifacts": {"org.example:a:1": {}}}))
            report = root / "artifacts.tsv"
            report.write_text("")
            with self.assertRaisesRegex(ValueError, "Missing CLI artifacts"):
                render(report, inventory)


if __name__ == "__main__":
    unittest.main()
