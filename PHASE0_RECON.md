# CarWithin Phase 0 只读架构与协议侦察报告

> **评估目标**：为后续适配「小米 15（HyperOS）+ 25 款五羊本田 NWG150 仪表」提供基于真实源码与文档的工程决策依据。  
> **分析原则**：严格只读分析，所有结论均溯源至仓库真实源码、文档与 Git 历史；未在仓库中找到或未经实车验证的事实统一归入第 5 节「未知与待实车确认清单」。

---

## 1. 仓库版本与目录总览

### 1.1 版本基线与重要分支差异

| 项目 | 真实记录 |
| --- | --- |
| 仓库地址 | `https://github.com/xmz28/CarWithin.git` |
| 本地克隆路径 | `d:\gemini工程\CarWithin` |
| 当前检出分支 | `main`（干净工作区，未做任何修改或新建分支） |
| 最新 `main` Commit | `967a048bd348542b6f7eccfdcf91a3e975ba5d7e` |
| 最新 Commit 日期 | `2026-12-02 15:23:46 +0800` |
| 最新 Commit 摘要 | `合并九号 4.3 寸低延迟发帧及车辆设置文案（#149）` |
| 开源许可 | 整体组合按 `AGPL-3.0-only`（含 `GPL-3.0-or-later`、`Apache-2.0`、`MIT`、`BSD-2-Clause` 组件） |

> **关键发现（`main` 与 `android-v1.0.7` 代码分叉）**：
> - `main` 分支下的 `android/README.md` 已被更新至 1.0.7 说明（提交 `ccede51`），但 `main` 分支下的 `android/` **源码仍停留在 1.0.0**（`android/app/build.gradle.kts` 中 `versionCode = 2`、`versionName = "1.0.0"`）。
> - 公开的 Android 1.0.7 APK 对应源码位于**尚未合并进 `main` 的独立标签 `android-v1.0.7`**（提交 `7a871cf5541b8dbbb03f260cc1754fdbb0434ff7`，日期 `2026-12-01 18:05:58 +0800`，`versionCode = 3`、`versionName = "1.0.7"`）。该标签相比 `main` 增加了九号 4.3 寸 BLE 配对唤醒（`NinebotVehicleBle.kt`、`NinebotBleProtocol.kt`）、RTCP 有效回应门控与 4 秒失联停发（`NinebotJpegHeartbeat.java`）、按仪表自定义四边留白（`OutputDisplayArea.kt`）及 UI 对齐，**未新增其他摩托车仪表协议**。
> - 远端另有一个未合并的 iOS 实验分支 `origin/codex/ios-kove-zeeho-20261202`（含提交 `76c6a2e`，新增凯越 450RR 曼岛Ⅱ H.264 实验档）。

### 1.2 顶层目录总览

| 目录 / 文件 | 职责与核心内容 |
| --- | --- |
| `android/` | 独立 Gradle Android 工程（Kotlin + Java，Jetpack Compose），实现「本机 CarLife 接收 + Wi-Fi Direct 仪表投屏」，当前仅含 5 款仪表预设 |
| `App/` | iOS 主应用（Swift + 少量 ObjC/C），包含本机 CarPlay 虚拟配件桥接、PiP/静音后台保活、局域网浏览器推流、无线 CarLife 输出、AirPlay 实验输出，以及**全部 32 个两轮/摩托仪表 Profile 与 7 大仪表协议栈** |
| `Sources/TDSCarKitCore/` | Swift Package（`Package.swift`，iOS 16+ / macOS 13+），承载 CarPlay 底层协议（RTSP/PairSetup/MFiSAP/iAP2/OPACK/ScreenStream/AudioStream）、多品牌 BMS 只读协议及九号 BLE `V2Crypto` |
| `Sources/CTDSCarKitCrypto/` | C 加密胶水层与 `micro-ecc`（secp256k1） |
| `Legacy62Original/` | 冻结的 v1.0.3 极核 6.2 寸原始实现快照与适配器清单（防回归） |
| `docs/` | 车型适配记录（含 `ns125la-adaptation.md`、`摩托车协议适配调研-20261126.md`、`凯越仪表实验测试.md`、`首驱仪表适配-20261127.md`、`车型适配整合.md` 等）与本地化快照 |
| `Tests/` & `Tools/` | Swift 单元测试与协议仿真冒烟测试脚本（覆盖 PXC/台铃/极核/春风/本田/九号/首驱/Yunmo/Erya/ThinkerRide） |

---

## 2. `android/` 端核心架构与采集/编码/保活链路

### 2.1 构建方式、语言、SDK 与依赖

依据 `android/build.gradle.kts`、`android/app/build.gradle.kts`、`android/gradle/libs.versions.toml`、`android/gradle/wrapper/gradle-wrapper.properties` 与 `android/gradle/gradle-daemon-jvm.properties`：

- **构建方式**：Gradle `9.4.1`（Wrapper），Kotlin DSL，AGP `9.2.1`，Gradle Daemon Toolchain 要求 **JDK 21**，Java 编译级别 `JavaVersion.VERSION_17`。
- **开发语言**：**Kotlin `2.2.10` + Java 混合**（UI/Service/更新及 1.0.7 BLE 使用 Kotlin；CarLife 协议栈、解码器、P2P 控制、编码会话、仪表协议均使用 Java）。
- **SDK 与包名**：
  - `applicationId = "com.xmz28.carwithin"`，`namespace = "com.example.carwithin"`
  - `compileSdk = 37`（`release(37)`），`minSdk = 26`（Android 8.0），`targetSdk = 36`
  - Release 未开启 R8/混淆压缩（`optimization { enable = false }`）。
- **核心依赖库**：极简零第三方网络/音视频库架构，仅依赖 `androidx.core:core-ktx (1.19.1)`、`androidx.lifecycle:lifecycle-runtime-ktx (2.11.0)`、`androidx.activity:activity-compose (1.13.0)` 及 Jetpack Compose BOM `2026.02.01`（`material3`、`ui`、`animation`、`material-icons-core 1.7.8`）。所有 Socket、Wi-Fi Direct、BLE、MediaCodec、EGL/OpenGL ES 2.0、RSA/AES、JSON 均直接调用 Android 系统 SDK；CarLife Protobuf 与 KCP 均为内嵌手写 Java 实现（`CarLifeLink.java`、`Kcp.java`）。

### 2.2 画面来源机制（关键限制）

**结论**：`android/` 端**没有** `MediaProjection` 录屏、**没有** `VirtualDisplay` 虚拟屏、**没有**内置 `WebView`。当前唯一实时画面来源为 **本机 CarLife 2.0 车机端模拟**，辅以排查用动态测试图（`TestPattern.java`）。

- **CarLife 协议接入（`android/app/src/main/java/com/example/carwithin/vendor/carlife/CarLifeLink.java`）**：
  - 移植自开源项目 `CarNine`（Apache-2.0），作为 CarLife 车机端（HU）主动连接本机回环地址 `127.0.0.1` 的 **7 个 TCP 端口**：`CMD 7240`、`VIDEO 8240`、`MEDIA 9240`、`TTS 9241`、`VR 9242`、`TOUCH 9340`、`DATA 9440`。
  - 完整执行 CarLife 2.0 握手：版本协商（`4.0`）→ 接收手机信息 → 发送随机挑战校验 `MD5("CARLIFE" + brand + model + sdk + challenge)` → 声明 `CONTENT_ENCRYPTION` → 生成 RSA-2048 公钥换取 AES 会话密钥（后续 CMD/TOUCH/VIDEO 载荷均走 `AES/ECB/PKCS5Padding`）→ 发送 `MSG_VIDEO_INIT`（默认请求 `848×480 @ 20/25/30 FPS`，定义于 `InstrumentOutput.kt:104-106` 与 `ProjectionService.kt:317`）→ 发送 `MSG_VIDEO_START` 接收 H.264 Annex-B 视频帧。
  - 音频通道（MEDIA/TTS/VR/DATA）仅读取丢弃，不转发音频；手机预览页 `PreviewView`（`MainActivity.kt:639-704`）捕获触摸经 `TOUCH 9340` 回传给 CarLife。
- **对小米 15 的直接约束**：
  - `android/app/src/main/AndroidManifest.xml:15-18` 的 `<queries>` 与 `MainActivity.kt:575-585`（`openCarPlus()`）**硬编码了 OPPO Car+ 包名 `com.oplus.ocar`（及 `com.oplus.ocar.CarlifeActivity`、`com.baidu.carlife.oppo`）**。
  - 代码中**不存在任何小米 CarWith 的唤起、适配或协议兼容逻辑**。`CarLifeLink` 虽然在网络层只连 `127.0.0.1:7240..9440`，但小米 15（HyperOS）的 CarWith 是否在 `127.0.0.1` 暴露标准 CarLife 2.0 七端口及相同的 MD5/RSA/AES 握手，仓库内无任何验证记录。

### 2.3 视频解码、二次重编码与推流管线

当前 Android 端采用**双解码 + 二次重编码**管线，**尚未实现 H.264 直传（passthrough）**：

```text
[127.0.0.1:8240 CarLife H.264]
   │  (CarLifeLink 解密 → Avc.annexB() 规范化)
   ▼
ProjectionService.CarLifeSession.onVideoFrame()
   ├──► [本地预览路] SurfaceAvcDecoder (MediaCodec 硬解直出 SurfaceView)
   └──► [仪表输出路] vendor/media/H264Decoder
           │  同步 MediaCodec 输出 YUV420 Image → CPU 逐像素 BT.601 YUV→ARGB_8888 Bitmap
           ▼
        VideoPreview.update() (再拷贝一次 ARGB_8888 Bitmap；1.0.7 支持 OutputDisplayArea 边距裁剪)
           ▼
        MirrorSession.run() 发送线程 (FramePacing 节拍控制 → Canvas 绘制缩放至目标分辨率 Bitmap)
           ├──► [H.264 仪表] GpuEncoderSurface (EGL14/GLES2 纹理上传 → MediaCodec Surface 硬编)
           │      └─ 初始化失败时回退 COLOR_FormatYUV420Flexible + CPU writeYuv()
           │      └─ 封包发送: NinebotProtocol (UDP 5012) / Kcp (UDP 5012) / TailingConnection.sendAvc (TCP 10920)
           └──► [JPEG 仪表] Bitmap.compress(JPEG, quality=80)
                  └─ 封包发送: NinebotJpegProtocol (UDP 5012) / TailingConnection.send (TCP 10920)
```

- **H.264 硬编参数配置位置与默认值**：
  - **Profile 预设定义**：`android/app/src/main/java/com/example/carwithin/StreamProfile.java`
    - 九号 5 寸（`defaults()`）：`848×480`、`20 FPS`（可在「设置 → 画面帧率」切换 `20 / 25 / 30 FPS`，位于 `ProjectionService.kt:66, 123-127, 200-203`）、`2000 kbps`、`Scale.FIT`
    - 九号 7 寸（`sevenInch()`）：`1024×600`、`25 FPS`、`2000 kbps`、`Transport.KCP`
    - 极核 6.2 寸（`zeeho62()`）：`1024×480`、`25 FPS`、`2500 kbps`、`Transport.ZEEHO_TCP`（构造函数强制校验 `1024×480 H.264`）
  - **MediaCodec 编码器参数**：`android/app/src/main/java/com/example/carwithin/MirrorSession.java:79-106, 152-200`
    - MIME：`video/avc`；Profile 固定 `AVCProfileBaseline`；Level 由 `StreamProfile.avcLevel()` 按宏块与帧率自动选择 `AVCLevel3 / 31 / 4`
    - `KEY_COLOR_FORMAT`：优先 `COLOR_FormatSurface`（经 `GpuEncoderSurface.java`），失败回退 `COLOR_FormatYUV420Flexible`
    - `KEY_I_FRAME_INTERVAL = 1`（1 秒）；此外发送循环**每 500 ms 主动发送 `PARAMETER_KEY_REQUEST_SYNC_FRAME`**（`MirrorSession.java:142, 153`）
    - 低延迟/无 B 帧：`KEY_PRIORITY = 0`、`KEY_LATENCY = 1`、`KEY_MAX_B_FRAMES = 0`（API 29+）
    - SPS/PPS 兜底：输出关键帧若缺少 NAL 7/8，自动前置拼接 `csd`（`MirrorSession.java:197-198`）
  - **帧率与发帧节拍**：`android/app/src/main/java/com/example/carwithin/FramePacing.java`（动态补偿耗时；`inFlight.size() < 2` 背压；静止画面间隔 `max(100ms, 2 × interval)` 补帧）。

### 2.4 网络连接层与锁屏/熄屏保活现状

- **网络链路强绑定 Wi-Fi Direct（P2P）**：
  - `android/app/src/main/java/com/example/carwithin/P2pController.java` 是当前安卓端**唯一**的仪表建连入口，使用系统 `WifiP2pManager`（`WpsInfo.PBC`，`groupOwnerIntent = 0`，要求仪表为 Group Owner，且通过 `DeviceCatalog.java` 按设备名前缀过滤：`DIRECT-9c4h*` / `DIRECT-[A-Za-z0-9]{8}` / `ZEEHO-*` / `TL-DASH-*`）。
  - 获取 P2P 接口 `Route(target, iface, local, remote, network)` 后，UDP/TCP Socket 绑定到 `route.network()` 与 `route.local()`。
  - **重要缺口**：安卓端**完全没有**类似 iOS 的普通 Wi-Fi（手机连接仪表 SoftAP 热点后按当前 Wi-Fi 网卡 IPv4 与网关 `.1`/指定 IP 直连）路径。
- **锁屏/熄屏保活**：
  - 仅在 `ProjectionService.kt:278-301` 启动了一个 `foregroundServiceType="specialUse"` 的前台服务（`START_NOT_STICKY`，常驻通知，无音频/媒体播放类型声明）。
  - 全目录检索确认：**无** `PowerManager.WakeLock`、**无** `WifiManager.WifiLock`、**无** `FLAG_KEEP_SCREEN_ON`、**无**电池优化白名单引导、**无** PiP/静音保活（iOS 端专门实现了 `App/BackgroundKeepAlive.swift` 静音音频保活与看门狗，安卓端未移植对等机制）。
  - 熄屏/切后台导致 `PreviewView.surfaceDestroyed()` 时，仅解绑预览解码器 `SurfaceAvcDecoder`，不会主动终止 `H264Decoder` 与 `MirrorSession`，但缺乏系统休眠/Doze/车联组件熄屏停流防护。

### 2.5 安卓端已实现输出目标清单

`InstrumentOutput.kt` 的 `InstrumentModel` 枚举共包含 **5 款仪表**（`main` 与 `android-v1.0.7` 型号清单一致；无浏览器、无 AirPlay、无无线 CarLife 输出）：

| 枚举项 | 仪表名称 | 传输与编码 | 分辨率 / 帧率 / 码率 | 仓库标注验证状态 |
| --- | --- | --- | --- | --- |
| `NINEBOT_FIVE` | 九号 5 寸 | UDP 5012/5013 · H.264 自定义 RTP | `848×480` · 20/25/30 FPS · 2 Mbps | 已验证（OPPO PHB110 + KZ110） |
| `NINEBOT_JPEG` | 九号 4.3 寸 | UDP 5012/5013 · JPEG 自定义 RTP（1.0.7 含 BLE 配对唤醒） | `480×272` · 10 FPS · JPEG Q80 | 已验证（1.0.7，Redmi K30 5G + 实车） |
| `NINEBOT_SEVEN` | 九号 7 寸（实验） | KCP/UDP 5012 + RTCP 5013 · H.264 自定义 RTP | `1024×600` · 25 FPS · 2 Mbps | 实验，待实车验证 |
| `TAILING` | 台铃 4.3 寸 | PXC TCP 10930 + 10922/10921/10920 · JPEG | `480×272` · 20 FPS · JPEG Q80 | 协议已接入，待 CarWithin 真机验证 |
| `ZEEHO` | 极核 6.2 寸 | PXC TCP 10930 + 10922/10921/10920 · H.264 | `1024×480` · 25 FPS · 2.5 Mbps | 协议已接入，待 CarWithin 真机验证 |

---

## 3. 已适配摩托车仪表协议对比表（iOS vs Android）

对照 `App/ReceiverViewController.swift`（`HeadUnitOutput` 共 35 项输出，其中 32 项为两轮/摩托仪表）、`App/MotorcycleProfile.swift` 及各协议源码，仓库共包含 **7 大协议族（含 PXC 三个独立实现分支）**：

| 协议族 & 代表车型 | 平台实现 | 连接方式与发现机制 | 握手、控制信令、心跳与校验/加密 | 视频流封装格式与典型规格 | 仓库实车验证记录 |
| --- | --- | --- | --- | --- | --- |
| **1. 九号 RTP/UDP（含 KCP & BLE）**<br>九号 4.3 寸 / 5 寸 / 7 寸 | **Android + iOS** | **Android**：Wi-Fi Direct P2P（`DIRECT-9c4h*` / 7 寸 `DIRECT-8位`）；1.0.7 增 BLE 唤醒<br>**iOS**：加入仪表 Wi-Fi，默认 IP（5/7 寸 `192.168.1.1`，4.3 寸 `192.168.169.1`）；4.3 寸支持 BLE 配对唤醒（UART `6E400001/02/03`，`V2Crypto` AES） | **UDP 5013** 控制/心跳（无 TCP）：<br>- 5/7 寸发 20B 私有 RTCP（`85 cc 00 04 ...`），收 20B/24B 回包；7 寸从 24B 回包末尾 4B LE 提取 KCP `conv`。<br>- 4.3 寸发 16B 心跳（`85 cc 00 03 ... "mpv"`），**须收到有效回包才发帧，失联 4s 停发**。<br>- 停止发 `80 cb 00 00`（4.3 寸发 SR+BYE `"jlibrtp says bye bye!"`）。<br>- 视频面无加密；BLE 配对认证有 `V2Crypto` 加密。 | **UDP 5012**：<br>- 5 寸：20B 自定义 RTP 头（`0x90`, PT `0x20`, Marker, seq, ts, flags）+ H.264 Annex-B（1380B 分片），`848×480 @ 20–30 FPS`。<br>- 7 寸：同上 RTP 经 **KCP**（MTU 1400, nodelay）发送，`1024×600 @ 25 FPS`。<br>- 4.3 寸：20B 自定义 RTP 头 + 完整 JPEG（1400B 分片），`480×272 @ 10 FPS`。 | 5 寸（双端已验）、4.3 寸（双端已验）、7 寸（iOS 实车已验，Android 待验） |
| **2a. 台铃 / 极核 PXC（经典 & 新代）**<br>台铃 4.3 寸（`TL-DASH-V2`）；极核 6.2 寸（含 AE6 1024×484）、SE+ 5/5.5 寸、AE2 Pro 5 寸、AE4i Pro+ 6.2 寸、AE5i Pro 6.2 寸 | **Android**（仅台铃 4.3 & 极核 6.2）<br>**iOS**（全系列 6 档） | **Android**：Wi-Fi Direct P2P（`TL-DASH-*` / `ZEEHO-*`）<br>**iOS**：加入仪表 Wi-Fi；台铃默认 `192.168.1.1`；极核支持**子网 `/24` 单播 TCP 10930 并发扫描**（`TailingDiscovery.swift`，无 mDNS） | **手机监听三 TCP 端口，主动连仪表 `10930` 发 `0x70000010` 探测**：<br>- 监听端口：**iOS 为 10922(控制)/10711(媒体)/10710(视频)**；**Android 为 10922/10921/10920**。<br>- 控制帧：16B LE 头 `[cmd][len][cmd^len][id]` + UTF-8 JSON；媒体帧：8B LE 头 `[u16 cmd][u16 len][u32 token]`。<br>- **RSA 身份校验**：`0x10010` 收 `HUID` 后，手机用本地 RSA（iOS 2048 / Android 1024）以 `PKCS1v15Raw` 签 `HUID` 返回 `pubkey`(X.509)+`encryptedHUID`；媒体 `0x10` 校验仪表回显签名。<br>- 心跳：`0x70000000`（1–2s 周期）；极核 `0x20590 {"control":1/0}` 启停；SE+ 额外对 5 个 MotoPlay 扩展通知回 `cmd+1`。 | **仪表逐帧拉取**（视频端口发 8B `0x72` 请求）：<br>- 台铃：`[4B LE len][JPEG]`，`480×272 @ 20 FPS`。<br>- 极核：**首帧前置 8B 全零** + `[4B LE len][H.264 Annex-B]`；6.2 寸 `1024×480(或484)@25`，SE+ 协商至 `1600×770`（支持实验直传/60FPS），AE4i `2048×968`，AE5i `1024×600`。 | 台铃/极核 6.2/SE+/AE2/AE4i/AE5i 均在 iOS 有实车出画记录；Android 端待真机验证 |
| **2b. 亿连 / CarbitLink 通用 PXC**<br>春风 5/6.2/700MT/800MT/675SRR、贝纳利 TRK、无极 DS800X、升仕 368/703、钱江 SRT550、**新大洲本田 NS150LA / NS125LA / NS150GX（25款）**、赛科龙 RT150E | **仅 iOS**（`PxcConnection.swift` + `CfmotoOutput.swift`） | 加入仪表热点；支持 **mDNS `_EasyConn._tcp.`**（读取 IP/端口/`packagename` TXT，支持二维码导入 `EasyConnInstrumentQR`）或直接回退网关 `.1` / 手动 IP（如 NS125LA `192.168.13.1`、NS150GX `192.168.49.1`）。NS150LA/GX 跳过 mDNS 周期重发 10930 唤醒探测。 | **手机监听 TCP `10922`(控制) / `10921`(媒体) / `10920`(视频)**，先连仪表 `10930`（或 mDNS 端口）发 `0x70000010`（含特定 `packageName`，如本田 `com.sundirohonda.app`、赛科龙 `net.easyconn.carman.easyride`）→ 仪表回 `0x70000011 {"status":true}` 后反连三端口。<br>- 控制/媒体帧头同 PXC（16B XOR 头 + 8B 辅助头）；同样做 RSA 签名 `HUID`（NS150LA 单独用 RSA-1024 `NS150LAIdentity`，其余用 RSA-2048）。<br>- 含 `0x103e0` SN 校验（回 `0x201c0 {"isOk":true}`）、`0x10450` 时间同步（**本田不回会停摆**）、`0x70000000` 心跳。<br>- 变体差异：NS125LA/赛科龙在 `0x10` 媒体配置回 `encoder=3` 后须在 10922 P2C 通道推 `0x201d0 SWITCH_FRONT`；NS150LA/GX 对每次 `0x72` 必须回应长度（无帧回 4B 零）。 | **TCP 10920 逐帧拉取**（`0x72`）：<br>- **无 8B 首帧零前缀**，直接发送 `[4B LE len][H.264 Annex-B]`（空帧 `00 00 00 00`）。<br>- 尺寸/帧率由仪表 `0x10` 上报协商并偶数对齐：春风 5 寸 `800×386@25`、6.2 寸 `1024×516@30`、NS125LA `800×480@24`、NS150LA `448×384`、NS150GX `800×350@30`、赛科龙 `480×720@24` 竖屏。 | **NS125LA / NS150LA / NS150GX（25款）**、春风 5 寸、赛科龙等均有贡献者实车出画记录；其余 MOTO-HUB 移植款待实车验证 |
| **2c. 首驱 PXC JPEG 变体**<br>首驱 480×208（`fcm362k`） | **仅 iOS**（`ShouquConnection.swift`） | 加入仪表热点 `DIRECT-WJMT_`，IP 留空推算同网段 `.1` | 手机监听 **TCP `10922`(控制) / `10711`(视图) / `10710`(图像)**，主动连 `10930` 发 `0x70000010`（`packageName="com.skymotor.wujie"`, `phoneType="iOS"`）。<br>- 16B A型头（XOR 校验、回显 seq）+ 8B B型头；RSA-2048 签 `HUID` 并在 10711 `0x10` 原样回显前 4B + 验签；`0x60` 校验 JSON 视区 `480×208`；1s 周期主动发 `0x70000000` 心跳；启动按序推送 `0x204c0/20490/20020/20210/201e0/200e0`。 | **TCP 10710 `0x72` 轮询**：<br>- `[4B LE len][Baseline JPEG ≤ 40 KiB]`（质量 0.65→0.2 阶梯压缩），无新帧或静态重复帧回 `00 00 00 00`。<br>- `480×208`，目标 `5 FPS`。 | iOS 端一台实车已确认出画 |
| **3. Yunmo 协议**<br>凯越 625X、摩托莫里尼 X-Cape 1200 | **仅 iOS**（`YunmoConnection.swift`，移植自 MOTO-HUB） | 加入仪表热点（如 `KY_ADV_*`），默认固定 IP **`192.168.4.1`**，无自动发现 | **手机主动连仪表单 TCP 端口 `8200`**。<br>- 二进制帧：`FE FE FE FE` + `u8 cmd` + `u16 BE len` + `u8 (lenHi+lenLo)` + `payload` + `u8 累加和校验`；**无加密**。<br>- 握手：`0xB0 [01 00 01]` 查尺寸、`0xA0 [06]` 切地图显示模式；收 `0x32/0x33` 尺寸与 `0xA0` ACK；退出发 `0xA0 [02]` 与 `0xA0 [05]`；625X 容忍 513B 零校验 `0x41` 辅助帧。<br>- 6s ACK 超时，无独立加密认证。 | **同 TCP 8200 复用**：<br>- `cmd=0x1D`，40B 自定义头（`FE×4 + 1D` + 32B 对齐块数 + 4B LE 长度 + 2B LE 校验和 + 4B LE 帧 ID）+ **JPEG** + 32B 对齐零填充。<br>- 滑动窗口=2 按仪表 ACK 限流；625X 实车 `640×480` 目标 `10 FPS`。 | 凯越 625X 已实车验收出画；X-Cape 1200 待实车验证 |
| **4. Erya 协议（JPEG）**<br>凯越仪表（实验） | **仅 iOS**（`EryaConnection.swift`） | 加入仪表热点，手动填 IP/端口或回退网段 `.1`，无自动发现 | **手机主动连仪表双 TCP 端口**：控制默认 **`11113`**，画面默认 **`11111`**（可改）。<br>- 控制帧：`45 59 ("EY")` + `u32 BE jsonLen` + `u32 BE extraLen` + 明文 JSON（无加密）。<br>- 画面帧：`AA BB CC` + `u8 func` + 4B 零 + `u32 LE len` + payload。<br>- 握手：画面口发 `func=4`（小端短边/长边）→ 仪表回 13B `OK` 帧（含宽/高/编码，仅接受 `420`）；流控依赖 `func=0x0f` JSON `{"ack":...}` 单帧许可，12s 心跳/ACK 超时；退出发 `func=5`。 | **TCP 11111**（`func=7`）：<br>- `AA BB CC 07 00 00 00 00` + `u32 LE (4+jpegLen)` + `[4B LE 毫秒时间戳][JPEG]`。<br>- 尺寸由 `OK` 帧协商，目标上限 `10 FPS`。 | 实验档，尚无实车出画记录 |
| **5. ZxMoto 协议（Erya H.264 变体）**<br>张雪 500RR（25 款 / 26 款） | **仅 iOS**（`ZxMotoOutput.swift`） | 加入仪表热点；预设 IP：25 款 `192.168.13.1`、26 款 `192.168.21.1`，无自动发现 | **与 Erya 同源，手机主动连仪表双 TCP 端口**：消息 **`11113`**（`EY` 帧发 `{"fun":"time",...}` 与 `{"type":"1","fun":"activate"}`）+ 视频 **`11111`**（`AA BB CC` 帧）。<br>- 握手：视频口发 `func=4` → 仪表回 13B `OK` 帧（含宽/高/fps/kbps）；之后每 2s 发 `func=6`（宽/高）；收 `func=15` JSON 心跳（12s 超时），无加密；退出发 `func=5`。 | **TCP 11111**（`func=0`）：<br>- `AA BB CC 00 00 00 00 00` + `u32 LE (4+len)` + `[4B LE 毫秒时间戳][H.264 Annex-B]`（SPS/PPS 单独发包；支持直通模式）。<br>- 默认 `800×400 @ 30 FPS / 4 Mbps`（以 `OK` 帧为准）。 | 实验档，待实车复测 |
| **6. ThinkerRide 协议**<br>凯越 450 Rally、凯越 800X | **仅 iOS**（`ThinkerRideConnection.swift` + `ThinkerRideBLE.swift`，移植自 MOTO-HUB） | 加入仪表热点 + **强制 BLE 配对与投屏唤醒**（BLE 服务 `0000e0ff-3c17-d293-8e48-14fe2e4da212`，写 `FFE1` / 通知 `FFE2`；450 用 `byteCat` 分片封装+校验，800X 裸 JSON；5s BLE 心跳） | **手机监听三 TCP 端口 `17818`(控制) / `15457`(保活) / `15456`(视频)** 等仪表反连。<br>- 17818 控制帧：`EE FD + u32 BE len + 明文 JSON + FF`，先查 `TUC` 激活状态（未激活报错）→ 发固定二进制 `handshake` + `INSIDENAVI` 查询；心跳 `02 01 00 00 00 00`。<br>- 15457 每 0.2s 发 6B keepalive；无加密（依赖官方激活状态）。 | **TCP 15456**：<br>- 建连先发 69B 固定视频头（含 `"android"` 标识与 BE 宽/高），每 2s 插发 6B keepalive；<br>- 随后直接连续写入**裸 H.264 Annex-B** 码流（450: `1280×640@30`，800X: `600×1024@30`）。 | 仅模拟测试，待实车验证 |

> **全局检索结论（本田 / 五羊本田 / NWG150 / 亿连 / 智行 / CarWith）**：
> 1. **未命中项**：全仓库代码、文档与全部 Git 历史中**均未出现** `NWG150`、`五羊本田`、`wuyang`、`智行`、`RoadSync`、`WiBox` 以及小米 `CarWith` / `HyperOS` / `MIUI` 适配代码。
> 2. **已命中项（本田 & 亿连）**：iOS 端已适配 **3 款新大洲本田（Sundiro Honda）** 车型（`ns150la`、`sundiroNS125LA`、`ns150gx25`）并均有贡献者实车出画记录，三者**全部采用亿连 CarbitLink / EasyConnection（PXC）协议**（`App/PxcConnection.swift`、`docs/ns125la-adaptation.md`、`THIRD_PARTY_NOTICES.txt:123-137`，其中 NS125LA 协议资料引用了 `zs1211/ns125la-carwith` 公开文档）。仓库中 `App/CarLinkRelay.swift` 为 OpenXPlay `oxp-clink` 中继，与小米 CarWith/CarLink 无关。
> 3. **边界声明**：新大洲本田与五羊本田分属不同合资体系，新大洲本田使用亿连 PXC **不能**直接推断五羊本田 NWG150 必然使用同款协议；后者必须以实车抓包与官方 App 分析为准。

---

## 4. 协议扩展难度评估（面向「小米 15 + NWG150」Android 适配）

在 `android/` 现有代码基础上新增一款未知摩托车仪表（如 NWG150），实际工作量由**两部分**组成：**（A）仪表协议接入本身**，以及**（B）安卓端现有底座改造**（因当前 `android/` 强耦合于 OPPO Car+ 与 Wi-Fi Direct）。

### 4.1 底座前置改造（无论 NWG150 用什么协议，大概率都需改动）

| 改造点 | 涉及模块（`android/app/src/main/java/com/example/carwithin/`） | 难度 | 说明 |
| --- | --- | --- | --- |
| **1. 解耦 Wi-Fi Direct，支持普通 Wi-Fi 热点直连** | `P2pController.java`、`ProjectionService.kt`、`MainActivity.kt`、`AndroidManifest.xml` | **中（关键）** | 当前 `MirrorSession` 与 `TailingConnection` 强依赖 `P2pController.Route`。若 NWG150 为普通 SoftAP 热点（或需要 mDNS `_EasyConn._tcp.` / 网关 `.1` 直连），需抽象通用的 `NetworkRoute`（兼容 `WifiP2pManager` 与普通 Wi-Fi `ConnectivityManager.getAllNetworks()` / `NetworkInterface` 网关路由），并允许手动输入 IP 或 mDNS 发现。 |
| **2. 解决小米 15 画面来源（脱离 OPPO Car+ 硬编码）** | `MainActivity.kt`（`openCarPlus`）、`AndroidManifest.xml`（`<queries>`）、`ProjectionService.kt`、及可能新增的采集类 | **中～高（核心风险）** | 路线 ①（低成本，待实测）：若小米 15 车联/CarWith 可在本机 `127.0.0.1:7240..9440` 启动标准 CarLife 2.0，仅需修改包名唤起并验证握手细节；<br>路线 ②（高通用，改造成本高）：若小米 CarWith 不走本机 CarLife 2.0，则需新增 `MediaProjection` + `VirtualDisplay`（或独立导航画面源）替代 `CarLifeSession`，同时要处理 Android 14/15/16 录屏前台服务权限（`FOREGROUND_SERVICE_MEDIA_PROJECTION`）与锁屏黑屏问题。 |
| **3. 锁屏保活与编码性能** | `ProjectionService.kt`、`H264Decoder.java`、`VideoPreview.kt`、`MirrorSession.java` | **低～中** | 补齐 `PARTIAL_WAKE_LOCK` / `WifiLock` 及引导关闭 HyperOS 省电限制；如仪表接受直传或需降发热，可将「`H264Decoder` CPU YUV→ARGB→Bitmap→GL 上传→重编码」改造为 `SurfaceTexture` 零拷贝渲染到 `MediaCodec` 输入 Surface 或条件 H.264 直传。 |
| **4. 同步代码基线** | Git 基线选择 | **低** | 开发前需先明确基于 `main` 还是合入 `android-v1.0.7`（后者已有 `OutputDisplayArea` 自定义边距与 BLE 框架，更适合作为安卓起点）。 |

### 4.2 新增仪表协议本身的改动范围与难度分级

| 场景假设（取决于实车抓包结果） | 需要新增 / 修改的 Android 模块 | 难度评级 | 具体改动点 |
| --- | --- | --- | --- |
| **场景 A：NWG150 属于亿连 CarbitLink / PXC 族**（类似新大洲本田 NS125LA/150LA/150GX 或春风/赛科龙） | `InstrumentOutput.kt`、`StreamProfile.java`、`DeviceCatalog.java`、`MirrorSession.java`、`TailingConnection.java`（或独立移植 iOS `PxcConnection.swift` 为 `PxcConnection.java`） | **低～中** | 安卓端已有 `TailingConnection.java` + `TailingProtocol.java` 基础（10930 探测 + 10922/10921/10920 监听 + RSA-1024），但目前写死了极核 6.2/台铃逻辑（如强校验 `1024×480`、强制首帧 8B 零前缀、缺 `0x103e0` SN 校验 / `0x201d0 SWITCH_FRONT` / 动态尺寸协商 / 空帧回复）。将 iOS `PxcConnection.swift` 的状态机与变体开关直接翻译为 Java/Kotlin 即可复用 80% 以上能力。 |
| **场景 B：NWG150 属于仓库 iOS 端已有但 Android 未移植的协议**（Erya / ZxMoto / Yunmo / ThinkerRide） | 新增对应 `*Protocol.java` + `*Connection.java`，并在 `StreamProfile.Transport`、`InstrumentModel`、`MirrorSession.run()`、`ProjectionService` 中接入路由 | **中** | 协议字节格式已在 `App/` 目录完整明文定义（如 ZxMoto/Erya 双 TCP `11111/11113`、Yunmo 单 TCP `8200`、ThinkerRide BLE + 三 TCP），工作量主要是 Swift → Java/Kotlin 移植、接入 `MirrorSession` 帧循环与单元测试。若涉及 BLE 配对唤醒（如 ThinkerRide），需额外补齐 `android.bluetooth` GATT 状态机（可参考 `android-v1.0.7` 的 `NinebotVehicleBle.kt`）。 |
| **场景 C：NWG150 为全新私有协议**（如加密通道、非标准私有 RTSP/RTP、双向 BLE 鉴权、厂家私钥签名或云端 Token） | 全新逆向分析 + 独立协议模块 + 连接/鉴权/编解码适配 | **高～极高** | 需从零完成网络拓扑/BLE/Wi-Fi 抓包与官方 App 协议分析；若仪表校验官方 App 签名证书、固定硬编码私钥或云端下发一次性授权，协议侧可能存在不可绕过的鉴权门槛。 |

---

## 5. 未知与待实车确认清单

以下信息在 CarWithin 仓库中均无直接答案，**必须在 Phase 1 动手写代码前通过实车/真机测试逐项确认**：

### 5.1 25 款五羊本田 NWG150 仪表侧（决定协议路线）

1. **官方互联 App 与协议家族归属**：NWG150 官方投屏使用的 App 是哪一款（例如五羊本田 Wi-Box / 智行 / 亿连骑行 / 摩托咖等）？其底层投屏协议属于亿连 CarbitLink/PXC、Erya/ZxMoto、Yunmo、ThinkerRide 还是全新私有协议？
2. **Wi-Fi 拓扑与发现方式**：投屏时是手机连仪表热点（SoftAP）、Wi-Fi Direct（P2P，Group Owner 为谁？设备名前缀是什么？）、还是仪表连手机热点？仪表 IP 是否固定（如 `.1`），是否广播 mDNS（如 `_EasyConn._tcp.`）？
3. **BLE 前置依赖**：开启仪表投屏前是否强制要求 BLE 配对、鉴权或下发指令唤醒 Wi-Fi/投屏页面（类似九号 4.3 / ThinkerRide），还是手动在仪表进入互联页即可？
4. **控制与视频端口及方向**：控制/媒体/视频分别走 TCP 还是 UDP、具体端口号、由手机主动连接还是由仪表反向连接手机？
5. **鉴权与加密细节**：是否校验证书/包名（`packageName`）/ `HUID` RSA 签名（1024 还是 2048 位）/ 序列号 SN / 时间同步 / 切前台指令（如 `SWITCH_FRONT`）？是否存在云端鉴权或官方专属私钥校验？
6. **视频编码规格与封装**：仪表接受 H.264 还是 JPEG？原生投屏区域分辨率、纵横比、帧率上限、码率范围、Profile/Level（Baseline 3.0/3.1/4.0 或 Main）、是否要求逐帧拉取（如 `0x72`）、帧头封装（裸 Annex-B / 4B 长度前缀 / 是否带 8B 零前缀或时间戳尾）以及关键帧间隔要求？
7. **页面切换与音频/反控**：仪表是否必须停留在特定互联界面才上屏？音频走手机蓝牙耳机还是仪表？车把按键是否通过投屏通道上报？

### 5.2 小米 15（HyperOS）手机侧（决定画面来源与保活路线）

1. **同机 CarLife 2.0 可行性**：小米 15（HyperOS）内置车联组件（小米 CarWith / 百度 CarLife 组件）能否在本机拉起并在 `127.0.0.1:7240..9440` 监听标准 CarLife 2.0 端口？若能，其包名、唤起 Activity 以及 MD5/RSA/AES 握手是否与 `CarLifeLink.java` 完全兼容？
2. **替代画面源决策**：若小米 15 不支持无外设触发本机 CarLife 2.0，需确认是否改用 Android `MediaProjection` + `VirtualDisplay`（需评估高德/百度导航在虚拟屏或录屏模式下的锁屏表现与系统权限弹窗）。
3. **并发网络能力（双 Wi-Fi / 蜂窝+Wi-Fi）**：小米 15 连接无互联网的仪表 Wi-Fi（或 Wi-Fi Direct）时，能否通过 `ConnectivityManager` 绑定指定 `Network` 使仪表流量走 Wi-Fi，同时高德/百度导航流量继续走 5G 蜂窝网络不掉线？
4. **锁屏/熄屏保活行为**：在小米 15 上，开启前台服务 + `WakeLock` + 关闭省电限制后，锁屏/熄屏状态下：① 画面源（CarWith 或 MediaProjection）是否继续出帧；② `MediaCodec` 硬件编码与 Wi-Fi/P2P Socket 在 30 分钟以上骑行中是否会被 HyperOS 冻结或降频？
5. **蓝牙音频与投屏共存**：小米 15 同时连接头盔蓝牙耳机（A2DP/HFP）+ 仪表 BLE（如需）+ 仪表 Wi-Fi 时，是否存在 2.4 GHz 同频干扰导致投屏花屏或卡顿（需确认 NWG150 仪表热点是否支持 5 GHz 频段）？
