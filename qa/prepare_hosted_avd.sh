#!/usr/bin/env bash
# The hosted system image may require over 7 GiB of actual free space even with a smaller AVD partition.
set -euo pipefail
if [[ ${GITHUB_ACTIONS:-} != true || ${RUNNER_ENVIRONMENT:-} != github-hosted || ${RUNNER_OS:-} != Linux ]]; then
    echo "此脚本仅用于 GitHub 托管的临时 Linux runner。" >&2
    exit 1
fi
available_mib() { df -Pm "$HOME" | awk 'END {print $4}'; }
for toolchain in /usr/share/dotnet /usr/local/lib/android/sdk/ndk /usr/local/.ghcup /opt/ghc; do
    if (( $(available_mib) >= 18432 )); then break; fi
    if [[ -d $toolchain ]]; then sudo rm -rf -- "$toolchain"; fi
done
df -h "$HOME"
if (( $(available_mib) < 18432 )); then
    echo "下载镜像、启动模拟器并构建升级样本需要至少 18 GiB 可用空间。" >&2
    exit 1
fi
sudo chmod a+rw /dev/kvm
