import argparse
from contextlib import nullcontext, redirect_stdout
import io
import os
from pathlib import Path
import re
import subprocess
import tempfile
import unittest
from unittest.mock import Mock, patch

import ci_avd as ci


class GroupChecks(unittest.TestCase):
    def test_matrix_runs_every_case_exactly_once_on_both_systems(self):
        workflow = (ci.runner.ROOT / ".github/workflows/build.yml").read_text()
        groups = re.search(r"^\s*group: \[([^\]]+)\]", workflow, re.M)[1].split(", ")
        self.assertCountEqual(groups, ci.GROUPS.keys())
        self.assertCountEqual([case for g in groups for case in ci.GROUPS[g]], ci.runner.EXPECT.keys())
        self.assertIn("api: [34, 35]", workflow)
        self.assertIn("fail-fast: false", workflow)
        self.assertNotIn("continue-on-error", workflow)
        self.assertIn('test "$COMPLETE" = true', workflow)

    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.env = {"GITHUB_OUTPUT": str(self.root / "out"), "GITHUB_STEP_SUMMARY": str(self.root / "summary")}
        self.args = argparse.Namespace(api=34, serial="emulator-5554", group="records",
                                      resume=None, reuse_preview=False)
        self.cases = ci.GROUPS[self.args.group]
        self.device = Mock(side_effect=lambda *a, **k: "34" if a[-1] == "ro.build.version.sdk" else "")
        self.run_case = Mock()

    def execute(self, connected=True, evidence=()):
        probe = Mock(side_effect=connected) if isinstance(connected, list) else Mock(return_value=connected)
        with patch.dict(os.environ, self.env), patch.object(ci.runner, "device", return_value=self.device), \
                patch.object(ci, "watch_crashes", return_value=nullcontext(evidence)), \
                patch.object(ci, "online", probe), redirect_stdout(io.StringIO()), \
                patch.object(ci.runner, "install_preview") as install, patch.object(ci.runner, "disconnect"), \
                patch.object(ci.runner, "run_case", self.run_case):
            result = ci.run(self.args)
            install.assert_called_once_with(self.device, ci.runner.PREVIEW_APK, ci.runner.TEST_APK, False)
        output = self.root / "out"
        return result, output.read_text() if output.exists() else "", (self.root / "summary").read_text()

    def test_successful_group_must_finish(self):
        code, outputs, summary = self.execute()
        self.assertEqual((code, outputs), (0, "complete=true\n"))
        self.assertEqual(summary.count("| PASS |"), len(self.cases))
        self.assertEqual([call.args[1] for call in self.run_case.call_args_list], list(self.cases))

    def test_failure_is_red_and_later_cases_still_run(self):
        problem = ValueError("未通过，缺少结果\njava.lang.AssertionError: private text\n"
                             "at com.local.tgphotosync.Example.test(Example.kt:12)")
        self.run_case.side_effect = [problem] + [None] * (len(self.cases) - 1)
        code, outputs, summary = self.execute()
        self.assertEqual((code, outputs), (1, ""))
        self.assertEqual(summary.count("| PASS |"), len(self.cases) - 1)
        self.assertIn("INSTRUMENTATION_FAILED", summary)
        self.assertIn("Example.kt:12", summary)
        self.assertNotIn("private text", summary)

    def test_emulator_loss_resumes_at_interrupted_case_only_once(self):
        self.run_case.side_effect = [None, RuntimeError("ADB am instrument exit=1，无输出")]
        code, outputs, summary = self.execute(connected=False)
        self.assertEqual((code, outputs), (0, "resume=" + self.cases[1] + "\n"))
        self.assertIn("AVD_LOST", summary)
        self.args.resume = self.cases[1]
        (self.root / "out").unlink()
        self.run_case.reset_mock()
        self.run_case.side_effect = subprocess.TimeoutExpired("adb", 300)
        code, outputs, summary = self.execute(connected=False)
        self.assertEqual((code, outputs), (1, ""))
        self.assertEqual(self.run_case.call_args.args[1], self.cases[1])
        self.assertEqual(summary.count("NOT_RUN"), len(self.cases) - 2)

    def test_spare_finishes_unexecuted_suffix(self):
        self.args.resume = self.cases[2]
        code, outputs, summary = self.execute()
        self.assertEqual((code, outputs), (0, "complete=true\n"))
        self.assertEqual(summary.count("| PASS |"), len(self.cases) - 2)
        self.assertNotIn(self.cases[0], summary)

    def test_crash_never_disappears_after_transport_loss(self):
        self.run_case.side_effect = RuntimeError("ADB am instrument exit=1")
        code, outputs, summary = self.execute(connected=False, evidence=["FATAL EXCEPTION"])
        self.assertEqual((code, outputs), (1, "resume=" + self.cases[1] + "\n"))
        self.assertIn("FATAL EXCEPTION", summary)
        self.assertIn("| FAIL |", summary)

    def test_earlier_failure_is_not_erased_by_replacement(self):
        self.run_case.side_effect = [ValueError("missing result"), RuntimeError("ADB am instrument exit=1")]
        code, outputs, _ = self.execute(connected=[True, False])
        self.assertEqual((code, outputs), (1, "resume=" + self.cases[1] + "\n"))

    def test_wrong_api_or_existing_install_is_rejected(self):
        for replies in (["35"], ["34", "package:com.local.tgphotosync.preview"]):
            self.device.side_effect = replies
            with patch.object(ci.runner, "device", return_value=self.device), \
                    patch.object(ci.runner, "verify_preview") as verify, self.assertRaises(ValueError):
                ci.run(self.args)
            verify.assert_not_called()

    def test_empty_adb_error_still_identifies_operation(self):
        completed = [subprocess.CompletedProcess([], 0, value, "") for value in ("ranchu", "34")]
        completed.append(subprocess.CompletedProcess([], 1, "", ""))
        with patch("subprocess.run", side_effect=completed):
            adb = ci.runner.device(self.args.serial)
            with self.assertRaisesRegex(RuntimeError, "ADB am instrument exit=1"):
                adb("shell", "am", "instrument", "-w", "synthetic")

    def test_log_filter_rejects_private_messages(self):
        raw = "FATAL EXCEPTION: main\njava.lang.IllegalStateException: private-name\n" \
              "at com.local.tgphotosync.Bad.read(Bad.kt:20)\ncontent://fixture/data"
        self.assertEqual(list(ci.signals(raw)), ["FATAL EXCEPTION", "Bad.kt:20", "java.lang.IllegalStateException"])
