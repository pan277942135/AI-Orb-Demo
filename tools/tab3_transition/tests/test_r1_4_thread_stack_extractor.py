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


if __name__ == "__main__":
    unittest.main()
