from __future__ import annotations

import importlib.util
from pathlib import Path
import sys
import unittest


MODULE_PATH = Path(__file__).parents[1] / "run_android_instrumentation_method.py"
SPEC = importlib.util.spec_from_file_location("api36_instrumentation_runner", MODULE_PATH)
assert SPEC is not None and SPEC.loader is not None
RUNNER = importlib.util.module_from_spec(SPEC)
sys.modules[SPEC.name] = RUNNER
SPEC.loader.exec_module(RUNNER)


def successful_output(method: str = "sampleTest") -> str:
    return (
        "INSTRUMENTATION_STATUS: class=com.example.SampleTest\n"
        f"INSTRUMENTATION_STATUS: test={method}\n"
        "INSTRUMENTATION_STATUS_CODE: 1\n"
        "INSTRUMENTATION_STATUS_CODE: 0\n"
        "INSTRUMENTATION_RESULT: stream=\nOK (1 test)\n"
        "INSTRUMENTATION_CODE: -1\n"
    )


class InstrumentationTerminalGateTests(unittest.TestCase):
    def evaluate(self, output: str, *, exit_code: int = 0, expected: int = 1, alive: bool | None = True, preflight: bool = True):
        return RUNNER.evaluate_result(
            selector="com.example.SampleTest#sampleTest",
            expected_tests=expected,
            process_exit=exit_code,
            output=output,
            emulator_alive=alive,
            preflight_ok=preflight,
        )

    def test_requires_test_status_and_instrumentation_terminal_result(self):
        result = self.evaluate(successful_output())
        self.assertTrue(result["passed"])
        self.assertEqual("NONE", result["failureClassification"])

        missing_instrumentation_result = self.evaluate(successful_output().replace("INSTRUMENTATION_CODE: -1\n", ""))
        self.assertFalse(missing_instrumentation_result["passed"])
        self.assertEqual("INSTRUMENTATION_INCOMPLETE", missing_instrumentation_result["failureClassification"])

    def test_start_without_terminal_case_is_incomplete(self):
        output = (
            "INSTRUMENTATION_STATUS: class=com.example.SampleTest\n"
            "INSTRUMENTATION_STATUS: test=sampleTest\n"
            "INSTRUMENTATION_STATUS_CODE: 1\n"
        )
        result = self.evaluate(output)
        self.assertFalse(result["passed"])
        self.assertEqual("INSTRUMENTATION_INCOMPLETE", result["failureClassification"])
        self.assertEqual("INSTRUMENTATION_INCOMPLETE", result["failureClassification"])
        self.assertEqual(1, result["incompleteTests"])

    def test_partial_suite_does_not_hide_a_second_started_test(self):
        output = (
            "INSTRUMENTATION_STATUS: class=com.example.SampleTest\n"
            "INSTRUMENTATION_STATUS: test=first\n"
            "INSTRUMENTATION_STATUS_CODE: 1\n"
            "INSTRUMENTATION_STATUS_CODE: 0\n"
            "INSTRUMENTATION_STATUS: class=com.example.SampleTest\n"
            "INSTRUMENTATION_STATUS: test=second\n"
            "INSTRUMENTATION_STATUS_CODE: 1\n"
            "INSTRUMENTATION_CODE: -1\n"
        )
        result = self.evaluate(output, expected=2)
        self.assertFalse(result["passed"])
        self.assertEqual("INSTRUMENTATION_INCOMPLETE", result["failureClassification"])
        self.assertEqual(1, result["incompleteTests"])

    def test_skipped_test_is_not_a_pass(self):
        output = (
            "INSTRUMENTATION_STATUS: class=com.example.SampleTest\n"
            "INSTRUMENTATION_STATUS: test=sampleTest\n"
            "INSTRUMENTATION_STATUS_CODE: 1\n"
            "INSTRUMENTATION_STATUS_CODE: -3\n"
            "INSTRUMENTATION_CODE: -1\n"
        )
        result = self.evaluate(output)
        self.assertFalse(result["passed"])

    def test_zero_adb_exit_without_test_or_terminal_result_is_not_a_pass(self):
        result = self.evaluate("", exit_code=0)
        self.assertFalse(result["passed"])
        self.assertEqual("INSTRUMENTATION_INCOMPLETE", result["failureClassification"])

    def test_timeout_is_not_misclassified_as_adb_transport_failure(self):
        output = successful_output().split("INSTRUMENTATION_CODE:")[0] + "INSTRUMENTATION_TIMEOUT after 10s\n"
        result = self.evaluate(output, exit_code=124)
        self.assertFalse(result["passed"])
        self.assertEqual("INSTRUMENTATION_TIMEOUT", result["failureClassification"])

    def test_qemu_exit_is_distinguished_from_adb_transport_loss(self):
        result = self.evaluate("ADB_DEVICE_OFFLINE serial=emulator-5554 state='offline'\n", exit_code=1, alive=False, preflight=False)
        self.assertEqual("EMULATOR_PROCESS_EXIT", result["failureClassification"])

        transport = self.evaluate("ADB_DEVICE_OFFLINE serial=emulator-5554 state='offline'\n", exit_code=1, alive=True, preflight=False)
        self.assertEqual("ADB_TRANSPORT_FAILURE", transport["failureClassification"])

    def test_selector_mismatch_is_rejected(self):
        result = self.evaluate(successful_output("otherTest"))
        self.assertFalse(result["passed"])
        self.assertEqual("INSTRUMENTATION_INCOMPLETE", result["failureClassification"])

    def test_fully_qualified_selector_rejects_same_simple_class_from_another_package(self):
        output = successful_output().replace("com.example.SampleTest", "com.untrusted.SampleTest")
        result = self.evaluate(output)
        self.assertFalse(result["passed"])
        self.assertEqual("INSTRUMENTATION_INCOMPLETE", result["failureClassification"])

    def test_app_crash_anr_and_lmk_are_independent_classifications(self):
        for message, classification in (
            ("FATAL EXCEPTION: main", "APP_CRASH"),
            ("ANR in com.example", "APP_ANR"),
            ("lmkd: Kill 'com.example'", "APP_LMK"),
        ):
            with self.subTest(classification=classification):
                result = self.evaluate(message + "\n")
                self.assertEqual(classification, result["failureClassification"])

    def test_shader_gl_and_evidence_failures_are_independent(self):
        for message, classification in (
            ("S0032: shader compile failed", "SHADER_COMPILE_FAILURE"),
            ("EGL_BAD_CONTEXT GL_CONTEXT_LOST", "GL_RUNTIME_FAILURE"),
            ("GUEST_LOG_COLLECTION_FAILURE", "EVIDENCE_FAILURE"),
        ):
            with self.subTest(classification=classification):
                result = self.evaluate(message + "\n")
                self.assertEqual(classification, result["failureClassification"])


if __name__ == "__main__":
    unittest.main()
