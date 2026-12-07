# TgPhotoLy 协作白板

## 相册单条媒体异常后的续发

| 负责人 | 范围 | 状态 |
|---|---|---|
| 队列 | SyncService、SyncDbHelper | 已验证。两项待核对时，同目标后续媒体照常送达。恢复后倒序选两项补发，收到的仍是原顺序。旧件确认不会覆盖新的日期记录。 |
| 传输 | TelegramSender、MotionPhotoDelivery 与对应测试 | 已验证。相册请求体确未写完时最多尝试三次。若收到 HTTP 200 但回执不匹配，只发一次。录音仍使用原策略。 |
| 回归 | 相册服务 Android 测试、qa 场景注册 | 已验证。历史补传可越过单条异常，补传时仍可从通知手动结束历史优先。双目标时只补尚未收到的目标。 |
| 选择器验收 | AdvancedToolsHandoffChecks | 首轮发现测试依赖固定目录名称。修正后在 Android 14、15 的系统文件选择器实际执行取消、选择文件和只读交接，均通过。 |
| 集成 | 主页、日志文案、构建和升级 | 已验证。主页可正常启动和暂停，旧回执仍在日志。Android 15 预览包从 26.12.6 原位更新，旧成功记录和待核对项均保留。 |
| 安全与后台 Native 重构 | BotTokenVault、ForwardingRoutes、TelegramRateGate、NetworkCancelExecutor、TelegramSender、RealtimeTargetCheck、TelegramNetworkDiagnostics、SyncService、MediaAnnotations、RecordingService、BackupResumeReminder、SyncDbHelper、RecordingJournal、RecordingCaption、OemBackgroundGuide、LiveCapsuleNotifier、BackgroundAccessState、join_recording_parts.py 与测试 | 已验证。完成安全加固、WAL/并发与事件监听修复、多品牌 OEM 后台保活指引、Android 16+ 常驻进度胶囊与小组件联动刷新。 |
| 界面与文档 | README.md、docs/assets/** | 已验证。重制 GitHub 展示级 README，同步最新 4-Tab 交互流程、多端预览图、多品牌保活矩阵与隐私安全边界说明。 |

全部设备场景采用合成媒体和模拟回执，真实频道、运营商网络与厂商相机仍需真机核对。两个接收窗口中一个无发帖权限、另一个成功时，主页错误提示的保留情况另行维护。
