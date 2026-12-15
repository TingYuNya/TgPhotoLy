"""Run named checks on a disposable Android 14+ AVD with synthetic media only."""
import argparse
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import time

ROOT = Path(__file__).resolve().parents[1]
PREVIEW_APK = ROOT / "app/build/outputs/apk/debug/app-debug.apk"
TEST_APK = ROOT / "app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk"
APP = "com.local.tgphotosync.preview"
RUNNER = APP + ".test/com.local.tgphotosync.SyncRecoveryInstrumentation"
PERMISSIONS = ("READ_MEDIA_IMAGES", "READ_MEDIA_VIDEO", "POST_NOTIFICATIONS")
# A successful am command alone also occurs when the test process reports failure.
EXPECT = {
    "advanced-tools-handoff": ("advanced_tools_explicit_unlock", "manual_file_handoff", "advanced_tools_process_relocked"),
    "home-transfer-alerts": ("transfer_alert_identity", "transfer_alert_navigation", "historical_oversized_skip"),
    "live-route-ui": ("window_a_only", "window_b_sources_recreation_and_draft_guard",
                      "window_b_only_and_numeric_dedup", "target_review_stale_revision",
                      "friendly_target_labels_and_private_id_preserved"),
    "appearance": ("appearance", "navigation"),
    "live-forward-routes": ("live_route_legacy_selection", "live_route_numeric_deduplication_and_second_only",
                            "live_route_stale_credential", "live_route_restore_requires_current_consent"),
    "default": ("queue", "gallery", "boot", "media_trace", "credentials", "history_years", "photo_target_ledger", "live_queue_storage", "gallery_log_details"),
    "gallery-integrity": ("gallery_integrity_images", "gallery_integrity_video", "gallery_integrity_cancel"),
    "gallery-integrity-flow": ("gallery_integrity_flow", "gallery_realtime_notice"),
    "developer-upload-log": ("developer_log_retains_previous_versions", "developer_log_pagination_trace_and_redaction"),
    "gallery-review": ("gallery_review",),
    "media-sources": ("photo_origins", "realtime_source_filter", "source_defaults", "notification_gate"),
    "notice-denied": ("notification_denied",),
    "budget-timeout": ("service_timeout",),
    "retired-provider-cleanup": ("retired_provider_settings_removed", "local_rules_and_consent_restored"),
    "network-health": ("network_health",),
    "receipt-diagnostics": ("pending_scope_redaction", "manual_scope_resolution", "stopped_realtime_receipt_holds"),
    "realtime-sources-all": ("realtime_sources_all", "sqlite_and_developer_log", "fixture_network_boundary"),
    "gallery-locked": ("realtime_sources_all", "sqlite_and_developer_log", "fixture_network_boundary", "keyguard"),
    "source-revocation": ("source_revocation",),
    "realtime-receipt-recovery": ("realtime_ordered_restart", "realtime_ordered_timeout", "realtime_ordered_offline"),
    "dual-gallery-history": ("gallery_history_before_live", "gallery_live_sources_and_overlap",
                             "gallery_same_numeric_target_once", "gallery_route_switch_no_backfill"),
    "gallery-item-retry": ("gallery_item_retry",),
    "gallery-changed-after-timeout": ("changed_receipt_progress",),
    "gallery-changed-while-running": ("changed_receipt_progress",),
    "bounded-live-retry": ("bounded_ordered_retry",),
    "gallery-history-resume": ("gallery_history_first_pause_and_resume", "gallery_history_receipt_checkpoint"),
    "home-sync-counts": ("home_sync_counts", "home_elapsed_timer"),
    "history-wait-notice": ("history_wait_notice", "end_history_priority_from_notice"),
    "realtime-divider-rejected": ("realtime_divider_rejected", "blocking_receipt_snapshot"),
    "motion-photo": ("camera_placeholder_sizes", "partial_motion_clip", "camera_photo_routes", "live_photo_receipts"),
    "motion-photo-realtime": ("realtime_motion_photo",),
    "video-compress": ("video_compress_policy", "video_compress_not_blocking", "video_compress_delivered"),
    "recording-sync": ("recording_rules", "recording_realtime_delivery", "recording_access_lost"),
    "recording-locked": ("locked_recorder_delivery", "locked_shizuku_down", "recording_share_import"),
    "tdlib-engine": ("tdlib_links", "tdlib_settings", "tdlib_offline_engine"),
    "clash-proxy": ("clash_import_rules", "clash_core_nodes", "clash_forwarding", "clash_route_transport",
                    "clash_links_and_restart"),
    "photo-attachment-privacy": ("attachment_privacy", "gallery_retry_original", "gallery_retry_original_interrupt"),
    "security-boundaries": ("gallery_only_package", "retired_folder_release", "bounded_diagnostics"),
    "launcher-icon": ("launcher_icon_toggle",),
    "telegram-routes": ("android_loopback_connect", "media_fallback_before_body_only", "idle_connection_reconnects",
                        "bot_api_message_receipts", "gallery_body_retry_limit", "gallery_transfer_inactivity",
                        "gallery_transfer_total_deadline", "gallery_preflight_route_change"),
}


def device(serial):
    if not re.fullmatch(r"emulator-\d+", serial):
        raise ValueError("仅接受显式指定的临时 Android 模拟器编号")

    def adb(*args, timeout=60):
        result = subprocess.run(["adb", "-s", serial, *map(str, args)], text=True,
                                capture_output=True, timeout=timeout)
        if result.returncode:
            operation = args[1:3] if args[0] == "shell" else args[:1]
            detail = (result.stdout + result.stderr).strip() or "无输出"
            raise RuntimeError(f"ADB {' '.join(operation)} exit={result.returncode}，{detail}")
        if args[:3] == ("shell", "am", "start"):
            return (result.stdout + "\n" + result.stderr).strip()
        return result.stdout.strip()

    if adb("shell", "getprop", "ro.hardware") != "ranchu" or int(adb("shell", "getprop", "ro.build.version.sdk")) < 34:
        raise ValueError("请启动 Android 14 或以上的临时 AVD")
    return adb


def build_tool(name):
    sdk = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT")
    if sdk:
        dirs = [p for p in (Path(sdk) / "build-tools").iterdir() if p.name[0].isdigit()]
        for root in sorted(dirs, key=lambda p: list(map(int, re.findall(r"\d+", p.name))), reverse=True):
            for suffix in ("", ".exe", ".bat"):
                candidate = root / (name + suffix)
                if candidate.is_file():
                    return str(candidate)
    candidate = shutil.which(name)
    if not candidate:
        raise ValueError(f"找不到 Android SDK Build Tools 的 {name}；请设置 ANDROID_HOME")
    return candidate


def verify_preview(apk, expected_id):
    manifest = subprocess.check_output([build_tool("aapt"), "dump", "badging", str(apk)], text=True)
    if not re.search(r"^package: name='" + re.escape(expected_id) + "'", manifest, re.M):
        raise ValueError(f"{apk.name} 的应用 ID 不符，已拒绝安装")
    if expected_id == APP and "application-debuggable" not in manifest:
        raise ValueError("请选择调试预览 APK")


def disconnect(adb):
    adb("shell", "cmd", "connectivity", "airplane-mode", "enable")
    adb("shell", "svc", "wifi", "disable")
    for _ in range(20):
        routes = [adb("shell", "ip", family, "route", "show", "table", "all") for family in ("-4", "-6")]
        if (adb("shell", "settings", "get", "global", "airplane_mode_on") == "1" and
                not any(line.startswith(("default via ", "default dev ")) and " dev dummy0 " not in line
                        for route in routes for line in route.splitlines())):
            return
        time.sleep(1)
    raise ValueError("模拟器仍有默认网络路由，停止测试")


def verify(case, output, expected_keys=None):
    expected = set(EXPECT[case] if expected_keys is None else expected_keys)
    results = set(re.findall(r"^INSTRUMENTATION_RESULT: (\w+)=PASS(?:$|:)", output, re.M))
    if (re.findall(r"^INSTRUMENTATION_CODE: (.+)$", output, re.M) != ["-1"] or
            re.search(r"^INSTRUMENTATION_(?:FAILED|RESULT: (?:failure|shortMsg)=)", output, re.M) or
            not expected <= results):
        raise ValueError(f"{case} 未通过，缺少结果 {sorted(expected - results)}\n{output}")


def foreground(adb):
    adb("shell", "input", "keyevent", "KEYCODE_WAKEUP")
    adb("shell", "wm", "dismiss-keyguard")
    component = APP + "/com.local.tgphotosync.MainActivity"
    # A busy AVD can report timeout just before ActivityTaskManager resumes the activity.
    def start():
        try:
            output = adb("shell", "am", "start", "-W", "-n", component)
        except subprocess.TimeoutExpired:
            return "timeout"
        statuses = re.findall(r"^Status: (\w+)$", output, re.M)
        if (statuses not in (["ok"], ["timeout"]) or
                re.search(r"\b(?:error|\w*Exception|crashed|crash)\b", output, re.I)):
            raise ValueError("测试主页启动失败：" + output)
        return statuses[0]

    if start() == "ok":
        return

    def pid():
        value = adb("shell", "pidof " + APP + " || true", timeout=12)
        if not value.isdecimal():
            raise ValueError("启动超时，预览进程已经退出或无法确认，停止验收")
        return value

    def resumed():
        state = adb("shell", "dumpsys", "activity", "activities", timeout=12)
        return re.search(r"^\s*(?:mTopResumedActivity|topResumedActivity|mResumedActivity|ResumedActivity)"
                         r"\s*[=:]\s*ActivityRecord\{[^}\n]*\s" + re.escape(component) + r"(?=\s|})",
                         state, re.M) is not None

    previous_pid = pid()
    if resumed():
        return
    # Bring the existing task forward one more time. Do not force-stop or recreate its process.
    status = start()
    if pid() != previous_pid or (status == "timeout" and not resumed()):
        raise ValueError("重复启动后进程已更换，或测试主页仍未恢复到前台")


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True)
    select = parser.add_mutually_exclusive_group(required=True)
    select.add_argument("--suite", action="store_true", help="运行所有登记场景")
    select.add_argument("--case", choices=EXPECT, action="append", help="运行指定场景，可重复")
    parser.add_argument("--reuse-preview", action="store_true", help="允许清空该临时 AVD 上已有的预览包数据")
    parser.add_argument("--apk", type=Path, default=PREVIEW_APK)
    parser.add_argument("--test-apk", type=Path, default=TEST_APK)
    args = parser.parse_args(argv)
    adb = device(args.serial)
    install_preview(adb, args.apk, args.test_apk, args.reuse_preview)
    for case in (EXPECT if args.suite else args.case):
        run_case(adb, case)


def install_preview(adb, apk, test_apk, reuse_preview=False):
    if not reuse_preview and adb("shell", "pm", "list", "packages", APP):
        raise ValueError("已有预览版。请换全新 AVD，或明确用 --reuse-preview 同意清空测试预览数据")
    packages = ((apk, APP), (test_apk, APP + ".test"))
    for apk, expected_id in packages:
        if not apk.is_file():
            raise FileNotFoundError(apk)
        verify_preview(apk, expected_id)
    disconnect(adb)
    for apk, _ in packages:
        if "Success" not in adb("install", "-t", "-r", apk, timeout=180):
            raise ValueError(f"安装失败 {apk.name}")


def run_case(adb, case):
    print(f"RUN {case}", flush=True)
    if adb("shell", "pm", "clear", APP) != "Success":
        raise ValueError("无法清空上个场景的预览数据")
    # MediaProvider can asynchronously orphan rows after a package-data clear.
    # Let the broadcast and the provider's queued work finish before inserting any fixture.
    adb("shell", "am", "wait-for-broadcast-idle", timeout=60)
    result = adb("shell", "content", "call", "--uri", "content://media", "--method", "wait_for_idle")
    if "Exception" in result or "Error" in result:
        raise RuntimeError("MediaProvider 等待失败")
    for permission in PERMISSIONS:
        grant = case not in ("media-sources", "notice-denied") or permission != "POST_NOTIFICATIONS"
        adb("shell", "pm", "grant" if grant else "revoke", APP, "android.permission." + permission)
    if case == "retired-provider-cleanup":
        seed = "seed-retired-provider"
        fixture = adb("shell", "am", "instrument", "-w", "-e", "case", seed, RUNNER, timeout=60)
        verify(seed, fixture, ("retired_provider_fixture",))
        adb("shell", "am", "force-stop", APP)
    if case == "home-sync-counts":
        # 主页计数场景读取共享影片目录中的合成视频；使用仓库自带的 2 KB 合成素材，不涉及真实媒体。
        movie = "/sdcard/Movies/TgPhotoLyQA/tgphoto-newer.mp4"
        adb("shell", "mkdir", "-p", "/sdcard/Movies/TgPhotoLyQA")
        adb("push", ROOT / "app/src/androidTest/assets/motion-photo-avc-fixture.mp4", movie, timeout=60)
        adb("shell", "content", "call", "--uri", "content://media", "--method", "scan_file", "--arg", movie)
    for location in ((False, True) if case == "photo-attachment-privacy" else (None,)):
        if location is not None:
            adb("shell", "pm", "grant" if location else "revoke", APP, "android.permission.ACCESS_MEDIA_LOCATION")
        foreground(adb)
        # 新建 AOSP AVD 可能默认无锁屏，按下熄屏键并不等于进入锁屏。
        restore_no_lock = case == "gallery-locked" and adb("shell", "locksettings", "get-disabled") == "true"
        try:
            if restore_no_lock:
                adb("shell", "locksettings", "set-disabled", "false")
                if adb("shell", "locksettings", "get-disabled") != "false":
                    raise ValueError("临时模拟器未启用锁屏，无法验证锁屏下的通知")
            result = adb("shell", "am", "instrument", "-w", "-e", "case", case, RUNNER, timeout=300)
        finally:
            if restore_no_lock:
                adb("shell", "locksettings", "set-disabled", "true")
                if adb("shell", "locksettings", "get-disabled") != "true":
                    raise ValueError("临时模拟器未能恢复原有锁屏设置")
        if case == "advanced-tools-handoff":
            verify(case, result, EXPECT[case][:-1])
            print(result, flush=True)
            adb("shell", "am", "force-stop", APP)
            foreground(adb)
            result = adb("shell", "am", "instrument", "-w", "-e", "case", case + "-relaunch", RUNNER, timeout=60)
            verify(case, result, EXPECT[case][-1:])
        else:
            verify(case, result)
        if location is not None and f"grant={str(location).lower()}," not in result:
            raise ValueError("照片位置授权与本次场景不一致")
        print(result, flush=True)


if __name__ == "__main__":
    try:
        main()
    except (ValueError, OSError, RuntimeError, subprocess.TimeoutExpired) as error:
        sys.exit(str(error))
