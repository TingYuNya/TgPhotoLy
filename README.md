<p align="center">
  <img src="docs/assets/logo-narutomaki.svg" width="108" alt="TgPhotoLy" />
</p>

<h1 align="center">TgPhotoLy</h1>

<p align="center">
  把 Android 手机的照片、视频与录音原样自动备份到自己选择的 Telegram 频道、群或私聊。
</p>

<p align="center">
  <img src="https://img.shields.io/badge/Android-8.0%2B-5BCEFA?style=flat-square" alt="Android 8.0+" />
  <img src="https://img.shields.io/badge/Kotlin-Native_Views-6D5A92?style=flat-square" alt="Kotlin" />
  <img src="https://img.shields.io/badge/Version-26.12.15-F5A9B8?style=flat-square" alt="Version 26.12.15" />
  <a href="LICENSE"><img src="https://img.shields.io/badge/License-GPL--3.0-5BCEFA?style=flat-square" alt="GPL-3.0" /></a>
</p>

<p align="center">
  <a href="#preview">界面预览</a> ·
  <a href="#features">功能说明</a> ·
  <a href="#privacy">隐私与安全</a> ·
  <a href="#quickstart">快速上手</a> ·
  <a href="#keepalive">后台保活</a> ·
  <a href="#faq">常见问题</a> ·
  <a href="#build">自行构建</a> ·
  <a href="#license">许可证</a>
</p>

---

<a id="preview"></a>
## 界面预览

<table>
  <tr>
    <td align="center" width="25%">
      <img src="docs/assets/preview-flag-live.png" width="195" alt="蓝粉白主题手机仪表盘" />
      <br /><sub>蓝粉白 · 手机仪表盘</sub>
    </td>
    <td align="center" width="25%">
      <img src="docs/assets/preview-dark-live.png" width="195" alt="深色主题手机仪表盘" />
      <br /><sub>深色 · 手机仪表盘</sub>
    </td>
    <td align="center" width="25%">
      <img src="docs/assets/preview-bg-health.png" width="195" alt="后台运行诊断与保活指引" />
      <br /><sub>后台诊断与保活指引</sub>
    </td>
    <td align="center" width="25%">
      <img src="docs/assets/preview-about.png" width="195" alt="关于作者与开源许可" />
      <br /><sub>关于作者与开源许可</sub>
    </td>
  </tr>
</table>

<table>
  <tr>
    <td align="center" width="50%">
      <img src="docs/assets/preview-foldable-flag.png" width="380" alt="折叠屏展开态蓝粉白" />
      <br /><sub>折叠屏 / 平板展开态 · 蓝粉白</sub>
    </td>
    <td align="center" width="50%">
      <img src="docs/assets/preview-foldable-dark.png" width="380" alt="折叠屏展开态深色" />
      <br /><sub>折叠屏 / 平板展开态 · 深色</sub>
    </td>
  </tr>
</table>

---

<a id="features"></a>
## 功能说明

| 模块 | 说明 |
|---|---|
| 实时双窗口同步 | 支持两个独立接收窗口，按来源（拍照、截屏与录屏、下载、其他相册目录及录音）分流发往不同频道、群或私聊；按保存时间排队，收到匹配 Telegram 回执才记为成功，实时相册同一文件对同一接收方最多首发一次、自动补发一次。 |
| 历史相册补传 | 旧照片与视频按时间从旧到新补传，可统一发往一个会话，也可按年份分流到不同目标；支持随时暂停与断点续传。 |
| 录音同步（免音频权限） | 勾选「录音」后通过系统文件夹选择器（SAF）只读授权录音目录（小米/红米为 `MIUI/sound_recorder`），通话录音及微信、QQ 录音录完即发，历史录音按时间从旧到新自动补传（新录音优先，配文标「历史补传」）。不申请录音或音频权限。录音机受保护目录可通过 Shizuku 自动只读读取，或在录音机内「分享」到本应用发送。 |
| 原样送达与 720p 视频压缩 | 不超过 49.5 MiB 的媒体按原文件发送，不压缩，保留拍摄时间、EXIF 及可确认时的城市与来源标注。实时同步中超过 49.5 MiB 的短视频会在充电且连接 Wi-Fi 时由独立后台线程压缩至 720p 补发（配文标「（补）（压缩版）」），不阻塞同目标后续照片。 |
| 内置代理（mihomo） | 内置与 Clash Verge 同源的 mihomo 核心（仅 64 位 ARM 设备），支持订阅链接、单条节点链接（ss、vmess、vless、trojan、hysteria2、tuic 等）、Clash 配置文本及扫码/相册二维码导入，支持节点选择与测速。仅代理本应用发往 Telegram 的流量，无需系统 VPN。 |
| 增强通道（TDLib，测试中） | 内置自行编译的 Telegram 官方 TDLib（`arm64-v8a`，静态链接 OpenSSL 3.5.10），以机器人身份登录，支持 MTProxy（粘贴链接、扫码或手动填写）或跟随「Telegram 网络」路线（直连、HTTP 代理、内置代理）。需用户在 `my.telegram.org` 申请应用编号与密钥并在本机填写；当前提供配置与连接测试，媒体发送开发中。 |
| 主题、图标与多端布局 | 「设置」页统一切换「蓝粉白」「浅色」「深色」三套主题及「经典（鸣门卷）/ 盾牌」两套桌面图标；主开关以鸣门卷状态区分运行中（粉红）与暂停/待机（晴蓝）。手机与折叠屏合起（`<600dp`）使用底部 4 栏导航，折叠屏展开（`600-839dp`）与平板（`>=840dp`）自动切为左侧导航轨与双列工作台。 |
| 小组件与多品牌保活 | 提供 2x2 与 4x2 可缩放桌面小组件；内置 8 大品牌后台保活指引与一键跳转入口；前台服务采用常驻进度通知，在 Android 16+（API 36+）上自动请求系统实况更新胶囊（Promoted Ongoing）。 |
| 构建与体积优化 | 正式版启用 R8 代码缩减与资源收缩（`isMinifyEnabled` + `isShrinkResources`），裁剪 `zh / zh-rCN / en` 语言资源，保留 TDLib JNI 与 Shizuku AIDL 必需符号。 |

---

<a id="privacy"></a>
## 隐私与安全

- **直连官方接口**：默认通过 HTTPS 直连 `api.telegram.org`（全局禁用明文流量 `usesCleartextTraffic=false`），不经第三方中转或统计服务；需要时可自行配置 HTTP CONNECT、内置 mihomo 代理或 TDLib MTProxy。
- **密钥库加密与备份排除**：机器人令牌、代理订阅地址、TDLib `api_hash` / MTProxy 密钥及本地库密钥按用途做 AAD 域隔离，由 `AndroidKeyStore`（AES-256-GCM）加密存储；TDLib 数据库启用本地加密；应用禁用系统云端与 ADB 备份（`allowBackup=false`），并通过 `data_extraction_rules.xml` 排除 `sharedpref`、`database`、`file` 与 `root`。
- **界面防泄漏与内存回收**：默认开启最近任务缩略图与内容捕获保护；令牌明文展开、内置代理页与增强通道页启用 `FLAG_SECURE` 防截屏；切后台且未运行同步或同步服务停止时，立即清空内存中的解密缓存。
- **最小权限与沙箱边界**：不申请 `RECORD_AUDIO` 与 `READ_MEDIA_AUDIO` 权限；系统「分享」录音前需用户确认，逐条校验 URI 读授权、音频文件头与待发队列配额；Shizuku 跨进程读取使用 `O_NOFOLLOW` 拒绝符号链接并校验常规文件及规范目录前缀。
- **代理与组件防滥用**：内置代理订阅拉取拦截私网、回环、IPv6 映射地址及 DNS 重绑定，YAML 校验拒绝锚点、别名、危险字段与异常转义；桌面小组件启动同步附带一次性 128-bit 随机校验码，暂停广播接收器与所有敏感配置页均声明 `exported=false`。
- **锁屏脱敏与本地只读**：同步常驻通知与提醒通道均设为 `VISIBILITY_SECRET`，锁屏界面不展示文件名、目标会话或快捷操作；应用对本地照片、视频与录音全程只读，不修改、不移动、不删除原文件。

---

<a id="quickstart"></a>
## 快速上手

### 下载安装

在 [Releases](../../releases) 下载最新的 `TgPhotoLy-版本号.apk` 并安装（新版本可直接覆盖升级，配置与同步记录保留）：

- 要求 Android 8.0（API 26）及以上；内置代理与增强通道仅支持 64 位 ARM（`arm64-v8a`）设备。
- 版本号对应发布日期（如 `26.12.15` 表示 2026 年 12 月 15 日）。应用不会自动检查更新，请按需核对 Releases。
- 每次发布均附带安装包 SHA-256 校验值，安装前可用于核对文件完整性。

### 配置步骤

1. **创建机器人**：在 Telegram 打开 `@BotFather`（认准官方认证标记），发送 `/newbot` 按提示创建并复制令牌。令牌等同密码，请勿外传。
2. **准备接收会话**：
   - 频道：将机器人设为管理员，并开启「发布消息」权限。
   - 群组：将机器人拉入群组。
   - 私聊：打开机器人对话框并点击「开始」。
3. **填写令牌**：在底部导航（折叠屏/平板在左侧导航轨）打开「设置 → 机器人令牌」，粘贴并保存。
4. **设置转发方向**：在「设置」页的「实时转发方向」中为窗口 1（可选窗口 2）勾选同步来源，填写接收目标（`@用户名`、`t.me` 链接或数字 ID），点击「确认」核对名称后保存。
5. **开启实时同步**：切回「实时」页，点击鸣门卷开关或「实时同步」，授予完整照片和视频读取权限并开启同步通知。开关呈粉红并显示「运行中」即已生效。

实时同步从首次开启时开始记录新增媒体。补传更早的历史照片与视频请切换至「历史」页，配置历史令牌与目标（统一目标或按年份分流）后启动；实时与历史同步日志、失败重试与待核对记录统一在「记录」页处理；主题、桌面图标（经典/盾牌）与「关于作者」位于「设置」页。

---

<a id="keepalive"></a>
## 后台保活

进入「设置 → 后台诊断与保活指引」，应用会自动识别设备品牌并列出对应步骤与系统跳转入口（同时可在「设置 → 高级功能 → 权限」开启「重启解锁后恢复同步」）：

| 品牌 / 系统 | 关键设置 |
|---|---|
| 小米 / 红米 / POCO（HyperOS / MIUI） | 省电策略设为「无限制」，开启「自启动」，最近任务界面锁定本应用卡片。 |
| 华为（HarmonyOS / EMUI） | 应用启动管理关闭「自动管理」，手动开启自启动、关联启动与后台活动；电池优化设为「不允许」。 |
| 荣耀（MagicOS） | 应用启动管理关闭「自动管理」并开启三项允许；电池优化设为「不允许」。 |
| OPPO / 一加 / 真我（ColorOS / OxygenOS） | 耗电管理开启「允许完全后台行为」与「允许应用自启动」，最近任务锁定卡片。 |
| vivo / iQOO（OriginOS / FuntouchOS） | 后台耗电管理设为「允许后台高耗电」，权限管理开启「自启动」，最近任务锁定卡片。 |
| 三星（One UI） | 电池设为「不受限制」，并加入「从不自动休眠的应用」。 |
| 魅族（Flyme） | 手机管家后台管理设为「允许后台运行」，关闭省电限制并开启自启动。 |
| 原生 Android / Pixel | 电池设为「不受限制（忽略电池优化）」，保持「相册同步」通知渠道开启，关闭后台流量限制。 |

注：Android 16+（API 36+）支持系统标准实况更新胶囊（Live Updates / Promoted Ongoing）；部分国产 ROM 的私有岛屿富样式仅向商店白名单开放，未获白名单时以标准常驻进度通知稳定运行。

---

<a id="faq"></a>
## 常见问题

<details>
<summary><b>录音目录授权（MIUI/sound_recorder）、Shizuku 与分享导入如何配合？</b></summary>

<br />

- **通话与微信/QQ 录音（SAF 只读授权）**：在接收窗口勾选「录音」后，按页面三步引导通过系统文件夹选择器选择录音目录（小米/红米默认预定位到 `MIUI/sound_recorder`）。授权后新录音录完即发，历史录音按时间从旧到新自动补传（新录音优先，配文注明「历史补传」）。全过程不申请录音或音频权限。
- **录音机直接录制的录音（受保护目录）**：位于 `Android/data/com.android.soundrecorder/files`，普通应用无法直接读取。可在录音授权页按引导安装并启动 Shizuku 实现自动只读读取（手机重启后需在 Shizuku 中重新启动）；也可不装 Shizuku，直接在系统录音机里「分享」音频到 TgPhotoLy 发送。

</details>

<details>
<summary><b>无法直连 api.telegram.org：内置代理、HTTP 代理与增强通道怎么选？</b></summary>

<br />

无法直连 `api.telegram.org` 时，可在以下方式中任选一种：

- 开启系统 VPN；
- 进入「设置 → 高级功能 → Telegram 网络」，选择「仅节点」或「节点优先」，节点类型选「内置代理」，导入订阅链接、节点链接或二维码（仅 64 位 ARM 手机，无需 VPN，只代理本应用连接 Telegram 的流量）；
- 在同一页面选择手动 HTTP CONNECT 代理并填写可信主机与端口。

如需使用 MTProxy，请在同一页面进入「增强通道（TDLib）」导入链接、扫码或手动填写，并填写自己向 `my.telegram.org` 申请的应用编号与密钥进行连接测试（用增强通道发送媒体的功能仍在开发中）。同页的「错误排查」支持只读检查网络、令牌与接收目标权限。

</details>

<details>
<summary><b>新图排队、旧图隔离（MEDIA-REINDEX / MEDIA-LATE / MEDIA-DUPLICATE）与待核对回执说明</b></summary>

<br />

- **排队与完整性检查**：每张新照片自首次发现起等待 10 秒，按接收方与保存时间依次上传。上传前检查常见图片与视频结构，疑似损坏或不完整时两秒后重试一次，仍异常记为 `MEDIA-CORRUPT` 或 `MEDIA-INCOMPLETE` 并继续处理后续文件。
- **旧图隔离与去重**：系统有时会把旧文件重新登记为媒体库新项。保存时间早于首次开启同步或比入库时间早至少一天的记录通常会被隔离，记为 `MEDIA-REINDEX`，需要补传可前往「历史」页核对。原顺序已过且无法安全插队的迟到文件记为 `MEDIA-LATE`（系统可确认由受支持下载应用新保存且入库相差不超过 120 秒的文件允许在末尾补发并标「（补）」）。同接收方已有相同文件名、保存时间、内容摘要与成功回执的原件再次入库时跳过，记为 `MEDIA-DUPLICATE`。
- **断网、补发与待核对**：实时相册断网时等待联网恢复，不消耗上传次数；对同一文件与接收方最多首发一次、自动补发一次（标「（补）」）。两次仍未确认送达记为 `SEND-LIMIT`，补发前原件变动记为 `MEDIA-CHANGED`。若发送中途断网导致回执不明，会在「记录 → 待核对」保留条目，对照 Telegram 原会话确认后可点「已收到」或「允许重试」。

</details>

<details>
<summary><b>超过 49.5 MiB 的视频、照片或录音怎么处理？</b></summary>

<br />

Telegram Bot API 单文件上限为 50 MB（应用安全阈值为 49.5 MiB）：

- **实时同步中的超限短视频**：默认在充电且连接 Wi-Fi 时由后台线程压至 720p 后补发，配文标「（补）（压缩版）」，期间同目标后续照片照常发送。单文件装不下、时长超过 60 分钟或压缩失败时记为跳过。
- **超限照片、长视频或历史超限文件**：可在「设置 → 高级功能 → 超限文件发送方式」改为交给已登录的官方 Telegram 客户端手动发送。

</details>

<details>
<summary><b>照片里的位置信息（EXIF）会被清除吗？</b></summary>

<br />

不会，原文件及其 EXIF 位置信息会原样发出。建议仅发往仅自己可见的私有频道或机器人私聊。

</details>

---

<a id="build"></a>
## 自行构建

需要 JDK 17 与 Android SDK 34（Windows PowerShell 下将 `./gradlew` 替换为 `.\gradlew.bat`）：

```sh
./gradlew assembleDebug                                   # 调试预览包（.preview 隔离包名，可与正式版共存）
./gradlew assembleRelease                                 # 正式签名包（启用 R8 缩减与资源收缩）
./gradlew :app:minifyReleaseWithR8 :app:shrinkReleaseRes  # 免签名验证 R8 规则与资源收缩
python -B -m unittest discover -s qa -p "test_*.py" -v    # 本地 Python 与许可证单元测试
```

- **内置代理核心缓存**：构建时 `fetchMihomo` 任务会自动下载 mihomo `v1.19.35`（`arm64-v8a`）并校验 SHA-256；无法直连 GitHub 时可设置环境变量 `TGPHOTOLY_MIHOMO_GZ` 指向本机已下载的同一 `.gz` 文件（构建仍会核对校验值）。
- **正式包签名**：设置环境变量 `TGPHOTOLY_SIGNING_DIR`，指向仅放一个 `.p12` 证书和 `signing.properties`（含 `storePassword`、`keyAlias`、`keyPassword`，可选 `storeFile`）的本机目录。不要将签名材料放入仓库。

离线模拟器自动测试见 [qa/README.md](qa/README.md)，模块变更与验收记录见 [SYNC_BOARD.md](SYNC_BOARD.md)。

---

<a id="license"></a>
## 许可证

TgPhotoLy 当前版本采用 [GNU 通用公共许可证第 3 版（GPL-3.0）](LICENSE)。应用内可在「免责声明」查看许可说明，构建时将根目录的 `LICENSE` 原文随 APK 分发，文件位置为 `assets/licenses/LICENSE`。

项目从内置 mihomo 的版本起改用 GPL-3.0。历史版本的许可请查阅对应版本的 `LICENSE`。

第三方组件、图标、字体和离线城市数据保留各自的许可条款。详见下表、[字体许可](app/src/main/assets/font-licenses/)和[离线城市数据说明](app/src/main/assets/offline_cities_notice.txt)。

| 组件 | 用途 | 许可证 | 来源 |
|---|---|---|---|
| mihomo v1.19.35（安卓 arm64 官方发布版） | 内置代理核心 | GPL-3.0 | 源码：https://github.com/MetaCubeX/mihomo/tree/v1.19.35 ，构建时下载并核对 SHA-256 |
| AndroidX Media3 1.4.1 | 超限视频压缩 | Apache-2.0 | https://github.com/androidx/media |
| ZXing Android Embedded 4.3.0 | 扫码导入节点 | Apache-2.0 | https://github.com/journeyapps/zxing-android-embedded |
| TDLib v1.8.71（自行编译的安卓 arm64 版） | 增强通道（MTProxy、大文件） | BSL-1.0 | https://github.com/tdlib/td ，编译脚本见 [`tools/tdlib/build-tdlib-android.sh`](tools/tdlib/build-tdlib-android.sh) |
| OpenSSL 3.5.10（静态编入 TDLib） | TDLib 的加密库 | Apache-2.0 | https://github.com/openssl/openssl |
| Shizuku API 13.1.5 | 读取录音机受保护目录（需用户自行安装 Shizuku） | MIT | https://github.com/RikkaApps/Shizuku-API |
| Material Symbols（部分图标） | 设置页、高级功能页的列表图标与返回箭头 | Apache-2.0 | https://github.com/google/material-design-icons |
