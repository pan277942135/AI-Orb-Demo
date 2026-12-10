import json
import tempfile
import unittest
from pathlib import Path
import zipfile

from tools.tab3_transition.classify_candidate_rounds import classify
from tools.tab3_transition.create_candidate_diagnostic_bundle import build
from tools.tab3_transition.extract_screenrecord_keyframes import match_unique_frames, plan_timestamps


class ExtractorSamplingTests(unittest.TestCase):
    def test_contract_plan_has_97_distinct_samples_and_includes_endpoints(self):
        offsets = plan_timestamps(3200, 30)
        self.assertEqual(97, len(offsets))
        self.assertEqual(0, offsets[0])
        self.assertEqual(3200, offsets[-1])
        self.assertEqual(len(offsets), len(set(offsets)))

    def test_matching_uses_distinct_source_frames_and_leaves_missing_samples_missing(self):
        targets = [0.0, 33.0, 67.0, 100.0]
        source_pts = [0.0, 34.0, 68.0]
        matched = match_unique_frames(source_pts, targets, tolerance_ms=18.0)
        self.assertEqual(3, len(matched))
        self.assertEqual(3, len(set(matched.values())))
        self.assertEqual([0, 1, 2], sorted(matched))


class CandidateFailureClassifierTests(unittest.TestCase):
    def test_finds_first_non_passing_round_after_round_01(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            for index in range(1, 5):
                directory = root / f"round_{index:02d}"
                directory.mkdir()
                (directory / "round-metadata.json").write_text(json.dumps({"roundStatus": "PASS"}))
            failing = root / "round_05"
            failing.mkdir()
            (failing / "round-metadata.json").write_text(json.dumps({
                "roundStatus": "FAIL",
                "failureClassification": "APP_ANR",
                "failedStage": "APP_ANR_DURING_INSTRUMENTATION",
                "rootCause": "test timeout",
                "testsExecuted": 1,
                "testsPassed": 0,
                "testsFailed": 1,
                "sourceSha": "abc123",
                "apkSha256": "def456",
            }))
            result = classify(root, root / "candidate-session")
        self.assertEqual("round_05", result["failedRound"])
        self.assertEqual("APP_ANR", result["classification"])
        self.assertEqual("APP_ANR_DURING_INSTRUMENTATION", result["failedStage"])
        self.assertEqual("abc123", result["sourceSha"])

    def test_uses_session_receipt_when_no_round_metadata_is_present(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            session = root / "candidate-session"
            session.mkdir()
            (session / "emulator_exit_status.json").write_text(json.dumps({
                "classification": "EMULATOR_PROCESS_EXIT", "reason": "guest exited"
            }))
            result = classify(root / "rounds", session)
        self.assertEqual("EMULATOR_PROCESS_EXIT", result["classification"])
        self.assertIsNone(result["failedRound"])


class CandidateDiagnosticBundleTests(unittest.TestCase):
    def test_bundle_keeps_small_review_records_and_excludes_raw_mp4(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            evidence = root / "evidence"
            round_dir = evidence / "current" / "round_05"
            round_dir.mkdir(parents=True)
            (round_dir / "round-metadata.json").write_text(json.dumps({"roundStatus": "FAIL"}))
            (round_dir / "instrumentation.log").write_text("failure detail\n")
            (round_dir / "transition_capture_progress.json").write_text(json.dumps({"frames": 0}))
            (round_dir / "prewarm_runtime_manifest.json").write_text(json.dumps({"state": "READY"}))
            anr = round_dir / "crash_tombstones" / "lastanr.txt"
            anr.parent.mkdir(parents=True)
            anr.write_text("<no ANR has occurred since boot>\n")
            visual_dir = round_dir / "app_external_files" / "p0_01_orb_visual"
            visual_dir.mkdir(parents=True)
            (visual_dir / "orb_before_click.png").write_bytes(b"small diagnostic image")
            (visual_dir / "unlisted_private_dump.bin").write_bytes(b"must not be included")
            (round_dir / "screenrecord.mp4").write_bytes(b"raw recording should not be bundled")
            (evidence / "candidate-round-failure.json").write_text(json.dumps({
                "failedRound": "round_05", "classification": "APP_ANR"
            }))
            output = root / "diagnostics.zip"
            manifest = build(evidence, "0123456789abcdef", output)
            with zipfile.ZipFile(output) as archive:
                names = archive.namelist()
                self.assertIn("rounds/round_05/round-metadata.json", names)
                self.assertIn("rounds/round_05/instrumentation.log", names)
                self.assertIn("rounds/round_05/transition_capture_progress.json", names)
                self.assertIn("rounds/round_05/prewarm_runtime_manifest.json", names)
                self.assertIn("rounds/round_05/crash_tombstones/lastanr.txt", names)
                self.assertIn("rounds/round_05/visual/orb_before_click.png", names)
                self.assertFalse(any(name.endswith("unlisted_private_dump.bin") for name in names))
                self.assertFalse(any(name.endswith(".mp4") for name in names))
            self.assertLess(manifest["bytes"], 32 * 1024 * 1024)


if __name__ == "__main__":
    unittest.main()
