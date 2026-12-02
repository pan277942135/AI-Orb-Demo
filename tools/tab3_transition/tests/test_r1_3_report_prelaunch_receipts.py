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


class E5SessionAndRuntimeConclusionTests(unittest.TestCase):
    def test_e5_session_count_includes_candidate_attempt_without_unbound_state(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            baseline = root / "baseline"
            candidate = root / "candidate"
            candidate.mkdir()
            (candidate / "emulator_command.json").write_text("{}\n")

            attempted = REPORTS.candidate_session_attempted(candidate)
            count = REPORTS.diagnostic_session_count(
                "E5_SWANGLE_CANDIDATE", {"infrastructureSessionCount": 2}, attempted,
                baseline, candidate,
            )

        self.assertTrue(attempted)
        self.assertEqual(3, count)

    def test_instrumentation_app_anr_is_not_reported_as_infrastructure_block(self):
        conclusion = REPORTS.derive_final_conclusion(
            baseline_passed=False,
            six_rounds_passed=False,
            gpu_evidence_passed=False,
            candidate_mask_diagnostics_passed=False,
            apk_ready=True,
            candidate_smoke_passed=False,
            candidate_infra_blocked=False,
            candidate_attempted=True,
            candidate_instrumentation_started=True,
        )

        self.assertEqual("APP_DEFECT_NOT_CLOSED", conclusion)

    def test_missing_candidate_instrumentation_remains_infrastructure_blocked(self):
        conclusion = REPORTS.derive_final_conclusion(
            baseline_passed=False,
            six_rounds_passed=False,
            gpu_evidence_passed=False,
            candidate_mask_diagnostics_passed=False,
            apk_ready=True,
            candidate_smoke_passed=False,
            candidate_infra_blocked=False,
            candidate_attempted=True,
            candidate_instrumentation_started=False,
        )

        self.assertEqual("INFRA_BLOCKED", conclusion)

    def test_anr_long_message_is_preserved_in_report_detail(self):
        detail = REPORTS.instrumentation_failure_detail(
            "INSTRUMENTATION_RESULT: longMsg=Input dispatching timed out on preview activity\n",
            "INSTRUMENTATION_INCOMPLETE",
        )

        self.assertEqual("Android app ANR: Input dispatching timed out on preview activity", detail)


if __name__ == "__main__":
    unittest.main()
