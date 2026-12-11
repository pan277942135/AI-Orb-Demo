import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from run_p01_cold_start_acceptance import (  # noqa: E402
    elapsed_realtime_ns_from_proc_uptime,
    parse_p01_log_rows,
    water_world_tab_center,
)


class P01ColdStartHelpersTest(unittest.TestCase):
    def test_proc_uptime_converts_to_elapsed_realtime_nanoseconds(self):
        self.assertEqual(123_450_000_000, elapsed_realtime_ns_from_proc_uptime("123.45 10.00\n"))

    def test_uiautomator_tab_bounds_are_centered(self):
        xml = (
            '<hierarchy><node text="水下世界" bounds="[8,12][108,52]" '
            'class="android.widget.Button"/></hierarchy>'
        )
        self.assertEqual((58, 32), water_world_tab_center(xml))

    def test_uiautomator_accepts_content_description(self):
        xml = '<hierarchy><node content-desc="水下世界" bounds="[1,2][11,22]"/></hierarchy>'
        self.assertEqual((6, 12), water_world_tab_center(xml))

    def test_p01_log_parser_ignores_non_json_and_keeps_stage_events(self):
        rows = parse_p01_log_rows(
            'not-json\n{"runId":"p01","event":"SCENE_READY","timestampElapsedRealtimeNs":3}\n'
        )
        self.assertEqual(1, len(rows))
        self.assertEqual("SCENE_READY", rows[0]["event"])

    def test_uiautomator_missing_tab_is_rejected(self):
        with self.assertRaisesRegex(ValueError, "WATER_WORLD_TAB_NOT_VISIBLE"):
            water_world_tab_center('<hierarchy><node text="Elsewhere"/></hierarchy>')


if __name__ == "__main__":
    unittest.main()
