import contextlib
import hashlib
import io
import json
import tempfile
import unittest
import zipfile
from pathlib import Path

from tools.tab3_transition.create_orb_round_review_bundle import create


class OrbRoundReviewBundleTest(unittest.TestCase):
    def test_missing_frames_and_export_remain_explicitly_unrun(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            with contextlib.redirect_stdout(io.StringIO()):
                result = create(root, "round05")
            summary = json.loads((root / "reviewable/SUMMARY.json").read_text())
            self.assertEqual("INCOMPLETE_OR_NOT_RUN", summary["runtimeCaptureStatus"])
            self.assertEqual("NOT_RUN", summary["exportStatus"])
            self.assertIsNone(summary["sessionPass"])
            self.assertTrue(all(not present for present in summary["frames"].values()))
            archive = Path(result["archive"])
            self.assertEqual(hashlib.sha256(archive.read_bytes()).hexdigest(), result["sha256"])
            with zipfile.ZipFile(archive) as zipped:
                self.assertIsNone(zipped.testzip())
                self.assertIn("SUMMARY.json", zipped.namelist())
                self.assertNotIn("frames/orb_t320.png", zipped.namelist())

    def test_round06_missing_production_frames_are_not_run(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            with contextlib.redirect_stdout(io.StringIO()):
                result = create(root, "round06")
            summary = json.loads((root / "reviewable/SUMMARY.json").read_text())
            self.assertEqual("INCOMPLETE_OR_NOT_RUN", summary["runtimeCaptureStatus"])
            self.assertEqual("NOT_RUN", summary["exportStatus"])
            self.assertEqual(6, len(summary["frames"]))
            self.assertTrue(all(not present for present in summary["frames"].values()))
            with zipfile.ZipFile(result["archive"]) as zipped:
                self.assertIsNone(zipped.testzip())
                self.assertNotIn("frames/KF01.png", zipped.namelist())


if __name__ == "__main__":
    unittest.main()
