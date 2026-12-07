<p align="center">
  <img src="docs/assets/logo-narutomaki.svg" width="108" alt="TgPhotoLy" />
</p>

<h1 align="center">TgPhotoLy</h1>

<p align="center">
  把 Android 手机的照片、视频与录音原样自动备份到你自己的 Telegram 频道、群或私聊。
</p>

<p align="center">
  <img src="https://img.shields.io/badge/Android-8.0%2B-5BCEFA?style=flat-square" alt="Android 8.0+" />
  <img src="https://img.shields.io/badge/Kotlin-Native_Views-6D5A92?style=flat-square" alt="Kotlin" />
  <img src="https://img.shields.io/badge/Network-Direct_to_Telegram-F5A9B8?style=flat-square" alt="Direct to Telegram" />
  <a href="LICENSE"><img src="https://img.shields.io/badge/License-Apache_2.0-5BCEFA?style=flat-square" alt="Apache 2.0" /></a>
</p>

<p align="center">
  <a href="#preview">界面预览</a> ·
  <a href="#features">功能说明</a> ·
  <a href="#privacy">隐私与安全</a> ·
  <a href="#quickstart">快速上手</a> ·
  <a href="#keepalive">后台保活</a> ·
  <a href="#faq">常见问题</a> ·
  <a href="#build">自行构建</a>
</p>

---

<a id="preview"></a>
## 界面预览

<table>
  <tr>
    <td align="center" width="33.3%">
      <img src="docs/assets/preview-flag-live.png" width="230" alt="蓝粉白主题仪表盘" />
      <br /><sub>蓝粉白 · 手机仪表盘</sub>
    </td>
    <td align="center" width="33.3%">
      <img src="docs/assets/preview-dark-live.png" width="230" alt="深色主题仪表盘" />
      <br /><sub>深色 · 手机仪表盘</sub>
    </td>
    <td align="center" width="33.3%">
      <img src="docs/assets/preview-bg-health.png" width="230" alt="后台运行诊断" />
      <br /><sub>后台运行诊断</sub>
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
| 实时双通道同步 | 窗口 1 监听相册（拍照、截屏、下载、其他目录），窗口 2 监听录音（电话、微信、QQ、系统录音机、其他音频），可发往不同会话。 |
| 历史补传 | 旧照片与视频按时间从旧到新补传，支持发往单一目标或按年份分流；旧录音可按来源勾选补传。支持随时暂停与断点续传。 |
| 原样送达与防重 | 以原文件发送，不压缩，保留拍摄时间、EXIF 及可确认时的城市/来源标注。收到 Telegram 回执才记为成功，断网或重启后不重发已确认项。 |
| 主题与开关状态 | 提供「蓝粉白」「浅色」「深色」三套主题，在「设置」中统一切换。主开关为鸣门卷图标：运行中呈粉红，暂停或待机呈晴蓝。 |
| 多端适配 | 手机与折叠屏合起（`<600dp`）使用底部导航与单列布局；折叠屏展开（`600–839dp`）与平板（`>=840dp`）自动切为左侧导航轨与双列布局。 |
| 小组件与常驻通知 | 提供 2×2、4×2 可缩放桌面小组件。前台服务使用常驻进度通知，在 Android 16+（API 36+）上请求系统实况更新胶囊（Promoted Ongoing）。 |

---

<a id="privacy"></a>
## 隐私与安全

- **无第三方服务器**：文件直接发往 `api.telegram.org`，不经过任何中转或统计服务。
- **令牌本地加密**：机器人令牌由 `AndroidKeyStore`（AES-GCM）加密保存，不写入日志、错误报告或系统云备份。
- **界面防泄漏**：禁用最近任务缩略图截屏与内容捕获；令牌明文展开时启用 `FLAG_SECURE`，切后台后清空内存明文缓存。
- **小组件防伪造**：桌面小组件的启停意图附带一次性 128-bit 随机校验码，拒绝外部应用伪造唤醒。
- **锁屏脱敏**：常驻通知默认设为 `VISIBILITY_PRIVATE`，锁屏界面不显示文件名与目标频道名。
- **原文件只读**：不修改、不移动、不删除本机原文件。

---

<a id="quickstart"></a>
## 快速上手

### 下载安装

在 [Releases](../../releases) 下载最新的 `TgPhotoLy-版本号.apk` 并安装（覆盖升级保留原有配置与记录）：

- 需要 Android 8.0（API 26）及以上。
- 版本号对应发布日期（如 `26.12.6` 表示 2026 年 12 月 6 日）。应用不自动检查更新，请自行查看 Releases。
- 每次发布附带 APK 的 SHA-256 校验值。

### 配置步骤

1. **创建机器人**：在 Telegram 打开 `@BotFather`（认准官方认证标记），发送 `/newbot` 按提示创建，复制返回的令牌。令牌等同密码，不要外传。
2. **准备接收会话**：
   - 频道：将机器人设为管理员并开启「发布消息」权限。
   - 群组：将机器人拉入目标群。
   - 私聊：打开机器人并点击「开始」。
3. **填写令牌**：打开应用，进入「设置 → 机器人令牌」，粘贴并保存。
4. **核验目标**：进入「设置 → 实时转发方向」，选择要监听的来源，填写接收目标（`@用户名`、`t.me` 链接或数字 ID），点击「核验」确认名称后保存。
5. **开始同步**：回到「实时」页，点击鸣门卷开关，按提示允许相册、录音与通知权限。状态切为「运行中」即开始自动发送新增文件。

补传旧文件请切换到「历史」页，分别配置「历史相册补传」与「历史录音补传」的令牌和接收目标后启动。同步日志、失败重试与待核对记录集中在「记录」页处理。

---

<a id="keepalive"></a>
## 后台保活

进入「设置 → 后台运行诊断」，应用会按本机品牌列出设置项并提供跳转入口：

| 品牌 / 系统 | 关键设置 |
|---|---|
| 小米 / 红米 / POCO（HyperOS / MIUI） | 电池策略设为「无限制」，允许「自启动」，最近任务锁定卡片。 |
| 华为（HarmonyOS / EMUI） | 应用启动管理关闭「自动管理」，手动开启自启动、关联启动与后台活动；电池优化设为「不允许」。 |
| 荣耀（MagicOS） | 应用启动管理改为手动并开启三项允许；电池优化设为「不允许」。 |
| OPPO / 一加 / 真我（ColorOS / OxygenOS） | 耗电管理开启「允许完全后台行为」与「允许应用自启动」。 |
| vivo / iQOO（OriginOS / FuntouchOS） | 后台耗电管理设为「允许后台高耗电」，权限管理开启「自启动」。 |
| 三星（One UI） | 电池设为「不受限制」，勿加入深度休眠列表。 |
| 魅族（Flyme） | 后台管理设为「保持后台运行」，允许自启动并关闭省电限制。 |
| 原生 Android / Pixel | 电池设为「不受限制」，保持「同步状态」通知渠道开启。 |

注：Android 16+ 支持系统标准实况更新胶囊；部分国产 ROM 的私有岛屿富模板仅对商店白名单开放，未获白名单时以标准常驻进度通知运行。

<details>
<summary><b>小米 / 红米录音目录授权（MIUI/sound_recorder）</b></summary>

<br />

小米、红米录音机默认把文件存在 `MIUI/sound_recorder`，系统媒体库看不到，应用会提示找不到录音：

1. 进入「历史 → 历史录音补传 → 录音文件夹」，点击「添加录音文件夹」。
2. 在系统选择器中进入 `MIUI/sound_recorder`，点击「使用此文件夹」并「允许」。

授权后，历史补传与实时录音均可只读扫描该目录及子目录；文件名包含「微信」「QQ」的录音会自动归入对应来源，可随时移除授权。

</details>

---

<a id="faq"></a>
## 常见问题

<details>
<summary><b>无法直连 api.telegram.org 怎么办？</b></summary>

<br />

- 开启系统 VPN；或
- 在「设置 → Telegram 网络」填写可信的 HTTP CONNECT 代理。

同一页面的「错误排查」可逐项检查网络连通性、令牌有效性与目标发帖权限。

</details>

<details>
<summary><b>出现「待核对发送」会重复发送吗？</b></summary>

<br />

文件已发出但网络中断、无法确认 Telegram 是否收到时，该条会记为「待核对发送」：

- 同一频道后续新文件仍按时间顺序继续发送；已拿到成功回执的文件不会重发。
- 在「记录 → 待核对」对照 Telegram 会话：确认已收到点「已收到」；确认未收到再点「允许重试」（延后补发的旧文件会出现在聊天末尾）。
- 文件正在写入时，相册通道会先短暂重试；录音通道的核对规则独立。

</details>

<details>
<summary><b>超过 50 MB 的录音、照片或视频如何处理？</b></summary>

<br />

Telegram Bot API 单文件上限为 50 MB：

- **超过 50 MB 的录音**：自动切片发送。将全部切片下载到电脑同一目录后执行合并脚本（Windows 将 `python3` 改为 `py -3`）：

```sh
python3 tools/join_recording_parts.py "任意一个分片的路径"
```

输出「校验通过」即完成无损还原。

- **超过 50 MB 的照片或视频**：在「设置 → 超限文件发送方式」中改为交给官方 Telegram 客户端手动发送。

</details>

<details>
<summary><b>照片中的位置信息（EXIF）会保留吗？</b></summary>

<br />

会原样发出。请仅转发至仅自己可见的私有频道或机器人私聊。

</details>

---

<a id="build"></a>
## 自行构建

需要 JDK 17 与 Android SDK 34：

```sh
./gradlew assembleDebug                      # 调试包（.preview 隔离包名，可与正式版共存）
./gradlew assembleRelease                    # 正式签名包
python -m unittest discover -s qa -p "test_*.py"  # 本地 Python 单元测试
```

正式包签名需设置环境变量 `TGPHOTOLY_SIGNING_DIR`，指向仅存放单个 `.p12` 证书与 `signing.properties`（含 `storePassword`、`keyAlias`、`keyPassword`）的本机目录。不要将签名材料放入仓库。

离线模拟器自动测试见 [qa/README.md](qa/README.md)，模块变更记录见 [SYNC_BOARD.md](SYNC_BOARD.md)。

---

## 许可证

源码采用 [Apache License 2.0](LICENSE)。内置字体与离线城市数据许可见 [`app/src/main/assets/font-licenses/`](app/src/main/assets/font-licenses) 与 [`app/src/main/assets/offline_cities_notice.txt`](app/src/main/assets/offline_cities_notice.txt)。
