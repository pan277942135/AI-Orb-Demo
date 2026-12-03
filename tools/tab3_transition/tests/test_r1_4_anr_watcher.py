import importlib.util
from pathlib import Path
import unittest


ROOT = Path(__file__).resolve().parents[3]
MODULE_PATH = ROOT / "tools/tab3_transition/r1_4_anr_watcher.py"
SPEC = importlib.util.spec_from_file_location("r1_4_anr_watcher", MODULE_PATH)
WATCHER = importlib.util.module_from_spec(SPEC)
assert SPEC is not None and SPEC.loader is not None
SPEC.loader.exec_module(WATCHER)


class AnrWatcherParsingTests(unittest.TestCase):
    def test_parse_structured_diagnostic_record_from_threadtime_logcat(self):
        line = (
            '12-03 10:22:18.412  1420  1420 I R1_4_DIAGNOSTIC: '
            '{"eventId":7,"stage":"A26_GLSURFACEVIEW_ON_PAUSE","phase":"BEGIN"}'
        )
        self.assertEqual(
            {"eventId": 7, "stage": "A26_GLSURFACEVIEW_ON_PAUSE", "phase": "BEGIN"},
            WATCHER.parse_diagnostic_record(line),
        )

    def test_pause_markers_are_recognized_for_immediate_thread_capture(self):
        line = (
            '12-03 10:22:18.412  1420  1420 I R1_4_DIAGNOSTIC: '
            '{"eventId":8,"stage":"ON_PAUSE_BEGIN","phase":"EVENT"}'
        )
        self.assertEqual(
            {"kind": "ACTIVITY_PAUSE_MARKER", "stage": "ON_PAUSE_BEGIN"},
            WATCHER.classify_watch_event(line, "com.aistudio.aiorbdemo.vxkrmq"),
        )

    def test_input_dispatcher_anr_must_name_the_target_package(self):
        foreign = "InputDispatcher: Application org.example.other is not responding (ANR)"
        target = "InputDispatcher: Application com.aistudio.aiorbdemo.vxkrmq is not responding (ANR)"
        self.assertIsNone(WATCHER.classify_watch_event(foreign, "com.aistudio.aiorbdemo.vxkrmq"))
        self.assertEqual(
            "INPUT_DISPATCHER_ANR",
            WATCHER.classify_watch_event(target, "com.aistudio.aiorbdemo.vxkrmq")["kind"],
        )

    def test_activity_manager_anr_and_native_crash_are_recognized(self):
        anr = "ActivityManager: ANR in com.aistudio.aiorbdemo.vxkrmq"
        crash = "Fatal signal 11 (SIGSEGV) in tid 1452 (GLThread 17)"
        self.assertEqual(
            "ACTIVITY_MANAGER_ANR",
            WATCHER.classify_watch_event(anr, "com.aistudio.aiorbdemo.vxkrmq")["kind"],
        )
        self.assertEqual(
            "NATIVE_CRASH_SIGNAL",
            WATCHER.classify_watch_event(crash, "com.aistudio.aiorbdemo.vxkrmq")["kind"],
        )
        self.assertIsNone(
            WATCHER.classify_watch_event(
                "tombstoned: registered intercept for pid 123",
                "com.aistudio.aiorbdemo.vxkrmq",
            )
        )
        self.assertIsNone(
            WATCHER.classify_watch_event(
                "crash_dump64: obtaining output fd from tombstoned",
                "com.aistudio.aiorbdemo.vxkrmq",
            )
        )

    def test_first_gl_surface_pause_stage_has_250ms_stack_capture_gate(self):
        self.assertEqual(250, WATCHER.LONG_STAGE_TIMEOUTS_MS["A26_GLSURFACEVIEW_ON_PAUSE"])


if __name__ == "__main__":
    unittest.main()
