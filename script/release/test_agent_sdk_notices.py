import json
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

import render_agent_sdk_notices as notices


class AgentSdkNoticeTest(unittest.TestCase):
    def test_rejects_stale_covered_source_link(self):
        inventory = json.loads(notices.INVENTORY.read_text())
        old = next(coordinate for coordinate in notices.SOURCES if coordinate.startswith("ch.qos.logback:logback-core:"))
        new = old + ".changed"
        inventory["artifacts"][new] = inventory["artifacts"].pop(old)
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "inventory.json"
            path.write_text(json.dumps(inventory))
            with patch.object(notices, "INVENTORY", path):
                with self.assertRaisesRegex(ValueError, "source links need review"):
                    notices.render()


if __name__ == "__main__":
    unittest.main()
