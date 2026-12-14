"""Independent offline checks for a clean, disposable emulator in each CI job."""
import argparse
from collections import deque
from contextlib import contextmanager
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import threading
import time

import offline_avd as runner


GROUPS = {
    "settings": ("advanced-tools-handoff", "live-route-ui", "live-forward-routes",
                 "launcher-icon", "retired-provider-cleanup"),
    "navigation": ("appearance", "home-transfer-alerts", "home-sync-counts", "history-wait-notice"),
    "media": ("gallery-integrity", "gallery-integrity-flow", "motion-photo",
              "motion-photo-realtime", "photo-attachment-privacy", "media-sources"),
    "permissions": ("notice-denied", "source-revocation", "gallery-locked", "security-boundaries",
                    "realtime-sources-all", "budget-timeout"),
    "queue": ("default", "dual-gallery-history", "gallery-item-retry", "bounded-live-retry",
              "gallery-history-resume"),
    "network": ("telegram-routes", "network-health", "realtime-receipt-recovery",
                "realtime-divider-rejected", "receipt-diagnostics"),
    "records": ("gallery-review", "developer-upload-log", "gallery-changed-after-timeout",
                "gallery-changed-while-running"),
}

# Only diagnostic codes, project source locations and exception types go to public CI.
# Do not save raw logcat, intent contents, screenshots, paths or exception messages.
FRAME = re.compile(r"\bat com\.local\.tgphotosync\.[\w.$<>]+\(([A-Za-z0-9_]+\.kt:\d+)\)")
EXCEPTION = re.compile(r"\b(?:java|android|kotlin|com\.local\.tgphotosync)\.[\w.]+(?:Exception|Error)\b")
ADB_FAILURE = re.compile(r"^ADB ([a-z_-]+(?: [a-z_-]+)?) exit=(-?\d+)")


def signals(line):
    for marker in ("FATAL EXCEPTION", "Fatal signal", "ANR in " + runner.APP,
                   "Process crashed", "lowmemorykiller", "OutOfMemoryError"):
        if marker in line:
            yield marker
    yield from FRAME.findall(line)
    yield from EXCEPTION.findall(line)


@contextmanager
def watch_crashes(serial):
    # A post-mortem adb call alone loses all evidence if the emulator disappears.
    recent = deque(maxlen=24)
    process = subprocess.Popen(
        ["adb", "-s", serial, "logcat", "-T", "1", "-v", "brief", "-b", "crash",
         "-b", "main", "-b", "system", "AndroidRuntime:E", "libc:F",
         "ActivityManager:E", "lowmemorykiller:I", "*:S"],
        stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True, errors="replace")

    def collect():
        for line in process.stdout:
            recent.extend(signals(line))

    reader = threading.Thread(target=collect, daemon=True)
    reader.start()
    try:
        yield recent
    finally:
        if process.poll() is None:
            process.terminate()
            try:
                process.wait(timeout=3)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait()
        reader.join(timeout=3)
        process.stdout.close()


def diagnostic(error, recent):
    message = str(error)
    match = ADB_FAILURE.match(message)
    code = match[0] if match else type(error).__name__
    if isinstance(error, subprocess.TimeoutExpired):
        code = f"ADB timeout {error.timeout}s"
    elif "未通过，缺少结果" in message:
        code = "INSTRUMENTATION_FAILED"
    elif "测试主页启动失败" in message:
        code = "HOME_START_FAILED"
    elif "模拟器仍有默认网络路由" in message:
        code = "OFFLINE_GUARD"
    evidence = list(dict.fromkeys([*signals(message), *recent]))[:12]
    return " / ".join([code, *evidence])


def host_status():
    values = [f"free_disk_mb={shutil.disk_usage('.').free // 2**20}"]
    for path, pattern in (("/proc/meminfo", r"^MemAvailable:\s+(\d+)"),
                          ("/sys/fs/cgroup/memory.events", r"^oom_kill (\d+)")):
        try:
            match = re.search(pattern, Path(path).read_text(), re.M)
        except OSError:
            continue
        if match:
            values.append(("available_kb=" if "meminfo" in path else "oom_kill=") + match[1])
    return " ".join(values)


def online(adb):
    try:
        return adb("get-state", timeout=5) == "device" and adb(
            "shell", "getprop", "sys.boot_completed", timeout=5) == "1"
    except (RuntimeError, OSError, subprocess.TimeoutExpired):
        return False


def output(key, value):
    path = os.environ.get("GITHUB_OUTPUT")
    if path:
        with open(path, "a", encoding="utf-8") as stream:
            print(f"{key}={value}", file=stream)


def record(api, group, case, status, duration, detail=""):
    row = f"API {api} | {group} | {case} | {status} | {duration:.1f}s"
    if detail:
        row += " | " + detail
    print(row, flush=True)
    path = os.environ.get("GITHUB_STEP_SUMMARY")
    if path:
        with open(path, "a", encoding="utf-8") as stream:
            print(f"- {row}", file=stream)


def run(args):
    cases = GROUPS[args.group]
    start = cases.index(args.resume) if args.resume else 0
    adb = runner.device(args.serial)
    if adb("shell", "getprop", "ro.build.version.sdk") != str(args.api):
        raise ValueError("模拟器系统版本与任务不匹配")
    if not args.reuse_preview and adb("shell", "pm", "list", "packages", runner.APP):
        raise ValueError("仅在新建的隔离模拟器运行，检测到已有预览包")
    failed = []
    print(host_status(), flush=True)
    for index, case in enumerate(cases[start:], start):
        started = time.monotonic()
        options = ["--serial", args.serial, "--case", case]
        if index > start or args.reuse_preview:
            options.append("--reuse-preview")
        print(f"START API {args.api} {case}", flush=True)
        with watch_crashes(args.serial) as recent:
            try:
                runner.main(options)
            except (RuntimeError, ValueError, OSError, subprocess.SubprocessError) as exc:
                connected = online(adb)
                evidence = list(recent)
                detail = diagnostic(exc, evidence)
                print(f"ADB connected={connected} {host_status()}", flush=True)
                # Only a lost emulator may hand off to a second, fresh AVD.
                # Never turn a failed assertion or a missing PASS into a retry.
                spare = not connected and not args.resume and os.environ.get("GITHUB_OUTPUT")
                if (spare and not evidence and not any(signals(str(exc)))
                        and (ADB_FAILURE.match(str(exc)) or isinstance(exc, subprocess.TimeoutExpired))):
                    record(args.api, args.group, case, "AVD_LOST", time.monotonic() - started, detail)
                    output("resume", case)
                    return 1 if failed else 0
                failed.append(case)
                record(args.api, args.group, case, "FAIL", time.monotonic() - started, detail)
                if not connected:
                    if spare and index + 1 < len(cases):
                        output("resume", cases[index + 1])
                        return 1
                    for pending in cases[index + 1:]:
                        record(args.api, args.group, pending, "NOT_RUN", 0, "AVD_LOST")
                    break
            else:
                record(args.api, args.group, case, "PASS", time.monotonic() - started)
    if failed:
        print("FAILED " + ", ".join(failed), flush=True)
        return 1
    output("complete", "true")
    return 0


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True)
    parser.add_argument("--api", required=True, type=int, choices=(34, 35))
    parser.add_argument("--group", required=True, choices=GROUPS)
    parser.add_argument("--resume", help="仅用于在备用模拟器接续断开的场景")
    parser.add_argument("--reuse-preview", action="store_true", help="同意清空临时设备上的测试预览数据")
    args = parser.parse_args()
    if args.resume and args.resume not in GROUPS[args.group]:
        parser.error("接续场景不属于当前组")
    return run(args)


if __name__ == "__main__":
    sys.exit(main())
