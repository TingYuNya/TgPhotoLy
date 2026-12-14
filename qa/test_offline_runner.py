import unittest
from pathlib import Path
from unittest.mock import Mock, patch

from offline_avd import APP, EXPECT, device, foreground, main, verify, verify_preview


class RunnerContract(unittest.TestCase):
    case = "realtime-receipt-recovery"

    def transcript(self, keys, code="-1"):
        return "\n".join([*("INSTRUMENTATION_RESULT: " + key + "=PASS" for key in keys),
                          "INSTRUMENTATION_CODE: " + code])

    def test_real_success(self):
        verify(self.case, self.transcript(EXPECT[self.case]))

    def test_missing_receipt_assertion(self):
        with self.assertRaises(ValueError):
            verify(self.case, self.transcript(EXPECT[self.case][:-1]))

    def test_canceled_or_crashed(self):
        for suffix in ["INSTRUMENTATION_CODE: 0", "INSTRUMENTATION_FAILED: Process crashed",
                       "INSTRUMENTATION_RESULT: failure=error"]:
            with self.subTest(suffix=suffix), self.assertRaises(ValueError):
                verify(self.case, self.transcript(EXPECT[self.case]) + "\n" + suffix)

    def test_missing_and_unknown_case_exit_before_adb(self):
        for args in ([], ["--case", "missing-case"]):
            with self.subTest(args=args), patch("sys.argv", ["runner", "--serial", "emulator-5554", *args]), \
                    patch("sys.stderr"), patch("offline_avd.device") as adb, self.assertRaises(SystemExit) as err:
                main()
            self.assertEqual(err.exception.code, 2)
            adb.assert_not_called()

    def test_physical_device_rejected(self):
        with self.assertRaises(ValueError):
            device("physical-test-serial")

    def test_lock_screen_defaults_restored_even_on_failure(self):
        for initial, failing in [("true", True), ("true", False), ("false", True), ("false", False)]:
            state = initial
            writes = []

            def response(*args, **kwargs):
                nonlocal state
                if args[0] == "install" or args[1:3] == ("pm", "clear"):
                    return "Success"
                if args[1:3] == ("locksettings", "get-disabled"):
                    return state
                if args[1:3] == ("locksettings", "set-disabled"):
                    state = args[3]
                    writes.append(state)
                if args[1:3] == ("am", "instrument"):
                    self.assertEqual(state, "false")
                    if failing:
                        raise RuntimeError("synthetic interruption")
                    return self.transcript(EXPECT["gallery-locked"])
                return ""

            with self.subTest(initial=initial, failing=failing), patch("sys.argv", ["runner", "--serial", "emulator-5554",
                    "--case", "gallery-locked", "--apk", __file__, "--test-apk", __file__]), \
                    patch("offline_avd.device", return_value=response), patch("offline_avd.verify_preview"), \
                    patch("offline_avd.foreground"), patch("offline_avd.disconnect"), patch("builtins.print"):
                if failing:
                    with self.assertRaisesRegex(RuntimeError, "synthetic interruption"):
                        main()
                else:
                    main()
            self.assertEqual(state, initial)
            self.assertEqual(writes, ["false", "true"] if initial == "true" else [])

    def test_foreground_timeout_accepts_exact_resumed_activity(self):
        resumed = "  topResumedActivity=ActivityRecord{a1 u0 " + APP + "/com.local.tgphotosync.MainActivity t7}"
        adb = Mock(side_effect=["", "", "Status: timeout\nLaunchState: UNKNOWN (-1)", "234", resumed])
        foreground(adb)
        self.assertEqual(sum(c.args[1:3] == ("am", "start") for c in adb.call_args_list), 1)

    def test_foreground_timeout_retries_only_once_without_replacing_process(self):
        other = "  mResumedActivity: ActivityRecord{a1 u0 other/.MainActivity t7}"
        for retry, pid, state, success in [
                ("ok", "234", other, True), ("ok", "235", other, False),
                ("timeout", "234", other, False),
                ("timeout", "234", "  mResumedActivity: ActivityRecord{a1 u0 " + APP +
                 "/com.local.tgphotosync.MainActivity t7}", True)]:
            adb = Mock(side_effect=["", "", "Status: timeout", "234", other, "Status: " + retry, pid, state])
            with self.subTest(retry=retry, pid=pid, state=state):
                if success:
                    foreground(adb)
                else:
                    with self.assertRaises(ValueError):
                        foreground(adb)
                self.assertEqual(sum(c.args[1:3] == ("am", "start") for c in adb.call_args_list), 2)

    def test_foreground_crash_and_launch_errors_never_retried(self):
        for output in ["Error type 3", "Status: timeout\njava.lang.IllegalStateException: failed",
                       "Status: ok\nError: Activity class does not exist", "Status: crash"]:
            with self.subTest(output=output), self.assertRaises(ValueError):
                foreground(Mock(side_effect=["", "", output]))
        with self.assertRaises(ValueError):
            foreground(Mock(side_effect=["", "", "Status: timeout", ""]))

    def test_release_or_wrong_package_rejected_before_install(self):
        for manifest in ["package: name='com.local.tgphotosync'\napplication-debuggable",
                         "package: name='" + APP + "'"]:
            with self.subTest(manifest=manifest), patch("offline_avd.build_tool", return_value="aapt"), \
                    patch("subprocess.check_output", return_value=manifest), self.assertRaises(ValueError):
                verify_preview(Path("fixture.apk"), APP)

    def test_notice_and_timeout_permissions_precede_foreground_and_test(self):
        for case, permission_action in [("notice-denied", "revoke"), ("budget-timeout", "grant")]:
            def response(*args, **kwargs):
                if args[0] == "install" or args[1:3] == ("pm", "clear"):
                    return "Success"
                if args[1:3] == ("am", "start"):
                    return "Starting: offline\nStatus: ok"
                if args[1:3] == ("am", "instrument"):
                    return self.transcript(EXPECT[case])
                return ""
            adb = Mock(side_effect=response)
            with self.subTest(case=case), patch("sys.argv", ["runner", "--serial", "emulator-5554",
                    "--case", case, "--apk", __file__, "--test-apk", __file__]), patch("offline_avd.device",
                    return_value=adb), patch("offline_avd.verify_preview"), patch("offline_avd.disconnect"), patch("builtins.print"):
                main()
            calls = [call.args for call in adb.call_args_list]
            cleared = calls.index(("shell", "pm", "clear", APP))
            broadcasts = calls.index(("shell", "am", "wait-for-broadcast-idle"))
            media_idle = calls.index(("shell", "content", "call", "--uri", "content://media", "--method", "wait_for_idle"))
            permission = calls.index(("shell", "pm", permission_action, APP, "android.permission.POST_NOTIFICATIONS"))
            front = next(i for i, c in enumerate(calls) if c[1:3] == ("am", "start"))
            test = next(i for i, c in enumerate(calls) if c[1:3] == ("am", "instrument"))
            self.assertLess(cleared, broadcasts)
            self.assertLess(broadcasts, media_idle)
            self.assertLess(media_idle, permission)
            self.assertLess(permission, front)
            self.assertLess(front, test)
