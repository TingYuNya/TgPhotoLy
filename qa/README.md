# TgPhotoLy 离线验收

## GitHub 云端测试

打开 Actions → Android verification，选择对应提交。每个系统各有 8 组任务，合计 35 个场景。分组清单在 `ci_avd.py`，本机单元测试会校验没有漏项或重复。每组使用独立的临时模拟器，外观检查单独运行。每组只安装一次预览包，逐项核对断网，清空预览数据并等待媒体库处理完系统通知后执行。普通断言失败后同组仍继续，任务保持失败。

在 Summary 查看系统版本、分组、场景、耗时和结果。日志中的 `AVD_LOST` 表示模拟器失联，若没有崩溃或断言失败的证据，备用模拟器从中断项接手一次。有明确失败时保留红灯，备用机只跑后续项。`NOT_RUN` 表示未执行。每组必须明确报完所有场景才能通过。

排查时查看失败项附近的 ADB 操作、退出码、可用内存和磁盘、系统内存不足终止计数（如可读）、异常类型及项目源码行号。仅提取诊断标记，不归档原始系统日志、截图或 APK。云端只校验离线预览环境，无法证明真机上 Telegram 实际收件。

## 本机验证

相册重点回归可选以下场景。默认检查包含 281 条旧记录和 100 条同秒新增混排、原件去重、迟到补发与双目标日志。gallery-integrity 检查文件结构及取消，gallery-integrity-flow 核对坏图零上传和通知暂停。gallery-locked 在临时模拟器熄屏后创建三份合成原件并检查通知隐私，结束时唤醒模拟器。不要在真机或有私人资料的模拟器运行。

可运行 `--case security-boundaries` 核对安装包权限和组件、旧目录授权释放以及日志容量。`--case home-sync-counts` 验证一张照片和两个视频的本次计数、计时及重新开始。

这些检查使用专用的空白 Android 模拟器、合成媒体和进程内模拟回执。应用测试期间关闭模拟器的无线网络和移动数据。首次下载 Android SDK、Gradle 依赖或模拟器镜像需要主机联网。

1. 准备 JDK 17、Android SDK 34、Build Tools、Platform Tools 和 Python 3.9 或更高版本。将 `ANDROID_HOME` 指向本机 SDK，并确保终端能找到 `adb`。在 Android Studio 的设备管理器启动一台全新的 Android 14 或 15 **Google APIs** 虚拟设备。用 `adb devices` 查看编号。下文以 `emulator-5554` 为例，请替换为你实际启动的编号。
2. 在仓库根目录执行 `./gradlew :app:assembleDebug :app:assembleDebugAndroidTest`。Windows 使用 `gradlew.bat`。
3. 执行 `python3 -B qa/offline_avd.py --serial emulator-5554 --suite`。Windows 可将 `python3` 换成 `py -3 -X utf8`。这会安装同一次构建的预览 APK 及配套测试 APK，逐项打印具名结果。脚本会清空测试预览应用的数据；默认拒绝使用已有预览版的模拟器。确认该模拟器专供测试后，可加 `--reuse-preview` 重跑。完成后可关闭或删除这台临时设备。

需要单独核对时，将 `--suite` 换成 `--case realtime-sources-all`。此项在 Android 共享媒体库发布三份合成文件，核对原始字节、顺序和回执。队列、断点和旧库迁移使用 `--case default`。可运行 `python3 qa/offline_avd.py --help` 查看所有登记场景。场景名错误、缺少应有的 PASS、仪器进程崩溃或超时都会导致命令失败。

`--case retired-provider-cleanup` 在两个独立的应用进程中先写入旧插件的合成设置和测试密钥，再核对启动时清理旧文件和密钥，同时保留本机同步规则、机器人令牌和附件授权设置。
