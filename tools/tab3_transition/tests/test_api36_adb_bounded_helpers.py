import os
from pathlib import Path
import re
import subprocess
import tempfile
import unittest


ROOT = Path(__file__).resolve().parents[3]
SCRIPTS = (
    ROOT / "tools/tab3_transition/run_api36_baseline_gates.sh",
    ROOT / "tools/tab3_transition/run_api36_candidate_session.sh",
)


class BoundedAdbHelperTests(unittest.TestCase):
    def test_helpers_forward_subcommand_and_apply_timeout(self):
        for script in SCRIPTS:
            with self.subTest(script=script.name), tempfile.TemporaryDirectory() as directory:
                temp = Path(directory)
                fake_timeout = temp / "timeout"
                fake_timeout.write_text(
                    "#!/usr/bin/env bash\n"
                    "printf '%s\\n' \"$@\" > \"$TIMEOUT_ARGS\"\n"
                    "shift 3\n"
                    "exec \"$@\"\n",
                    encoding="utf-8",
                )
                fake_adb = temp / "adb"
                fake_adb.write_text(
                    "#!/usr/bin/env bash\n"
                    "printf '%s\\n' \"$@\" > \"$ADB_ARGS\"\n",
                    encoding="utf-8",
                )
                fake_timeout.chmod(0o755)
                fake_adb.chmod(0o755)

                source = script.read_text(encoding="utf-8")
                match = re.search(r"(?ms)^adb_bounded\(\) \{.*?^\}", source)
                self.assertIsNotNone(match)
                env = os.environ.copy()
                env.update({
                    "PATH": f"{temp}:{env['PATH']}",
                    "TIMEOUT_ARGS": str(temp / "timeout-args.txt"),
                    "ADB_ARGS": str(temp / "adb-args.txt"),
                })
                command = (
                    match.group(0)
                    + "\nserial=emulator-5554\nadb=adb\n"
                    + "adb_bounded shell 8 getprop ro.build.version.sdk\n"
                )
                subprocess.run(["bash", "-c", command], env=env, check=True)

                self.assertEqual(
                    (temp / "timeout-args.txt").read_text(encoding="utf-8").splitlines(),
                    ["--signal=TERM", "--kill-after=2s" if "baseline" in script.name else "--kill-after=3s", "8s", "adb", "-s", "emulator-5554", "shell", "getprop", "ro.build.version.sdk"],
                )
                self.assertEqual(
                    (temp / "adb-args.txt").read_text(encoding="utf-8").splitlines(),
                    ["-s", "emulator-5554", "shell", "getprop", "ro.build.version.sdk"],
                )


if __name__ == "__main__":
    unittest.main()
