import importlib.util
import json
from pathlib import Path
import tempfile
import unittest


ROOT = Path(__file__).resolve().parents[3]
MODULE_PATH = ROOT / "tools/tab3_transition/generate_r1_3_reports.py"
SPEC = importlib.util.spec_from_file_location("r1_3_report_generator", MODULE_PATH)
REPORTS = importlib.util.module_from_spec(SPEC)
assert SPEC is not None and SPEC.loader is not None
SPEC.loader.exec_module(REPORTS)


class PrelaunchSessionReceiptTests(unittest.TestCase):
    def test_avd_setup_failure_keeps_attempt_identity_and_stage(self):
        with tempfile.TemporaryDirectory(dir=ROOT) as temporary:
            directory = Path(temporary)
            (directory / "emulator_process_status.json").write_text(json.dumps({
                "sessionId": "candidate-123-1",
                "avdName": "api36-pixel2-candidate",
                "processAlive": False,
                "failureStage": "AVD_CONFIGURE",
                "lastSuccessfulStage": "AVD_MANAGER_CREATE",
                "classification": "EMULATOR_CONFIGURATION_FAILURE",
                "expectedConfigPath": "/tmp/android-user/avd/candidate.avd/config.ini",
            }))
            (directory / "avdmanager_create.json").write_text("{}\n")

            result = REPORTS.session_summary(directory)

        self.assertEqual("candidate-123-1", result["sessionId"])
        self.assertEqual("api36-pixel2-candidate", result["avdName"])
        self.assertEqual("AVD_CONFIGURE", result["failureStage"])
        self.assertEqual("AVD_MANAGER_CREATE", result["lastSuccessfulStage"])
        self.assertEqual("EMULATOR_CONFIGURATION_FAILURE", result["classification"])
        self.assertFalse(result["qemuLaunched"])
        self.assertIsNone(result["qemuStoppedAfterSession"])


if __name__ == "__main__":
    unittest.main()
