# CarBridge G9

这是一个独立的 Android 车机互联研究项目。Android 设备通过 USB 接收 iPhone 的 CarPlay 音视频，再通过无线 ICCOA CarLink 投送到小鹏 G9，并将触控和方向盘媒体键事件传回手机。

研究重点是跨协议的音画同步、多声道协商和断线恢复。项目与 Apple、小鹏及 ICCOA 无官方关联，未获官方认证。请在有权使用的设备上停车测试，先调低音量。研究用途说明不增加 GPL 之外的使用限制。

**当前状态**　M6 0.6.19 实车测试版。G9 双声道已测通，5.1 直出仍有无声问题，建议开启「5.1 转双声道」。详见[播放状态记录](docs/M6-g9-playback-status.md)。

**从源码开始**　按[工程说明](#工程)配置 Android 工具链，运行 `./gradlew :app:assembleDebug`。没有 iPhone 或配件凭据也可使用内置测试源。仓库不提供配件身份、配对记录或签名密钥。下文和实验记录中的 `dist/`、`output/` 是本地归档路径，安装包、截图和实车录制未随源码发布。

## 许可与致谢

整合项目以 [GNU GPL 第 3 版](LICENSE)（`GPL-3.0-only`）发布，不提供任何担保。第三方代码保留各自的版权、许可和声明。

- ICCOA 发送端基于 [OneAboveAll1964](https://github.com/OneAboveAll1964) 的 [FT](https://github.com/OneAboveAll1964/ft-app)，保留 Apache-2.0 许可和原作者声明。
- CarPlay 接收端改自 [DiPlay](https://github.com/shihabal3amri/DiPlay) 的 shared 模块，源自 [shilapi/xcertplay](https://github.com/shilapi/xcertplay)。两部分的固定版本、改动和许可见[源码来源](#源码来源)。
- APAC 声道解码器来自 LuKa 和贡献者的 [mhi2-carplay-cluster](https://github.com/maxim-smirnov/mhi2-carplay-cluster/tree/58fb9582b60255a7921e8fc63baddc7c83112965/apac_decoder)，按 GPL-3.0-or-later 提供。上游注明部分解码表源自 Pioneer 实现，详见[来源与修改声明](carplay-rx/src/main/assets/licenses/APAC-NOTICE.txt)。
- 配件资源选择流程参考 [WheelPlay](https://github.com/fython/wheelplay)。协议研究还参考了 [MiAuto](https://github.com/PiggyBackBayonet/MiAuto)、[CarBridge](https://github.com/karllee830/CarBridge)、[QPlay](https://github.com/deku772/QPlay)、[OpenCarLink](https://github.com/xhcoding1998/Carlink)、[touareg-iccoa](https://github.com/luanqibazao0123-bot/touareg-iccoa) 和 [DPcar](https://github.com/nuking303/DPcar)，具体对照见[音频实验](docs/M6-g9-aac-sink.md)和[方向盘按键记录](docs/M6-steering.md)。

## M1–M6 本地测试记录

<details>
<summary>查看历次测试包及版本差异</summary>

| 安装包 | 包名 | 用途 |
|---|---|---|
| M6 G9 播放状态诊断版（`dist/CarBridge-G9-M6-0.6.19.apk`） | `dev.carbridge.g9.m6` | `0.6.19-m6`，调试页可随试听手动查询车机 SDK 版本、音频缓冲和播放时间戳，保留「5.1 转双声道」 |
| M6 G9 播放器启动对照版（`dist/CarBridge-G9-M6-0.6.18.apk`） | `dev.carbridge.g9.m6` | `0.6.18-m6`，调试页新增两组「A · 不发方法 8」试听，保留 5.1 转双声道和原有 A–D 对照 |
| M6 G9 声道与封装对照版（`dist/CarBridge-G9-M6-0.6.17.apk`） | `dev.carbridge.g9.m6` | `0.6.17-m6`，调试页增加双声道基准、AAC 封装 A–D、播放控制诊断，修复 7.1 试听兼容性 |
| M6 G9 双声道对照版（`dist/CarBridge-G9-M6-0.6.16.apk`） | `dev.carbridge.g9.m6` | `0.6.16-m6`，首页新增可保存的「5.1 转双声道」，播放时分别显示 iPhone 输入和 G9 发送声道 |
| M6 车机播放器修复版（`dist/CarBridge-G9-M6-0.6.15.apk`） | `dev.carbridge.g9.m6` | `0.6.15-m6`，播放器按协商结果声明声道，开关同步播放状态，新增解码后与 AAC 编码前电平 |
| M6 车机 USB 检测版（`dist/CarBridge-G9-M6-0.6.14.apk`） | `dev.carbridge.g9.m6` | `0.6.14-m6`，在「调试」里检查车机是否发起 USB 配件模式。日常仍是 iPhone 有线、G9 无线 |
| M6 插线自动接入版（`dist/CarBridge-G9-M6-0.6.13.apk`） | `dev.carbridge.g9.m6` | `0.6.13-m6`，G9 和有线 iPhone 就绪后自动接入，保留配对复用、手动接入和调试源 |
| M6 有线配对记忆版（`dist/CarBridge-G9-M6-0.6.12.apk`） | `dev.carbridge.g9.m6` | `0.6.12-m6`，加密保存并复用已获授权的 iPhone 配对，保留方向盘媒体键、曲目信息、APAC 5.1 和双声道回退 |
| M6 方向盘媒体键测试版（`dist/CarBridge-G9-M6-0.6.11.apk`） | `dev.carbridge.g9.m6` | `0.6.11-m6`，ICCOA 按键转发至有线 CarPlay，保留车机曲目信息、APAC 5.1 和双声道回退 |
| M6 车机曲目信息版（`dist/CarBridge-G9-M6-0.6.10.apk`） | `dev.carbridge.g9.m6` | `0.6.10-m6`，有线 CarPlay 曲目信息转发至 ICCOA，保留音频路由及 5.1 回退 |
| M6 有线音频路由版（`dist/CarBridge-G9-M6-0.6.9.apk`） | `dev.carbridge.g9.m6` | `0.6.9-m6`，补齐语音输入协商，默认静音上行，保留 APAC 5.1 和双声道回退 |
| M6 日常投屏版（`dist/CarBridge-G9-M6-0.6.8.apk`） | `dev.carbridge.g9.m6` | `0.6.8-m6`，首页连接车机和有线 CarPlay，默认静音待机，测试工具集中在「调试」 |
| M6 有线 APAC 5.1 实车测试版（`dist/CarBridge-G9-M6-0.6.7.apk`） | `dev.carbridge.g9.m6` | `0.6.7-m6`，同签名覆盖升级，APAC 5.1 解码、ICCOA AAC 5.1、双声道回退及诊断 |
| M6 音频诊断升级包（`dist/CarBridge-G9-M6-0.6.6.apk`） | `dev.carbridge.g9.m6` | `0.6.6-m6`，原应用覆盖升级，增加投屏音频协商、iPhone 输入和多声道试听 |
| M6 自动连接和断线恢复版（`dist/CarBridge-G9-M6.apk`） | `dev.carbridge.g9.m6` | `0.6.4-m6`，已配对车机快连、限次重试、息屏投送、保留 USB 会话及三个测试源 |
| M5 音画校准和 USB 投送版（`dist/CarBridge-G9-M5.apk`） | `dev.carbridge.g9.m5` | `0.5.0-m5`，导航混音、声道和同步校准、USB 会话投送与回退 |
| M4 双源实车测试版（`dist/CarBridge-G9-M4.apk`） | `dev.carbridge.g9.m4` | `0.4.0-m4`，M3 离线回放直通、原实时九宫格、连接中切换和回传诊断 |
| M2 实车测试版（`dist/CarBridge-G9-M2.apk`） | `dev.carbridge.g9` | 最初签名的 `0.1.0-m2`，保留给正在进行的 G9 实车测试 |
| M3 接收验证版（`dist/CarBridge-G9-M3.apk`） | `dev.carbridge.g9.m3` | `0.3.0-m3`，主页仍为 G9 测试源，右上角可进入 CarPlay 本机预览 |

</details>

M2 至 M6 各自保存配对信息，可以并存。不同 M6 版本使用同一包名，覆盖更新。一次只启动一个发送端。无需另装 FT 或 DiPlay，日常运行无需 Root、ADB、录屏或无障碍权限。最低 Android 10，实车测试需低功耗蓝牙、Wi-Fi 与 AAC 编码器。校准和九宫格优先使用 AVC 编码器，720p 和 1080p 支持兼容画面。M6 首次手动配对，默认再次打开应用时尝试快连，网络仍使用车机热点。

## M6 0.6.19 车机播放状态

0.6.18 两组均未发送方法 8，2.0 左右声道正常，5.1 全程无声。日常继续用「5.1 转双声道」。本版只在手动操作时查询，G9 能否返回读数尚待实测。

停车调低音量，不接 iPhone，开启「车机声音」并连接 G9。在「调试 → 音频诊断 → 声道试听与封装对照」中依次选 AAC-LC 2.0 和 5.1，各选「A · 不发方法 8」。每次重新连接后点 **「查询车机播放状态 → 播放一轮并查询」**，结束后记录听感，分别保存诊断。普通「播放一轮」不会发起查询。

[两份实车诊断、回放实验及读数说明](docs/M6-g9-playback-status.md) · 查询入口（`output/screenshots/CarBridge-G9-0.6.19.png`） · 安装包校验（`dist/CarBridge-G9-M6-0.6.19.apk.sha256`） · 本版源码（`dist/CarBridge-G9-M6-0.6.19-source.zip`）

## M6 0.6.18 播放器启动对照

实车两次 2.0 A 均有声，5.1 A–D 均无声。日常继续用「5.1 转双声道」。停车后不接 iPhone，打开「车机声音」，连上 G9，进入「调试 → 音频诊断 → 声道试听与封装对照」。依次选 AAC-LC 2.0、5.1，各选最后一项「A · 不发方法 8」。每组重新连接，手动播放一轮，记录听感并分别保存诊断。退出试听后重新连接即可恢复普通投屏。

[九份实车诊断、接收端实验和判断方法](docs/M6-g9-aac-sink.md) · 调试页示例（`output/screenshots/CarBridge-G9-0.6.18.png`） · 安装包校验（`dist/CarBridge-G9-M6-0.6.18.apk.sha256`） · 本版源码（`dist/CarBridge-G9-M6-0.6.18-source.zip`）

## M6 0.6.17 逐声道试听和播放控制

日常继续用首页的「5.1 转双声道」。停车后先不接 iPhone，连接 G9，打开「调试 → 音频诊断 → 声道试听与封装对照」。先用 2.0 A 确认能听见左右声道，再用 5.1 A 对照。如有差异，再检查暂停、恢复及 5.1 B、C、D。试听选项只作用于当次连接。

[实车步骤和验证记录](docs/M6-g9-audio-trials.md) · 调试页示例（`output/screenshots/CarBridge-G9-0.6.17.png`） · 安装包校验（`dist/CarBridge-G9-M6-0.6.17.apk.sha256`） · 本版源码（`dist/CarBridge-G9-M6-0.6.17-source.zip`）

## M6 0.6.16 对照 G9 双声道和 5.1

实车反馈「5.1 转双声道」有声，「自动 5.1」播放 Apple Music 无声。独立 AAC-LC 4.0 和 5.1 试听也均无声。日常建议保留「5.1 转双声道」。见 [五份实车诊断、测试音核算与 FT 源码核对](docs/M6-ft-audio.md)。文中的新增诊断自 0.6.17 起提供。

断开车机后在首页「音乐模式」中选择「5.1 转双声道」，再连接 G9 和有线 iPhone。这个选择会保存。用同一首空间音频曲目复测，看到「iPhone 5.1 → G9 双声道」后保持播放，在「调试」中保存诊断。「自动 5.1」保留原有的多声道发送及回退能力。「仅双声道」用于两端都使用双声道的测试。

[两份诊断的对照结果与实车步骤](docs/M6-g9-downmix.md) · 首页示例（`output/screenshots/CarBridge-G9-0.6.16.png`） · 安装包校验（`dist/CarBridge-G9-M6-0.6.16.apk.sha256`） · 本版源码（`dist/CarBridge-G9-M6-0.6.16-source.zip`）

## M6 0.6.15 排查 5.1 无声

「自动 5.1」下，播放器启动、暂停、恢复的格式跟随车机最终同意的发送格式。打开「车机声音」会同步请求播放器启动或恢复。「调试 → 保存诊断」增加播放器通知写出记录、音乐解码后和 AAC 编码前的各声道信号统计。若实车仍无声，先保存播放中的报告，再断开投屏，打开「调试 → 单测 iPhone 输入」重连，对照相同曲目经双声道发送时是否能听到。

[实车复测与结果判读](docs/M6-g9-silence.md) · 安装包校验（`dist/CarBridge-G9-M6-0.6.15.apk.sha256`） · 本版源码（`dist/CarBridge-G9-M6-0.6.15-source.zip`）

## M6 0.6.14 车机 USB 检测

要评估 iPhone 无线、G9 有线的接法，先停车，断开当前投屏，打开车机的 ICCOA CarLink。在「调试 → 车机 USB 检测」点「开始检测」，再用数据线连接 Android 手机和车机。观察后点「停止检测 → 保存诊断」。这一步不接 iPhone，不要求 USB 调试。识别到配件名称后仍需验证有线协议。本版尚未实现有线 ICCOA 或无线 CarPlay。

[检测结果怎么看](docs/M7-usb-car.md) · 安装包校验（`dist/CarBridge-G9-M6-0.6.14.apk.sha256`） · 本版源码（`dist/CarBridge-G9-M6-0.6.14-source.zip`）

## M6 0.6.13 插线自动接入

覆盖安装（`dist/CarBridge-G9-M6-0.6.13.apk`）后，首页「插线自动接入 iPhone」默认开启。先接 iPhone 或先连 G9 均可。Android 若询问 USB 用途，选择 CarBridge，有“始终使用”选项时可勾选。日常待机下，车机开始请求画面且识别到单台 iPhone 后，应用会发起一次接入。手动断开后可以点「接入」或拔插重试。

[设置与复测](docs/M6-auto-usb.md) · 安装包校验（`dist/CarBridge-G9-M6-0.6.13.apk.sha256`） · 本版源码（`dist/CarBridge-G9-M6-0.6.13-source.zip`）

## M6 0.6.12 有线 iPhone 配对

覆盖安装（`dist/CarBridge-G9-M6-0.6.12.apk`）后首次接入 iPhone 时解锁并点“信任”。连接成功后，在「调试」的连接统计中查看「有线信任」。正常拔插重连应显示「已复用 iPhone 配对」。旧版本只在内存中保留配对，无法沿用上次信任。

[配对与复测](docs/M6-iphone-trust.md) · 安装包校验（`dist/CarBridge-G9-M6-0.6.12.apk.sha256`） · 本版源码（`dist/CarBridge-G9-M6-0.6.12-source.zip`）

## M6 0.6.11 方向盘媒体键

覆盖安装（`dist/CarBridge-G9-M6-0.6.11.apk`）后照常连接 G9 和有线 iPhone。停车播放 Apple Music，依次短按下一曲、上一曲、暂停和播放。已实现 UIBC 和 ICCOA 控制方法 12 两条通道，G9 XOS 5.10 是否下发这些事件仍待实车验证。断开前点「调试 → 保存诊断」，查看车机按键、CarPlay 媒体键 HID 和 iAP2 播放状态。

[按键映射和实车步骤](docs/M6-steering.md) · 安装包校验（`dist/CarBridge-G9-M6-0.6.11.apk.sha256`） · 本版源码（`dist/CarBridge-G9-M6-0.6.11-source.zip`）

## M6 0.6.10 车机曲目信息

覆盖安装（`dist/CarBridge-G9-M6-0.6.10.apk`）后照常接入 G9 和 iPhone，无需新权限。Apple Music 播放时，观察 G9 桌面和仪表的歌名、歌手、封面、进度与暂停状态。车机是否采用这些字段仍待实车确认。出现问题时请在断开前点「调试 → 保存诊断」，查看 iAP2 更新和 ICCOA 方法 10 写出计数。

[测试步骤与字段映射](docs/M6-now-playing.md) · 安装包校验（`dist/CarBridge-G9-M6-0.6.10.apk.sha256`） · 本版源码（`dist/CarBridge-G9-M6-0.6.10-source.zip`）

## M6 0.6.9 有线音频路由

覆盖安装（`dist/CarBridge-G9-M6-0.6.9.apk`）后，停车连接 G9，重新插入 USB 并接入 iPhone。保持自动模式，播放 Apple Music，检查 iPhone 输出选项和车内声音。两种声道模式都声明 PCM 语音输入。默认不采集环境声，只有 iPhone 请求语音输入时才回传静音。

如需语音输入，在接入 USB 前打开「调试 → 允许使用手机麦克风」并授权。采集不可用时回退静音。真实 iPhone 路由、语音采集和 G9 多声道播放仍需实车验证。

若声音留在 iPhone，播放 30 秒后在断线前点「调试 → 保存诊断」。依次查看音频 SETUP、音乐首包与拒收计数、PCM 和混音、切入后的 AAC 写出增量。写出计数不能证明车机已经播放。另存一份仅双声道的结果可帮助区分格式协商与路由问题。

安装包校验（`dist/CarBridge-G9-M6-0.6.9.apk.sha256`） · 本版源码（`dist/CarBridge-G9-M6-0.6.9-source.zip`）

## M6 0.6.8 日常投屏

直接覆盖安装（`dist/CarBridge-G9-M6-0.6.8.apk`）后，先在首页（`dist/CarBridge-G9-M6-simulator/v068/home.png`）连接 G9，再用 USB 线连接 iPhone 和中转机，点 **接入 iPhone**。等待接入时车屏显示静音提示。首页的 **音乐模式** 可在连接车机前选择 **自动 5.1** 或 **仅双声道**。

右上角 **调试** 集中了音画校准、离线回放、九宫格、单测 iPhone 输入、逐声道试听、本机接收验证和诊断。进入调试页不会切换投屏内容。[界面和验证记录](docs/M6-UI.md) · 安装包校验（`dist/CarBridge-G9-M6-0.6.8.apk.sha256`） · 本版源码（`dist/CarBridge-G9-M6-0.6.8-source.zip`）

## M6 0.6.7 有线音乐历史版本

在「音频诊断」选择 **自动 5.1**。G9 明确声明并接受 AAC 5.1 后，接入 iPhone 时会尝试协商 APAC。若车机只接受双声道，可断开投屏后选择 **单测 iPhone 输入**。**仅双声道** 沿用原版路径。详见[实车操作与诊断](docs/M6-APAC.md)、安装包校验（`dist/CarBridge-G9-M6-0.6.7.apk.sha256`）和对应源码（`dist/CarBridge-G9-M6-0.6.7-source.zip`）。

## M6 0.6.6 历史音频诊断

使用 0.6.6 安装包（`dist/CarBridge-G9-M6-0.6.6.apk`） 覆盖同签名的 M6，保留原来的投屏设置。按平时的方式播放 Apple Music，在首页「音频诊断」查看本次连接。日常投送仍为 AAC-LC 双声道，车机明确声明多声道后可另外试听。详见[停车操作与判读](docs/M6-audio.md)和安装包校验（`dist/CarBridge-G9-M6-0.6.6.apk.sha256`）。

## M6 0.6.4 历史验证

**[按这份清单一次测完](docs/M6.md)**，另附可勾选的单页测试卡（`output/pdf/CarBridge-G9-M6-test-card.pdf`）。停好车，关闭旧版投送，安装 M6（`dist/CarBridge-G9-M6.apk`），首次重新配对。先测音画校准、实时九宫格和 M3 回放，再按凭据情况接入 USB iPhone，最后测息屏、意外断线、主动停止和再次打开应用。中途及结束前各保存一份诊断。

已收到 M4 实车通过反馈。M4、M5 与 M6 的配对数据各自独立。已安装 0.6.0 至 0.6.4 的 M6 测试包可直接覆盖升级。车机快连取决于 G9 的授权与协商，可能需要本次配对码或 Android Wi-Fi 确认。接入 USB CarPlay 前，可参考 WheelPlay 流程从 DiPlay 官网 APK 一键导入并校验 `identity.pk8` 与 `certificate.p7b` 认证资源（无需安装 DiPlay 或系统 KeyChain 凭据）。

1080p 联测录像（`dist/CarBridge-G9-M6-simulator/v064/1080p/preview.mp4`） · [iOS 与 Android 模拟器联测](docs/M6-simulators.md) · [构建与验证](docs/M6-validation.md) · 签名包校验（`dist/CarBridge-G9-M6.apk.sha256`） · 对应源码（`dist/CarBridge-G9-M6-source.zip`） · 源码校验（`dist/CarBridge-G9-M6-source.zip.sha256`）

## M5 在 G9 上测试

已收到 M4 实车测试通过的反馈。M5 单独安装，需重新配对。先用校准源确认声音和画面，随后再接入 iPhone。

1. 停车、调低音量、停止 M4 和其他投屏。安装 M5（`dist/CarBridge-G9-M5.apk`），打开 **CarBridge M5 → 音画校准 → 搜索车机**。按下方 M4 的蓝牙、配对码和 Wi-Fi 步骤连接。校准和两个旧测试源都不需要 iPhone 或配件凭据。
2. 每轮 8 秒。先听左、右声道，再听双声道背景音。两段模拟导航提示响起时背景音会变轻，随后恢复。最后两次黄灯闪烁应各对应一声短音。可在车屏点格子，切换静音，或切回 **M3 离线回放** 和 **实时九宫格**。
3. 有已授权的配件凭据时，用数据线连接已解锁的 iPhone，点 **接入 USB CarPlay**。系统会请求选择凭据、开启本地 VPN 和访问 USB。已有 VPN 可能中断。握手期间继续显示测试画面，成功后等 iPhone 关键帧。失败或拔线后查看原因和恢复的测试源。
4. 点 **保存诊断**，再停止连接。请记录左右声道、提示音前后的音量、闪光和短音谁先出现，以及 USB 测到哪一步。

[测试步骤与验证边界](docs/M5.md) · 校准样片（`dist/CarBridge-G9-M5-calibration.mp4`） · 签名包校验（`dist/CarBridge-G9-M5.apk.sha256`） · 对应源码（`dist/CarBridge-G9-M5-source.zip`）

## M4 在 G9 上测试

1. 停车后调低车内媒体音量，断开 FT、M2、M3 和其他投屏。把 CarBridge-G9-M4.apk（`dist/CarBridge-G9-M4.apk`） 传到手机，用系统文件管理器安装。无需安装 DiPlay，也无需接入 iPhone 或设置配件身份。
2. 打开手机蓝牙和 Wi-Fi，车机进入此前 FT 可用的 ICCOA / CarLink 互联页面。打开 **CarBridge M4**，选择 **M3 离线回放**，点 **搜索车机**。Android 13 及以上允许附近设备，通知可选。Android 10–12 允许精确位置并打开定位。
3. 选择自己的车机。默认只列出 ICCOA 候选，找不到时点 **显示其他蓝牙设备**。输入车机当前显示的 6 位配对码，确认连接车机临时 Wi-Fi。车机一侧可能显示 FT 沿用的客户端名称 `F-Tap`。保持车机互联页面开启。
4. 按下表先测回放，再直接点 **实时九宫格**，最后切回回放。切换时清空本轮九宫格，累计发送量继续计数。连接内可点 **重测九宫格**。切换前的统计会写入诊断。
5. 点 **保存诊断** 或 **复制诊断**，再点 **停止连接**。下一次连接会清空上一轮内存记录。

| 项目 | M3 离线回放 | 实时九宫格 |
|---|---|---|
| 画面 | 1080p 录像约 7.8 秒循环。原片中间有短暂停顿，帧号随录像重置。观察能否跨轮恢复 | 帧号持续递增，进度条移动，格子随车屏操作变色 |
| 声音 | 开启 **车机声音** 时每轮前段应有短音，后段为原片静音。关掉后整轮应静音 | 每 2 秒响一次约 160 ms 的 660 Hz 短音。关闭再打开，确认车内静音及恢复 |
| 触控 | 在**车屏**倒序点 9 → 1。车屏格子按录像自动变色，手机应显示 9/9 和 `987654321`。九次纯按下和抬起对应 18 条本地 HID 报告 | 在**车屏**顺序点 1 → 9，按下变黄，完成点击变绿。手机和车屏都应显示 9/9，手机显示 `123456789` |
| 切换 | 输出规格不兼容时，手机提示协商参数并切回实时九宫格。此时未验证回放直通 | 切回兼容的回放从第一轮开始，无需重新输入配对码 |

手机上的九宫格只显示回传结果。同一格内按下再抬起才算一次，拖出或取消不加分。滑动会使事件数增加。坐标为映射后的测试画面像素。关闭声音时继续发送静音帧。发送计数表示手机已写入连接，车内播放请以现场观察为准。

若失败，请保存诊断，并记下手机型号、Android 版本、G9 年款、XOS 版本、原 FT 是否可连接、画面卡在哪一帧、出声位置或触控偏移。报告含连接阶段、计数和最后触点，不包含 PIN、Wi-Fi 密码、蓝牙地址、配件指纹、密钥或媒体。程序不会自动上传报告。

见 [M4 实测记录和限制](docs/M4.md)、直通和切换录像（`dist/CarBridge-G9-M4-loopback.ts`）、安装包校验（`dist/CarBridge-G9-M4.apk.sha256`） 和 对应源码（`dist/CarBridge-G9-M4-source.zip`）。

## 本机接收验证与配件身份

未连接 G9 时，从主页右上角进入 **本机接收验证**。点 **离线回放 M2 录像** 可在手机上预览 M3 使用的同一段素材，默认静音。轻触画面核对 HID 字节和计数，停止后可复制报告。本页的离线回放无需 iPhone、车机、蓝牙授权或 VPN。

**CarPlay 认证资源导入（参考 WheelPlay）**：开源安装包不包含认证资源。未连接 G9 时进入 **本机接收验证 → CarPlay 认证资源**，可点击 **DiPlay 官网下载** 获取兼容 DiPlay APK（无需安装 DiPlay），再点击 **从 DiPlay APK 导入**（或在系统文件管理器中将 APK 直接分享/打开到 CarBridge），也可点击 **手动选择认证资源** 依次选择匹配的 `identity.pk8`（PKCS#8 私钥）和 `certificate.p7b`（P-256 证书）。导入仅在本机提取这两个固定条目并完成 P-256 曲线与 ECDSA 挑战签名匹配校验，原子保存在应用私有 `noBackupFilesDir/offline-mfi/` 目录（不安装 APK、不上传、不参与系统备份、不写入诊断报告）。点击 **本机签名自检** 可随时执行多轮挑战签名核验。

**连接 USB iPhone** 用于手机预览；首页连接 G9 后点 **接入 USB CarPlay** 用于实车投送。两处直接复用已导入并通过校验的本机认证资源（无需每次弹出系统 KeyChain 选择器），仅需 Android USB Host、USB 访问授权与本地 VPN 授权。若连接车机后尚未导入认证资源，点击 **接入 USB CarPlay** 也会直接引导导入 DiPlay APK。M3 的历史结论见 [接口和实测记录](docs/M3.md)。

## M2 已验证的范围

- Android 14、16 的 ARM64 模拟器已安装并冷启动同一份签名版 APK。通过另一台模拟器的 BLE 测试端，验证设备列表、GATT、配对码提交以及系统请求和接入 WPA2 热点。测试热点没有 ICCOA 认证服务器，连接停在 `tcp-connect`。另测了错误配对码重试、拒绝权限、找不到热点的超时清理、手动停止和诊断导出。
- 媒体采用独立的 Android 仪器测试，从配对后的媒体入口开始，在本机 TCP 回环上执行 RTSP、RTP/TS、H.264、AAC、模拟 UIBC 输入、暂停和恢复。两种系统的亮屏和短时息屏测试均通过。用 FFmpeg 解码确认 1920×1080、约 30 fps、48 kHz 双声道、九格逐个变色以及测试音和静音。见回环录像（`dist/CarBridge-G9-loopback.mp4`），后段有一次主动暂停，恢复后关闭了测试音。
- M2 阶段仅记录了模拟器验证。M4 的实车反馈见上文。模拟器构造的触控使用 FT 支持的明文测试事件，实车加密 UIBC 依赖实际协商的会话。短时息屏结果不能证明长期锁屏、功耗或厂商后台策略下的稳定性。

## 工程

| 模块 | 职责 |
|---|---|
| app | 系统授权、设备选择、配对码、前台服务、计数和诊断文件 |
| bridge-core | ProjectionSource、MediaSink、视频计划、触控数据和日志计数 |
| iccoa-tx | 蓝牙发现、临时 Wi-Fi、认证及控制、RTSP、AAC、RTP/TS 和触控回传 |
| demo-source | 离线回放直通、实时绘制测试画面、生成校准音频、处理九宫格 |
| audio-router | 音频重采样、双声道和 5.1 时间对齐、导航混音、媒体音量压低及恢复 |
| carplay-rx | DiPlay USB 接收、缓冲音乐协商、APAC 解码、H.264 与 PCM 输出、触控、离线回放和本机预览 |

每轮连接持有独立的 CarLinkSender 和传输队列。切换时替换 ReplaySource、DemoSource 或 PhoneProjection，沿用已建立的控制通道、媒体连接和 AAC 编码器。使用当前车机配对码，按 FT 的单车策略保存首次验证并经控制通道确认的车机公钥，不保存配对码。仅车机连接使用协商的网络。编码规格沿用 FT 的 IccoaVideoPlan，最高 1920×1080、30 fps。CarPlaySource 与 DemoSource 共同实现 ProjectionSource 接口。

使用 JDK 17、Android SDK 36、NDK 28.2.13676358、CMake 3.22.1 和项目自带的 Gradle Wrapper。首次在新环境构建时设置 ANDROID_HOME 或 local.properties 中的 sdk.dir。

```sh
./gradlew :app:assembleDebug testDebugUnitTest lintDebug
```

实车交付包使用本项目独立签名。后续覆盖安装须沿用同一密钥并递增 versionCode。请私下备份 .signing 目录，不要上传到版本库或与 APK 一起分发。全新工作区没有密钥时可运行 scripts/create-test-key.sh 创建新的本地测试身份，无法用于覆盖本次签名版。

```sh
./gradlew :app:assembleRelease
mkdir -p dist
release=app/build/outputs/apk/release
version=$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))["elements"][0]["versionName"].removesuffix("-m6"))' "$release/output-metadata.json")
apk=CarBridge-G9-M6-$version.apk
cp "$release/app-release.apk" "dist/$apk"
(cd dist && shasum -a 256 "$apk" > "$apk.sha256")
```

当前源码生成 M6。旧版安装包和校验文件仅保留在本地。

开发者如需重跑媒体测试，使用一台专用模拟器并保持系统网络可用。以下命令仅用于开发验证，手机实车测试只安装上面的单 APK。

```sh
./gradlew :app:assembleDebug :app:assembleDebugAndroidTest :iccoa-tx:assembleDebugAndroidTest :carplay-rx:assembleDebugAndroidTest
adb install -r -t app/build/outputs/apk/debug/app-debug.apk
adb install -r -t app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb shell am instrument -w dev.carbridge.g9.m6.test/androidx.test.runner.AndroidJUnitRunner
for file in g9-m4.ts g9-720.ts g9-switch.ts g9-m5.ts g9-phone.ts g9-recover.ts g9-after.ts g9-usb-before.ts g9-usb-after.ts; do
  adb exec-out run-as dev.carbridge.g9.m6 cat "cache/$file" > "/tmp/carbridge-$file"
done
python3 scripts/check-m4.py /tmp/carbridge-g9-m4.ts /tmp/carbridge-g9-720.ts /tmp/carbridge-g9-switch.ts
python3 scripts/check-m5.py /tmp/carbridge-g9-m5.ts /tmp/carbridge-g9-phone.ts /tmp/carbridge-g9-recover.ts
python3 scripts/check-m6.py /tmp/carbridge-g9-after.ts /tmp/carbridge-g9-usb-before.ts /tmp/carbridge-g9-usb-after.ts
adb install -r -t carplay-rx/build/outputs/apk/androidTest/debug/carplay-rx-debug-androidTest.apk
adb shell am instrument -w dev.carbridge.rx.test/androidx.test.runner.AndroidJUnitRunner
adb install -r -t iccoa-tx/build/outputs/apk/androidTest/debug/iccoa-tx-debug-androidTest.apk
adb shell am instrument -w app.ft.test/androidx.test.runner.AndroidJUnitRunner
adb exec-out run-as app.ft.test cat cache/g9.ts > /tmp/carbridge-test.ts
adb exec-out run-as app.ft.test cat cache/g9-m3.ts > /tmp/carbridge-m3.ts
python3 scripts/check-stream.py /tmp/carbridge-test.ts /tmp/carbridge-m3.ts
python3 scripts/check-receiver.py /tmp/carbridge-m3.ts
```

媒体解析使用 Python 3、ffprobe 和 FFmpeg。脚本检查帧时间戳、九格颜色变化、声道、音调、提示音混合、闪光同步和静音段。默认跳过需要额外参数的 VPN、跨设备媒体、双模拟器蓝牙和息屏长测。复现方法见 [M6 记录](docs/M6-validation.md)。

## 源码来源

FT by [OneAboveAll1964](https://github.com/OneAboveAll1964)，固定 [ft-app 提交 5acda767bf83a010b1e5811bd6e557b63ce32a0a](https://github.com/OneAboveAll1964/ft-app/tree/5acda767bf83a010b1e5811bd6e557b63ce32a0a)。复用 app.ft 下的 ICCOA、ProtoLite、SurfaceEncoder、CarTouch、VideoPlan 和相关测试。保留 [Apache-2.0 许可](iccoa-tx/src/main/assets/ft/LICENSE)及 [NOTICE](iccoa-tx/src/main/assets/ft/NOTICE)，两者已打入 APK。调整了独立配置和中文资源、发现字段、会话生命周期、媒体接口、传输计数、断线触控取消和脱敏日志。

M3 接收端选用 [DiPlay 固定提交](https://github.com/shihabal3amri/DiPlay/tree/bf1238ee49dde1f23dd0b8ced1f46893107095f8) 的 shared Kotlin 源码，原项目为 [shilapi/xcertplay](https://github.com/shilapi/xcertplay)。按项目计划采用可公开源码的 GPL-3.0 整合方式，保留各组件原始声明。见 [DiPlay 引入和修改清单](carplay-rx/src/main/assets/licenses/DiPlay-NOTICE.txt)、[GPL-3.0](carplay-rx/src/main/assets/licenses/DiPlay-GPL-3.0.txt) 和 [Bouncy Castle 1.79 声明](carplay-rx/src/main/assets/licenses/BouncyCastle.txt)。未引入上游应用界面、图标或预览版配件身份。
