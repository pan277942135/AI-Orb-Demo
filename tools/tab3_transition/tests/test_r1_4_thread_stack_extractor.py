import importlib.util
from pathlib import Path
import tempfile
import unittest


ROOT = Path(__file__).resolve().parents[3]
MODULE_PATH = ROOT / "tools/tab3_transition/extract_r1_4_thread_stacks.py"
SPEC = importlib.util.spec_from_file_location("r1_4_thread_stack_extractor", MODULE_PATH)
EXTRACTOR = importlib.util.module_from_spec(SPEC)
assert SPEC is not None and SPEC.loader is not None
SPEC.loader.exec_module(EXTRACTOR)


class ThreadStackParsingTests(unittest.TestCase):
    def test_extracts_separate_main_and_gl_thread_blocks_with_pid(self):
        with tempfile.TemporaryDirectory() as temporary:
            log = Path(temporary) / "logcat.txt"
            log.write_text(
                "12-03 10:22:18.412  1420  1420 I art: DALVIK THREADS (2):\n"
                '12-03 10:22:18.412  1420  1420 I art: "main" prio=5 tid=1 Native\n'
                "12-03 10:22:18.413  1420  1420 I art:   at com.example.Main.run(Main.java:2)\n"
                '12-03 10:22:18.414  1420  1420 I art: "GLThread 17" prio=5 tid=9 Native\n'
                "12-03 10:22:18.415  1420  1420 I art:   at android.opengl.GLSurfaceView$GLThread.guardedRun()\n",
                encoding="utf-8",
            )

            blocks = EXTRACTOR.parse_thread_blocks(log)

        self.assertEqual(["main", "GLThread 17"], [block["name"] for block in blocks])
        self.assertEqual([1420, 1420], [block["pid"] for block in blocks])
        self.assertIn("GLSurfaceView$GLThread", blocks[1]["text"])

    def test_extracts_main_gl_and_instrumentation_from_thread_state_logcat(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            runtime = root / "runtime_logs"
            runtime.mkdir()
            (runtime / "logcat_all.txt").write_text(
                '12-03 03:06:35.305 2731 3088 I R1_4_DIAGNOSTIC: {"pid":2731,"stage":"A25_ACTIVITY_ON_PAUSE"}\n'
                "12-03 03:06:35.305 2731 3088 E THREAD_STATE:   Thread[GLThread 45,5,main]\n"
                "12-03 03:06:35.305 2731 3088 E THREAD_STATE:     android.opengl.GLES20.glGetIntegerv(Native Method)\n"
                "12-03 03:06:35.305 2731 3088 E THREAD_STATE:   Thread[main,5,main]\n"
                "12-03 03:06:35.305 2731 3088 E THREAD_STATE:     android.opengl.GLSurfaceView$GLThread.onPause(GLSurfaceView.java:1733)\n"
                "12-03 03:06:35.305 2731 3088 E THREAD_STATE:   Thread[Instr: androidx.test.runner.AndroidJUnitRunner,5,main]\n"
                "12-03 03:06:35.305 2731 3088 E THREAD_STATE:     androidx.test.runner.MonitoringInstrumentation.dumpThreadStateToOutputs(MonitoringInstrumentation.java:730)\n",
                encoding="utf-8",
            )

            summary = EXTRACTOR.extract(root)

            self.assertEqual(1, summary["glThreadBlocks"])
            self.assertEqual(1, summary["appMainThreadBlocks"])
            self.assertEqual(1, summary["instrumentationThreadBlocks"])
            self.assertIn("glGetIntegerv", (root / "anr_diagnostics/gl_thread.txt").read_text())
            self.assertIn("onPause", (root / "anr_diagnostics/app_main_thread.txt").read_text())


if __name__ == "__main__":
    unittest.main()
