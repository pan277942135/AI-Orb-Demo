import importlib.util
from pathlib import Path
import tempfile
import unittest


ROOT = Path(__file__).resolve().parents[3]
MODULE_PATH = ROOT / "tools/tab3_transition/finalize_r1_4_evidence.py"
SPEC = importlib.util.spec_from_file_location("r1_4_evidence_finalizer", MODULE_PATH)
FINALIZER = importlib.util.module_from_spec(SPEC)
assert SPEC is not None and SPEC.loader is not None
SPEC.loader.exec_module(FINALIZER)


class EvidenceZipTests(unittest.TestCase):
    def test_created_zip_passes_member_integrity_and_excludes_itself(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            (root / "evidence").mkdir()
            (root / "evidence/report.json").write_text('{"status":"PASS"}\n', encoding="utf-8")
            destination = root / "evidence/FINAL_EVIDENCE.zip"

            passed, members, bad_member = FINALIZER.create_zip(root, destination)

            self.assertTrue(passed)
            self.assertEqual(1, members)
            self.assertIsNone(bad_member)
            with FINALIZER.zipfile.ZipFile(destination) as archive:
                self.assertEqual(["evidence/report.json"], archive.namelist())


if __name__ == "__main__":
    unittest.main()
