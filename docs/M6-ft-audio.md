# G9 六声道无声排查 · FT 源码与对照实验

2026-12-21 · G9 XOS 5.10 · Pixel 10a · 有线 CarPlay → Wi-Fi ICCOA

**「5.1 转双声道」实车有声，自动 5.1 和独立的多声道试听无声。** 有声的结果由车主确认，未找到该次降混的独立报告。0.6.16 的新记录证实，AAC-LC 4.0 与 5.1 即使脱离 iPhone、跳过实时编码也都无声。优先排查 Pixel 到 G9 的多声道兼容性，包括车机接收、播放控制、解码后输出路由和两端共用的传输封装。暂时保留有声的降混模式。

## 0.6.16 实车记录

核对了 Pixel 上的 0.6.16-m6（21）及下列五份报告。已安装 APK 的 SHA-256 与发行包（`dist/CarBridge-G9-M6-0.6.16.apk.sha256`）一致。时间取自文件名，使用手机本地时间。两次 17:39 的保存属于同一条连接。

| 时间 | 本次投送源 | M4 的 AAC 掩码 | 方法 8 启动 | 本次音频累计写出 | 记录 |
|---|---|---|---|---:|---|
| 17:07:24 | Apple Music 自动 5.1 | `00000004` | 6 声道 | 2,390 帧 | 切入 iPhone 后新增 1,243 帧，现场无声 |
| 17:39:04 | AAC-LC 5.1 试听 | `00000004` | 6 声道 | 1,133 帧 | 1 轮，当时尚未标记听感 |
| 17:39:28 | 同一 5.1 连接 | `00000004` | 6 声道 | 2,254 帧 | 1 轮，全程无声 |
| 17:40:27 | 新的 5.1 连接 | `00000004` | 6 声道 | 1,588 帧 | 1 轮，全程无声 |
| 17:41:59 | AAC-LC 4.0 试听 | `00000002` | 4 声道 | 1,145 帧 | 1 轮，全程无声 |

- 各次 M3 都只有 `AAC 0000000F 00`。M4 均获 RTSP 200，均收到 PLAY。方法 8 均写出一次启动，声道数与选择一致。投送队列清退、超过或等于 100 ms 的写入、传输与编码警告都是 0。试听的最长单次写入为 7 ms。这里观察的是 Pixel 已写出，缺少 G9 解码与渲染确认。
- Apple Music 实际输入 APAC 48 kHz 6 声道。解码后 1,259/1,259 块、AAC 编码前 1,246/1,246 块有信号，六路峰值分别为 −42、−8、−7、−20、−19、−40 dBFS。报告前面的全零是待机时段。试听报告后面的「试听前普通投屏记录」属于其他连接。
- 最后一份所附的「4.0 未确认、0 帧」是历史尝试。本次 4.0 已完成一轮。文件里没有单独的 7.1 成功协商记录，无法依据这些报告确认发送了八声道。车机没有声明 AC-3，不能把未提供的格式记为试听失败。

### 手机有没有只送静音

[内置试听源](../demo-source/src/main/java/dev/carbridge/demo/SpeakerSweep.kt)播放时顺序读取预编码帧，等待时重复第一帧静音。[发送器](../iccoa-tx/src/main/java/app/ft/iccoa/IccoaMediaTransport.kt)在写出成功后累计帧长。按实际安装包内的素材及一轮长度核算，四份报告与「一轮完整试听 + 余下静音」的理论字节数完全一致。

| 试听 | 一轮的帧数和长度 | 等待帧 | 保存时总帧数 | 若全为等待帧 | 一轮加等待的理论值 | 报告实计 |
|---|---:|---:|---:|---:|---:|---:|
| 5.1 | 624 帧，152,546 B | 41 B | 1,133 | 46,453 B | 173,415 B | 173,415 B |
| 5.1 | 同上 | 41 B | 2,254 | 92,414 B | 219,376 B | 219,376 B |
| 5.1 | 同上 | 41 B | 1,588 | 65,108 B | 192,070 B | 192,070 B |
| 4.0 | 432 帧，138,449 B | 35 B | 1,145 | 40,075 B | 163,404 B | 163,404 B |

例如 5.1 第二次连接为 152,546 + (1,588 − 624) × 41 = 192,070 B。最初两份保存相隔 23.918 秒，期间新增 1,121 个 41 字节的静音帧，时长 23.915 秒，符合一轮结束后等待操作的行为。5.1 和 4.0 素材的最大帧分别为 579 和 681 B。实时 384 kbps、单帧超过 1 KiB、实时 AAC 启动补偿，以及 iPhone 的输入路由，都无法单独解释这两种预编码试听也无声。

### 码流兼容性复核

用同版封装器、安装包内测试音和合成画面重建 TS。音频总量与第二次 5.1 及 4.0 的实车记录匹配，等待帧在前后分配。报告没有包含线上包内容或逐包时刻，因此这项实验验证的是素材和封装的可解码性。

- Android 10 和 Android 16 的 MediaExtractor 与 MediaCodec 均完整输出 4.0 的 1,145 帧、5.1 的 1,588 帧。每路测试音约 −25 dBFS，顺序、频率和分离度正常。模拟器没有模拟 G9 的音频焦点、功放及实时调度。
- 另测未获实车日志确认的 7.1。内置 7.1 测试音使用显式声道布局，FFmpeg 可解码，但两台模拟器在打开重建 TS 时均失败。另用八声道 AAC 布局编码同一组提示音，两台模拟器均可解出八路，Android 和 FFmpeg 的通道次序有差异。该结果与 4.0、5.1 的实车无声分开处理。暂停复测现有 7.1，未将实验素材打入安装包。

### 后续优先级

先在完全相同的试听流程补预编码 AAC 双声道对照，保持开声时机和封装策略一致，结合源码中新增的 M4 回包、入站播放控制、音频端口与时序记录。如果双声道有声，优先验证多声道的播放控制和封装差异。若双声道也无声，先查试听流程和普通投屏之间的启动差异。进一步确认 G9 解码或音频路由，需要车机侧播放器状态或诊断。现有证据不能确定 G9 硬件只支持双声道。

当前 CarBridge 将 APAC 解成 5.1 PCM，再编码为 AAC-LC，无法据此声称保留了原生 Dolby Atmos 对象或高度信息。[杜比与 ICCOA 公告](https://news.dolby.com/zh-CN-CN/276427-iccoa-carlink/)说明的是指定平台、应用与车型的配合，不能据此推定这台 G9 支持同样的路径。

## 上次两份诊断能排除什么

[0.6.15 两份记录](M6-g9-downmix.md)来自同一条车机连接。15:59 的 iPhone 输入为 APAC 6 声道，解码后和送 AAC 编码前分别有 1,849/1,849、1,842/1,842 个非零块。16:04 输入切到 AAC 双声道时，Pixel 仍在原来的六声道会话里，只把信号放到前左、前右。方法 8 最近写出分别为六声道启动、六声道恢复。第二份不能当成 G9 双声道成功或失败的证据。[WFD 自动格式变更规则](https://raw.githubusercontent.com/wiki/albfan/miraclecast/files/Wi-Fi_Display_Technical_Specification_v2.1_0.pdf#page=59)也要求在同一会话内保持音频格式稳定。

原来「车机已暂停，等待恢复」这句日志会在同步播放器状态时无条件写入，打开声音也能触发，已在没有发送 PAUSE 的模拟车机上复现。旧日志单独出现这句话不能证明 G9 主动暂停。修正只涉及状态记录，不能由此推出无声已经修好。

## FT 有没有漏掉的开关

比较了[项目引入的版本](https://github.com/OneAboveAll1964/ft-app/tree/5acda767bf83a010b1e5811bd6e557b63ce32a0a)和[本次核查版本](https://github.com/OneAboveAll1964/ft-app/tree/0b88c498498df0252bbd5db66747e4e155695ded)。两个提交之间的差异没有涉及 ICCOA。逐文件核对了 RTSP、AAC 编码器、TS 封装、播放器状态、服务与控制帧，六份文件内容一致。

| 环节 | 源码证据和判断 |
|---|---|
| 媒体协商 | FT 的 [M4 音频选择](https://github.com/OneAboveAll1964/ft-app/blob/0b88c498498df0252bbd5db66747e4e155695ded/app/src/main/java/app/ft/iccoa/IccoaRtsp.kt#L229)、[AAC 编码器](https://github.com/OneAboveAll1964/ft-app/blob/0b88c498498df0252bbd5db66747e4e155695ded/app/src/main/java/app/ft/iccoa/IccoaAacEncoder.kt#L28-L31)和 [ADTS 封装](https://github.com/OneAboveAll1964/ft-app/blob/0b88c498498df0252bbd5db66747e4e155695ded/app/src/main/java/app/ft/iccoa/IccoaTsMuxer.kt#L48-L59)均固定双声道，48 kHz、192 kbps。它没有可以直接复用的 5.1 成功样例。 |
| 播放器控制 | [FT 方法 8](https://github.com/OneAboveAll1964/ft-app/blob/0b88c498498df0252bbd5db66747e4e155695ded/app/src/main/java/app/ft/iccoa/IccoaAudioPlayerState.kt#L22-L34)给出初始启动 0、暂停 2、恢复 3。当前 FT 发流类型 16、48 kHz、字段 4 为 2、字段 5 为 2、MIME 为 `audio/mp4a-latm`。[CarBridge](../iccoa-tx/src/main/java/app/ft/iccoa/IccoaAudioPlayerState.kt) 的字段 4 跟随最终 M4，5.1 填 6，双声道填 2。字段 5 沿用 FT 常量。没有 G9 官方字段定义或方法 8 的播放成功回执。 |
| 启停顺序 | [FT 播放逻辑](https://github.com/OneAboveAll1964/ft-app/blob/0b88c498498df0252bbd5db66747e4e155695ded/app/src/main/java/app/ft/iccoa/IccoaService.kt#L519-L526)在 PLAY 后恢复媒体并通知播放器。[控制方法 4、5、41](https://github.com/OneAboveAll1964/ft-app/blob/0b88c498498df0252bbd5db66747e4e155695ded/app/src/main/java/app/ft/iccoa/IccoaService.kt#L550-L592)用于恢复或暂停。[FT 开发记录](https://github.com/OneAboveAll1964/ft-app/blob/0b88c498498df0252bbd5db66747e4e155695ded/docs/ICCOA-DEVELOPMENT.md#L128-L132)明确区分发送队列和接收端确认。CarBridge 静音待机期间可以只送静音帧，打开声音才请求播放。 |
| 方法 24/25 | FT 在首次 PLAY 后约 3 秒发独立的配置查询，已经启动了播放器。返回的[配置字段](https://github.com/OneAboveAll1964/ft-app/blob/0b88c498498df0252bbd5db66747e4e155695ded/app/src/main/java/app/ft/iccoa/IccoaCarConfig.kt#L15-L35)只用于日志。CarBridge 没有主动发送这条查询，目前没有证据显示它是音乐播放的前置条件。 |
| 独立音频通道 | [端口协商](https://github.com/OneAboveAll1964/ft-app/blob/0b88c498498df0252bbd5db66747e4e155695ded/app/src/main/java/app/ft/iccoa/IccoaPortNegotiation.kt#L6-L28)包含 AUDIO 类型 2，FT 仅对 SENSOR 返回已绑定的端口。[FT 审计](https://github.com/OneAboveAll1964/ft-app/blob/0b88c498498df0252bbd5db66747e4e155695ded/docs/ICCOA-REFERENCE-AUDIT-2026-10-28.md#L113-L131)和[麦克风实现说明](https://github.com/OneAboveAll1964/ft-app/blob/0b88c498498df0252bbd5db66747e4e155695ded/docs/ICCOA-DEVELOPMENT.md#L160-L164)把独立 PCM、语音和 WFD 内的 AAC 区分开。没有把音乐再复制到 57229 的依据。 |

### 为什么回复成功仍会无声

独立的 OpenCarLink Android 接收端也会[声明 `AAC 0000000F 00`](https://github.com/xhcoding1998/Carlink/blob/c0fd9f603602a9d4b7852e478c0e9b90c578d90f/android/app/src/main/java/com/opencarlink/receiver/RtspSinkSession.java#L141-L149)，收到参数时[处理 URL 和 SETUP 并回复成功](https://github.com/xhcoding1998/Carlink/blob/c0fd9f603602a9d4b7852e478c0e9b90c578d90f/android/app/src/main/java/com/opencarlink/receiver/RtspSinkSession.java#L84-L110)，不在这一步验证播放器能否打开六声道。如果解码器输出六声道，其[播放器只允许一或二声道](https://github.com/xhcoding1998/Carlink/blob/c0fd9f603602a9d4b7852e478c0e9b90c578d90f/android/app/src/main/java/com/opencarlink/receiver/DirectTsVideoDecoder.java#L592-L597)，[捕获异常后停用音频](https://github.com/xhcoding1998/Carlink/blob/c0fd9f603602a9d4b7852e478c0e9b90c578d90f/android/app/src/main/java/com/opencarlink/receiver/DirectTsVideoDecoder.java#L522-L550)。这是可以产生同样症状的公开实例。没有证据证明 G9 采用了该代码。

## WFD 能力和封装

- [Wi-Fi Display 2.1 表 44](https://raw.githubusercontent.com/wiki/albfan/miraclecast/files/Wi-Fi_Display_Technical_Specification_v2.1_0.pdf#page=91)和[第 6.1.2 节](https://raw.githubusercontent.com/wiki/albfan/miraclecast/files/Wi-Fi_Display_Technical_Specification_v2.1_0.pdf#page=116)说明传统 `wfd_audio_codecs` 的 AAC 位 0、1、2、3 对应 2、4、6、8 声道。M3 的 `0000000F` 声明这四种模式，M4 选择 `00000004` 为 6 声道，`00000001` 为双声道。不要把声道数 6 直接填进位图。
- [wfd_route](https://raw.githubusercontent.com/wiki/albfan/miraclecast/files/Wi-Fi_Display_Technical_Specification_v2.1_0.pdf#page=60)切换主、副接收端。[wfd2_audio_playback_status](https://raw.githubusercontent.com/wiki/albfan/miraclecast/files/Wi-Fi_Display_Technical_Specification_v2.1_0.pdf#page=128)是 WFD R2 会话建立后的可选查询，可返回缓冲时长和当前播放 PTS，也可返回 `none`。没有确认 G9 提供该扩展。两者都没有作为 5.1 启动命令发送。
- [表 105](https://raw.githubusercontent.com/wiki/albfan/miraclecast/files/Wi-Fi_Display_Technical_Specification_v2.1_0.pdf#page=156)给出的 AAC 流类型为 `0x0F`，PES 标识允许 `0xC0`，描述符 `0x2B` 有条件适用。[表 109](https://raw.githubusercontent.com/wiki/albfan/miraclecast/files/Wi-Fi_Display_Technical_Specification_v2.1_0.pdf#page=162)允许一帧 ADTS 最大 2,020 字节。本次实时 5.1 的 1,031 字节低于这个值，尚无 G9 存在 1 KiB 上限的证据。
- 值得验证的兼容差异包括[传统 MPEG-2 AAC-LC ADTS 标记](https://raw.githubusercontent.com/wiki/albfan/miraclecast/files/Wi-Fi_Display_Technical_Specification_v2.1_0.pdf#page=28)和无加密时表 109 的 PES 可选头长度 7。FT 和当前发送端沿用 MPEG-4 标记 `FF F1` 与长度 5。标准还给出 [PAT/PMT 的 100 ms 间隔上限和 PID 分配](https://raw.githubusercontent.com/wiki/albfan/miraclecast/files/Wi-Fi_Display_Technical_Specification_v2.1_0.pdf#page=182)，FT 约每秒重发表，PID 分配也不同。这些差异同时存在于双声道，尚不能解释为什么只有 5.1 无声。WFD 是参照，[ICCOA 标准门户](https://www.iccoa.cn/tech/68.html)未提供本次可直接核对的 G9 厂商播放实现。
## 发送端实验

测试只使用项目自制的离线音频，未读取用户音乐。模拟车机按实车的 `AAC 0000000F 00` 声明能力。下表是诊断改动前的一组样本。把每个音频 PES 的显示时间戳 PTS 减去此前最近一个节目时钟 PCR，按 90 kHz 换算。负值表示音频包在码流中排到一个时间更晚的时钟之后。统计整个文件，包含待机和切换，不代表实际播放延迟或车机丢包数。

| 模拟器 | 发送方式 | 音频 PTS 早于最近 PCR | 中位差 | 最大音频帧含 ADTS |
|---|---|---:|---:|---:|
| Android 16 | 实时 AAC 5.1 | 250 / 288 | −94.5 ms | 1,031 B |
| Android 16 | 实时 AAC 双声道 | 250 / 288 | −87.4 ms | 519 B |
| Android 16 | 预编码 AAC 5.1 试听 | 0 / 747 | +109.3 ms | 579 B |
| Android 10 | 实时 AAC 5.1 | 242 / 278 | −96.6 ms | 1,031 B |
| Android 10 | 实时 AAC 双声道 | 268 / 302 | −101.8 ms | 519 B |
| Android 10 | 预编码 AAC 5.1 试听 | 27 / 750 | +15.4 ms | 579 B |

### 可以复现的差异

- 直接用 FFmpeg 解码接收的 TS，逐个核对左右、中置、低频、左右环绕和降混。再把 Android 16 的两份 288 帧样本分别交给 Android 10 和 16 的 MediaExtractor 和 MediaCodec，均找到 48 kHz AAC，分别得到 288 帧六声道和 288 帧双声道 PCM，音频时间戳单调增加。没有在车机上运行解码器，也没有测试 G9 的音频输出设备。
- [FT 直接传递帧时间戳](https://github.com/OneAboveAll1964/ft-app/blob/0b88c498498df0252bbd5db66747e4e155695ded/app/src/main/java/app/ft/iccoa/IccoaMediaTransport.kt#L185-L189)。CarBridge 在[实时发送前](../iccoa-tx/src/main/java/app/ft/iccoa/IccoaMediaTransport.kt)还会减掉[编码器起始延迟](../iccoa-tx/src/main/java/app/ft/iccoa/IccoaAacEncoder.kt)，本次为 2,048 个采样，即 42.7 ms。PCR 取视频 PTS，AAC 异步编码完成时已经写出更新的视频。预编码试听不经实时编码器。两种实时声道数都出现负值，仅凭这一点无法解释本次实车的模式差异。
- 对相同文件做了四组离线对照，分别只换 ADTS 的 MPEG ID 标记、只把 AAC PES 可选头从 5 补齐为 7、合并这两处变化、只把 PCR 提前 200 ms。最后一组把 Android 16 的 5.1 负差计数从 250/288 变为 0/288。每组在同一解码器上与原始 PCM 逐字节相同。文件解码不模拟实时丢帧策略，改 ID 也不等于完整的 MPEG-2 转码。没有把这些实验参数应用到手机。
- [WFD 表 110](https://raw.githubusercontent.com/wiki/albfan/miraclecast/files/Wi-Fi_Display_Technical_Specification_v2.1_0.pdf#page=163)把外层 RTP 时间戳用于发送时序。FT 与 [CarBridge 封装器](../iccoa-tx/src/main/java/app/ft/iccoa/IccoaTsMuxer.kt)按各自音视频 PTS 填写。若进一步验证时序，应区分 RTP 发送时钟、TS 节目时钟和音视频播放时间，先保持音画相对关系，避免只给音频硬加延迟。

### 把帧长和时序分开试验

用独立的 0.6.16 临时源码副本，仅改变 `AAC_51_BITRATE`，运行 [MediaLoopbackTest](../iccoa-tx/src/androidTest/java/app/ft/iccoa/MediaLoopbackTest.kt) 的 APAC 转 5.1 与解除静音用例。在两台模拟器上分别检查最终 TS 中的有效声道和声音恢复。下列数据取自媒体回环用例，与上表的应用级用例分开统计。

| 目标码率 | Android 16 最大帧 / 中位差 | Android 10 最大帧 / 中位差 | 合成音结果 |
|---|---:|---:|---|
| 384 kbps | 1,031 B / −79.4 ms | 1,031 B / −81.2 ms | 六声道与解除静音通过 |
| 320 kbps | 871 B / −79.0 ms | 861 B / −80.1 ms | 六声道与解除静音通过 |
| 256 kbps | 690 B / −80.7 ms | 690 B / −81.7 ms | 六声道与解除静音通过 |

降低码率在这段样本中减小了帧长，时序分布基本不变。帧长随内容变化，其他音乐的最大值可能不同。只有预编码 5.1 在 G9 上有声、实时 5.1 无声时，才建议先单独对照 320 kbps，再恢复 384 kbps 单独试时序。若两类 5.1 均无声，优先查共用的接收和控制环节。

## 源码诊断补充

以下变更尚未进入 0.6.16 安装包。没有新增车机请求、改变发送声道、码率、静音逻辑或双声道回退。

- [播放状态](../iccoa-tx/src/main/java/app/ft/iccoa/CarLinkSender.kt)只在真正收到 RTSP PAUSE 或控制方法 5、41 并进入暂停时，记录来源。统计标准 AUDIO 端口请求和入站控制方法 8 的次数，后者不当作确认。
- [协商记录](../iccoa-tx/src/main/java/app/ft/iccoa/IccoaAudioPath.kt)分别保留 M3 能力、手机 M4 选择与最终 M4 应答里已识别的音频字段。未返回不代表拒绝。M3 后的车机 SET_PARAMETER 仅记 `wfd_route`、`wfd_audio_codecs` 和 `wfd2_audio_codecs` 字段名，不保留原文，也不自动改流。
- [保存诊断](../app/src/main/java/dev/carbridge/AudioDiagnostics.kt)按最近一段成功发送的音频统计负差帧数、最小和最近差值、最大帧字节数。切换来源或恢复后重新计数。离线脚本覆盖整份 TS，需要把各段分开看。单元测试包含时钟回绕、写入失败和 M4 明确拒绝后回退。
- 校验解除静音时，改为从实际开声点统计低频和环绕信号，保留原有强度、有效样本数要求，另查三段间距。旧脚本固定从第 3 秒开始数，会漏掉本次 Android 10 从 2.910 秒开始的低频信号。缺声道、环绕互换、静音泄漏和过短低频样本均能被检出。
- 本轮 287 项 JVM 测试通过。Android 16 和 Android 10 分别通过 18 和 14 项应用场景，各通过 5 项 ICCOA 媒体回环。五种内置试听的接收端录制均通过 FFmpeg 声道和串音校验。补充 M4 回包记录后再次覆盖有回包、空回包、内容冲突和脱敏。应用、发送、接收模块 Lint 均为 0 错误，分别有 4、4、10 项警告。

复测可使用[现有专用模拟器步骤](M6-g9-downmix.md#在专用模拟器复测)获取两份合成 TS。另运行 `FieldTest#speakerAac51` 可导出试听文件。以下命令只读取模拟器里的测试缓存，`ANDROID_SERIAL` 应指向专用模拟器。

```sh
adb shell am instrument -w -e class 'dev.carbridge.FieldTest#speakerAac51' dev.carbridge.g9.m6.test/androidx.test.runner.AndroidJUnitRunner
adb exec-out run-as dev.carbridge.g9.m6 cat cache/AAC_51.ts > AAC_51.ts
python3 scripts/check-apac.py --transport g9-compare-6.ts g9-compare-2.ts --timing g9-compare-6.ts g9-compare-2.ts AAC_51.ts
```

[`--timing`](../scripts/check-apac.py)复用 ffprobe 的音频包位置、PTS 和长度，再按 TS 顺序读取 PCR。仅适用于项目测试生成的单节目、每个 PES 一帧的传输流。
