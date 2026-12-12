import contextlib
import hashlib
import io
import json
import os
import sys
import tempfile
import unittest
import zipfile
from pathlib import Path
from unittest.mock import patch

from tools.tab3_transition.summarize_round06_runtime import build_report, create_bundle, main as runtime_main
from tools.tab3_transition.create_round06_visual_evidence import (
    _valid_present_receipt,
    build_presented_frame_states,
    create as create_visual_bundle,
)


SHA = "a" * 40


def stage_rows(statuses):
    return [
        {"stageId": stage, "status": status, "sourceSha": SHA, "details": {}}
        for stage, status in statuses.items()
    ]


class Round06RuntimeDiagnosticsTests(unittest.TestCase):
    def test_late_or_uncorrelated_screenshot_is_not_a_valid_keyframe(self):
        row = {
            "presentationCorrelationStatus": "PRESENT_RECEIPT_DURING_SCREENSHOT_CALL",
            "frameId": 8,
            "presentedTimestampNs": 320_000_000,
            "presentedElapsedMs": 320.0,
            "presentationTargetDeltaMs": 0.0,
        }
        self.assertTrue(_valid_present_receipt(row, 320.0))
        self.assertFalse(_valid_present_receipt({**row, "presentationCorrelationStatus": "NO_PRESENT_RECEIPT"}, 320.0))
        self.assertFalse(_valid_present_receipt({**row, "presentationTargetDeltaMs": 81.0}, 320.0))
        self.assertFalse(_valid_present_receipt({**row, "presentedElapsedMs": 500.0}, 320.0))

    def test_runtime_pass_is_separate_from_blocked_visual_and_not_run_saf(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            (root / "api36/round06").mkdir(parents=True)
            (root / "visual/round06").mkdir(parents=True)
            (root / "host_stage_receipts.json").write_text(json.dumps({
                "stages": stage_rows({"S01": "PASS", "S02": "PASS"}),
            }))
            (root / "round06_stage_receipts.json").write_text(json.dumps({
                "stages": stage_rows({f"S{n:02d}": "PASS" for n in range(3, 11)}),
            }))
            (root / "api36/round06/session_result.json").write_text(json.dumps({
                "pass": True, "instrumentationExitCode": 0, "sourceSha": SHA,
            }))
            report = build_report(root, SHA)
            self.assertEqual("PASS", report["gates"]["G_RUNTIME"]["status"])
            self.assertEqual("NOT_RUN", report["gates"]["G_STATIC"]["status"])
            self.assertEqual("BLOCKED", report["gates"]["G_VISUAL"]["status"])
            self.assertEqual("NOT_RUN", report["gates"]["G_SAF"]["status"])
            self.assertEqual("BLOCKED", report["gates"]["G_EVIDENCE"]["status"])
            self.assertEqual("S10", report["lastSuccessfulStage"])

    def test_first_failed_stage_and_junit_location_are_exposed(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            junit = root / "api36/round06/instrumentation/instrumentation.xml"
            junit.parent.mkdir(parents=True)
            junit.write_text(
                '<testsuite><testcase classname="Round06" name="click">'
                '<failure message="READY_BUNDLE_IDENTITY_MISMATCH">at Test.kt:123</failure>'
                '</testcase></testsuite>'
            )
            (root / "host_stage_receipts.json").write_text(json.dumps({
                "stages": stage_rows({"S01": "PASS", "S02": "PASS"}),
            }))
            (root / "round06_stage_receipts.json").write_text(json.dumps({
                "stages": stage_rows({"S03": "PASS", "S04": "PASS", "S05": "PASS", "S06": "FAIL"}),
            }))
            (root / "api36/round06/session_result.json").write_text(json.dumps({
                "pass": False, "instrumentationExitCode": 1,
            }))
            report = build_report(root, SHA)
            self.assertEqual("FAIL", report["runtimeStatus"])
            self.assertEqual("S06", report["firstFailedStage"])
            self.assertEqual("S05", report["lastSuccessfulStage"])
            self.assertEqual("READY_BUNDLE_IDENTITY_MISMATCH", report["firstInstrumentationFailure"]["message"])

    def test_compact_bundle_crc_and_hash_are_readable(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            with contextlib.redirect_stdout(io.StringIO()):
                result = create_bundle(root, SHA)
            archive = Path(result["archive"])
            self.assertEqual(hashlib.sha256(archive.read_bytes()).hexdigest(), result["sha256"])
            with zipfile.ZipFile(archive) as zipped:
                self.assertIsNone(zipped.testzip())
                names = set(zipped.namelist())
                self.assertIn("round06/ROUND06_RUNTIME_DIAGNOSTICS.json", names)
                self.assertIn("round06/FAILURE_EXCERPT.txt", names)
            report = json.loads((root / "round06/ROUND06_RUNTIME_DIAGNOSTICS.json").read_text())
            self.assertEqual("ROUND05_HISTORICAL_ROOT_CAUSE_UNRESOLVED", report["historicalRound05Failure"])

    def test_summary_cli_writes_job_summary_after_packaging(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            summary = root / "step-summary.md"
            argv = ["summarize_round06_runtime.py", "--evidence", str(root), "--source-sha", SHA]
            with patch.object(sys, "argv", argv), patch.dict(os.environ, {"GITHUB_STEP_SUMMARY": str(summary)}):
                with contextlib.redirect_stdout(io.StringIO()):
                    self.assertEqual(0, runtime_main())
            text = summary.read_text(encoding="utf-8")
            self.assertIn("## Round06 runtime diagnostic", text)
            self.assertIn("| S03 | NOT_RUN |", text)

    def test_missing_production_frames_stay_blocked_and_visual_zip_is_valid(self):
        repo = Path(__file__).resolve().parents[3]
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            with contextlib.redirect_stdout(io.StringIO()):
                result = create_visual_bundle(root, SHA, repo)
            archive = Path(result["archive"])
            self.assertEqual(hashlib.sha256(archive.read_bytes()).hexdigest(), result["sha256"])
            self.assertEqual(0, result["capturedFrameCount"])
            self.assertEqual("GPU_VISUAL_NOT_RUN", result["comparisonStatus"])
            with zipfile.ZipFile(archive) as zipped:
                self.assertIsNone(zipped.testzip())
                names = set(zipped.namelist())
                self.assertIn("reference/Water World：鲫鱼凝字六帧分镜.png", names)
                self.assertNotIn("round06/KF01.png", names)
                self.assertIn("round06/production_presented_frame_states.json", names)
            states = json.loads((root / "round06/production_presented_frame_states.json").read_text())
            self.assertEqual("NOT_ASSESSED_REQUIRES_IMAGE_REVIEW", states["visualPoseAndCropAssessment"])

    def test_presented_frame_join_keeps_real_capture_and_missing_crop_review_explicit(self):
        rows = [{
            "keyframe": "KF01", "captured": True, "path": "KF01.png", "sha256": "frame-hash",
            "targetElapsedMs": 0, "actualElapsedMs": 29.5, "presentedElapsedMs": 16.7,
            "frameId": 21, "presentedTimestampNs": 100, "captureTimestampNs": 120,
        }]
        runtime = {
            "transitionId": "attempt-1",
            "frames": [{
                "elapsedMs": 16.7, "liquidShellProgress": 0.25, "liquidShellOpacity": 0.9,
                "fourFishReleaseEnabled": False, "glyphSkeletonProgress": 0.0,
                "sourceDissolveProgress": {"WW_FISH_01": 0.0},
            }],
        }
        snapshot = {
            "snapshotFingerprint": "scene-hash", "presentedFrameId": 19,
            "fishMotionStates": [{"fishId": f"WW_FISH_0{i}", "pivotPx": [i, i]} for i in range(1, 5)],
        }
        diagnostics = {"events": [{
            "event": "VISUAL_EXECUTION_OVERLAY_DRAW", "elapsedMs": 16.7,
            "overlayDrawOrder": ["DEFORMING_ORB_SHELL", "VOLUMETRIC_WATER_FLOWS"],
            "crystalMaterialActive": False,
        }]}
        result = build_presented_frame_states(rows, runtime, snapshot, diagnostics)
        state = result["states"][0]
        self.assertEqual("CAPTURED_REAL_SCREENSHOT", state["capture"]["status"])
        self.assertEqual(4, state["fish"]["fishMotionStateCount"])
        self.assertEqual("NOT_VISUALLY_ASSESSED_FROM_SCREENSHOT", state["fish"]["cropAssessment"])
        fish_one = state["fish"]["fishMotionStates"][0]
        self.assertEqual("WW_FISH_01", fish_one["fishId"])
        self.assertEqual("WW_FISH_01", fish_one["sourceObjectIdForDissolve"])
        self.assertEqual("SOURCE_PRESERVED", fish_one["rendererVisibilityState"])
        self.assertEqual("NOT_ASSESSED_FROM_PIXELS", fish_one["pixelCropAssessment"])
        self.assertEqual(0.25, state["rendererState"]["liquidShellProgress"])
        self.assertFalse(state["rendererState"]["actualRenderedPixelsReviewed"])


if __name__ == "__main__":
    unittest.main()
