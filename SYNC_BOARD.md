# TgPhotoLy 协作白板

## 公开仓库 Android 14 / 15 模拟器验收

已改待云端验证。Codex 在 ci/isolated-emulators 从公开 main 的 ac82f61 开始，范围为工作流、qa 离线执行器及配套测试和文档。不改应用、发布包或标签。原云端两次均在首项或第四项中断，清理时模拟器不可达，尚未确认根因。每个系统分为 7 组，失联可接续一次，断言失败不会被抹掉。预览构建、两种 Lint、工作流语法及 21 项脚本测试通过。本地 Android 14、15 均通过原来中断的前四组检查。只使用合成媒体和模拟回执。

## 26.12.14 仅同步照片和视频

已验证。Codex 在 release/gallery-only 从公开 main 的 39a7b7b 开始。移除录音入口、服务、权限、分片工具和相关说明。整合相册顺序、回执及完整性修复。保留公开版桌面入口和图标设置。

阶段验证。首次编译发现已删除按钮的柔光绑定残留，移除后构建通过。Android 15 离线模拟器从 26.12.9 预览包覆盖安装，数据库从 18 升至 21，完整性通过，3 条模拟相册回执的状态和时间不变，未自动开启服务。旧包已授予的音频权限不再声明。模拟目录授权释放、重试和不影响其他目录的检查通过。只运行隔离预览包，使用合成媒体与模拟回执。

整体验收。预览包、配套测试包、正式包构建通过。两种构建的 Lint 各为 0 错误、64 警告，无 JVM 单测。电脑端 11 项通过，Android 15 全部 35 组场景通过。精简残留资源并增加原件比对后，Android 15 复测 4 组、Android 14 验证 7 组通过。带音轨的合成视频与模拟上传文件逐字节相同。正式签名与 26.12.9 一致。

Android 14 升级前，旧版计数场景的清理步骤被系统拒绝，未将该次旧版用例计为通过。覆盖升级后数据库完整、3 条相册回执不变，服务保持暂停；新版计数及清理通过。未验证真机、真实网络及 Telegram 收件。只公开源码与版本标签。

## 相册前台通知文案

Codex 已验证：相册前台通知标题改为「正在数据同步中」。预览包资源核对、Debug Lint 和 Android 15 离线模拟器的历史与实时组合通知回归均通过。

## KY安全伪装外观 + 冻结实时录音（26.12.9，基于公开 v26.12.7）

- Claude 认领，分支 `review/ky-guard-freeze-recording`，基于公开仓库最新版 v26.12.7（versionCode 26120701）。仅本地构建与模拟器自测，按用户指示本轮不提交任何 GitHub 仓库。
- 需求（用户已拍板）：1) 实时同步录音功能冻结并隐藏（代码层）；2) App 显示名、通知图标、状态栏小图标一并改为「KY安全」风格，启动图标改成带闪电的盾牌；3) 软件运行时常驻通知显示「KY安全正在实时守护您的设备」。
- 冻结实现：新增 `RecordingFeature.REALTIME_ENABLED=false`，在唯一咽喉点 `RealtimeSyncSettings.recordingSources()` 返回空集合，使主页/实时设置的录音来源全部失效、实时录音服务不再介入。历史录音同步页保持原样（用户只要求冻结「实时」；如需一并隐藏历史再确认）。
- 隐藏实现：`realtime_route_sources.xml` 中「录音」分组标题与 5 个录音来源勾选框设为 gone（照片来源保留）。
- 通知实现：`SyncService` 常驻通知标题固定为「KY安全正在实时守护您的设备」、副文案「设备防护运行中」，小图标用新增的白色单色盾牌 `ic_notify_guard.xml`；移除会暴露相册/历史的标题与「先发实时照片」动作（该能力仍可在应用内 MainActivity 对话框触发，`SyncService.endHistoryPriority`）。
- 用户二次调整（已拍板）：只改通知栏，**不改**应用名与默认图标；应用名、品牌字样、默认启动图标全部还原成公开版原样（TgPhotoLy / 经典）。改为新增「设置 → 应用图标」在「经典 / 盾牌」间切换：两个 activity-alias（ClassicLauncher 默认启用 / ShieldLauncher 默认停用）指向同一 MainActivity，`LauncherIconStyle` 用 PackageManager 切换。盾牌图标资源：`ic_launcher_shield_foreground.xml` + `colors_launcher_shield.xml` + `mipmap-anydpi-v26/ic_launcher_shield(_round).xml`。
- 测试适配：原 `history-wait-notice` 用例依赖等待历史的通知标题与动作；改为验证常驻通知在合并历史期间也只显示守护文案、且结束历史优先改由 `SyncService.endHistoryPriority` 触发，下游断言不变。新增 `live_route_recording_frozen` 验证冻结默认。
- 新增用例 `launcher-icon`（以应用自身 uid 调用 setComponentEnabledSetting，核对经典↔盾牌切换后启动器入口随之变化，最后恢复经典），已登记进 qa/offline_avd.py。
- 版本：versionName 26.12.9 / versionCode 26120901（高于用户手机在用的 26120802，可原位覆盖安装）。签名证书 SHA-256 c9a32190…c06706，验签通过。
- 状态：已验证（Android 15 离线模拟器 emulator-5572，合成媒体与模拟回执）。全部 40 组场景均通过（含新增 launcher-icon）；其中 history-wait-notice 按伪装通知改写后通过，appearance 修复图标 ConstantState 着色冲突后通过，live-route-ui 排除并行占用后通过。home-sync-counts、live-route-ui 等 UI 用例在负载下偶发冷启动超时，单独重跑均通过（环境性）。本轮先仅本地构建，未推送任何 GitHub 仓库；随后的公开发布见下一条。两个安装包在本机 dist/：TgPhotoLy-26.12.9.apk（正式签名，含文件 SHA-256）、TgPhotoLy-26.12.9-调试版.apk。
- 待真机核对：红米上「设置 → 应用图标」切换经典/盾牌的实际显示与「图标短暂消失再出现」表现；常驻通知在真机的显示。
- 发布（2026-12-10）：用户指示提交并推送到公开仓库。本次提交推送 `main`（由 477939f 快进），附 tag `v26.12.9` 与发行版 `TgPhotoLy-26.12.9.apk`（3662457 字节，SHA-256 ff8531aa…e613535）＋ `SHA256SUMS.txt`。

## 相册单条媒体异常后的续发

| 负责人 | 范围 | 状态 |
|---|---|---|
| 队列 | SyncService、SyncDbHelper | 已验证。两项待核对时，同目标后续媒体照常送达。恢复后倒序选两项补发，收到的仍是原顺序。旧件确认不会覆盖新的日期记录。 |
| 传输 | TelegramSender、MotionPhotoDelivery 与对应测试 | 已验证。相册请求体确未写完时最多尝试三次。若收到 HTTP 200 但回执不匹配，只发一次。录音仍使用原策略。 |
| 回归 | 相册服务 Android 测试、qa 场景注册 | 已验证。历史补传可越过单条异常，补传时仍可从通知手动结束历史优先。双目标时只补尚未收到的目标。 |
| 选择器验收 | AdvancedToolsHandoffChecks | 首轮发现测试依赖固定目录名称。修正后在 Android 14、15 的系统文件选择器实际执行取消、选择文件和只读交接，均通过。 |
| 集成 | 主页、日志文案、构建和升级 | 已验证。主页可正常启动和暂停，旧回执仍在日志。Android 15 预览包从 26.12.6 原位更新，旧成功记录和待核对项均保留。 |

全部设备场景采用合成媒体和模拟回执，真实频道、运营商网络与厂商相机仍需真机核对。两个接收窗口中一个无发帖权限、另一个成功时，主页错误提示的保留情况另行维护。
