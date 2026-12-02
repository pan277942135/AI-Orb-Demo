import importlib.util
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch


ROOT = Path(__file__).resolve().parents[3]
MODULE_PATH = ROOT / "tools/tab3_transition/api36_emulator_session.py"
SPEC = importlib.util.spec_from_file_location("api36_emulator_session", MODULE_PATH)
SESSION = importlib.util.module_from_spec(SPEC)
assert SPEC.loader is not None
SPEC.loader.exec_module(SESSION)


class QemuEvidenceTests(unittest.TestCase):
    def test_exit_code_is_read_from_the_matched_pid_trace(self):
        with tempfile.TemporaryDirectory() as directory:
            prefix = Path(directory) / "emulator_strace.log"
            Path(f"{prefix}.321").write_text("exit_group(7) = ?\n+++ exited with 7 +++\n")
            self.assertEqual(SESSION.qemu_exit_from_trace(prefix, 321), (7, None))

    def test_signal_is_read_as_a_negative_qemu_wait_status(self):
        with tempfile.TemporaryDirectory() as directory:
            prefix = Path(directory) / "emulator_strace.log"
            Path(f"{prefix}.654").write_text("+++ killed by SIGSEGV (core dumped) +++\n")
            self.assertEqual(SESSION.qemu_exit_from_trace(prefix, 654), (-11, "SIGSEGV"))

    def test_missing_trace_is_unresolved_and_does_not_claim_launcher_status(self):
        with tempfile.TemporaryDirectory() as directory:
            prefix = Path(directory) / "emulator_strace.log"
            self.assertIsNone(SESSION.qemu_exit_from_trace(prefix, 999))
            self.assertIsNone(SESSION.qemu_exit_from_trace(prefix, None))

    def test_qemu_identity_requires_both_exact_port_and_avd_name(self):
        rows = [
            {"pid": 1, "commandLine": ["/sdk/qemu-system-x86_64", "-port", "5554", "-avd", "candidate"]},
            {"pid": 2, "commandLine": ["/sdk/qemu-system-x86_64", "-port", "5556", "-avd", "candidate"]},
            {"pid": 3, "commandLine": ["/sdk/qemu-system-x86_64", "-port", "5554", "-avd", "baseline"]},
            {"pid": 4, "commandLine": ["/sdk/qemu-system-x86_64", "-port", "5554"]},
        ]
        with patch.object(SESSION, "proc_table", return_value=rows):
            self.assertEqual(SESSION.qemu_processes(5554, "candidate"), [rows[0]])


if __name__ == "__main__":
    unittest.main()
