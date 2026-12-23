# G9 实车诊断 · CarBridge 0.6.19 与车端 SDK 2.0.4

**相同试听设置下，2.0 左右声道正常，5.1 全程无声。** G9 对两组播放状态查询都回了 RTSP 200，都没提供缓冲量或播放时间戳。继续重复相同查询难以定位问题。日常播放建议保持「5.1 转双声道」，车机收到双声道。

## 本次记录

2026-12-21 22:52（UTC+8），Pixel 10a，CarBridge 0.6.19-m6（24），G9 XOS 5.10（用户提供）。核对了手机 Download 中 `CarBridge-G9-1797864765995.txt` 与只读副本的 SHA-256。下表取自同一个文件的两个不同连接。原件保留在手机。

| 项目 | 2.0 基准 | 5.1 试听 |
|---|---|---|
| 记录位置 | 第 71–78 行，已完成的试听摘要 | 第 1–50 行，保存时的本次投送 |
| 测试源 | AAC-LC 2.0 · A · 不发方法 8 | AAC-LC 5.1 · A · 不发方法 8 |
| M4 参数应答 | 200 | 200，收到 PLAY，音频字段未回显 |
| 播放器方法 8 | 入队 0，写出 0，无待发 | 入队 0，写出 0，无待发 |
| 手机写出，含等候静音 | 1,765 帧 | 1,122 帧，172,964 字节 |
| 记录的结果 | 1 轮，各方向与提示相符 | 1 轮，全程无声 |
| 车端 SDK 数字部分 | 2.0.4 | 2.0.4 |
| 最近一次播放状态应答 | 32 ms，RTSP 200，缺字段 | 66 ms，RTSP 200，缺字段 |

**最近一次回复没有可比较的数值。** 5.1 在会话开始后 13.981 秒点播放，随后第 4.934 秒和第 8.883 秒各发起一次「当前播放」查询，都在 13.312 秒的试听轮次内。[查询逻辑](../iccoa-tx/src/main/java/app/ft/iccoa/IccoaPlaybackProbe.kt#L76-L106)只保存最近一次查询，首个应答有数值才安排第二次采样。文件里只有最后一次查询的应答详情，不能推断第一次回复了什么。32 ms、66 ms 是查询耗时。2.0 摘要没有独立的完整时间线。

**查询落点有一个限制。** 按[测试音时间表](../scripts/speaker-check.py#L37-L46)和重建解码的 PCM 对时，4.934 秒落在右前与中置之间，8.883 秒落在低频与左环绕之间，两处前后各 10 ms 的样本峰值均为 0。这是手机测试音的预留间隔，仍持续发送 AAC 帧。实际车端播放位置未知，不能将缺字段归因于间隔，也无法用间隔解释整轮无声。

无需专程重测。若下次停车顺便排除时机影响，只需选 5.1 A 不发方法 8，重连后直接点「查询车机播放状态 → 播放一轮并查询」。首个请求目标时刻为 1.500 秒，落在左前提示音内。等结束后记录听感并保存，避免另一次手动查询覆盖读数。若仍缺字段，继续查询同一项的价值很低。

**静音记录属于另一条连接。** 第 51–70 行是试听前普通投屏，含 688 块全零的编码前 PCM、一次启动指令和 303/644 帧的 PTS 负差。内置试听直接发送预编码音频。这次 5.1 不经过 iPhone、Apple Music、APAC 或实时 AAC 编码器。[报告生成逻辑](../app/src/main/java/dev/carbridge/BridgeService.kt#L730-L781)会同时附上前一连接和历史试听。

## 能排到哪一步

- G9 的 M3 声明为 `AAC 0000000F 00`。5.1 的 M4 选择为 `AAC 00000004 00`，对应 48 kHz、6 声道。RTSP 200 和 PLAY 只确认会话进入播放状态。未观察到车端独立 AUDIO 端口请求或后续音频设置。已打开车机声音，最长 RTP 写入 10 ms，清退 0 帧，传输与编码警告 0。1,122 帧的音频 PTS 均晚于最近写出的 PCR，最小差 +10.7 ms。这些均为手机侧记录。
- 从签名 APK 核对 0.6.18 和 0.6.19 两份对应素材，逐字节一致。按[试听调度器](../demo-source/src/main/java/dev/carbridge/demo/SpeakerSweep.kt#L49-L77)的规则，5.1 一轮 624 帧为 152,546 字节，其余 498 帧各 41 字节，合计正好 172,964 字节。2.0 摘要没有字节总数，无法做同等核对。
- [0.6.17 的 A–D 对照](M6-g9-aac-sink.md)和 [0.6.18 不发方法 8 的对照](M6-g9-playback-status.md)均未恢复六声道。结合这次结果，优先检查车端 AAC 初始化、六声道输出策略和音频路由。目前无法区分车端未解出 PCM、解出后未交给播放器、播放器未路由到扬声器等情况。也没有证据说明丹拿硬件只能播放双声道。

## 离线复核

从 0.6.19 APK 中的 ADTS 测试音和本次帧数重建两条流。5.1 按点击时刻估计轮前静音 254 帧、轮后 244 帧。2.0 摘要缺时间明细，轮前 256 帧静音为实验设定。视频用合成黑场，1532×1012、30 fps，用项目的 [IccoaTsMuxer](../iccoa-tx/src/main/java/app/ft/iccoa/IccoaTsMuxer.kt) 封装。重建流未还原实车网络和逐帧时序，也没有从车机采集音频。

Android 10、16 的 MediaExtractor 均从重建的原封装中提取到 1,765 个双声道和 1,122 个六声道访问单元，与输入数据逐字节一致。FFmpeg 独立解码核对了各声道能量和顺序。以下是模拟器 `c2.android.aac.decoder` 的输出，非空 PCM 缓冲包含静音帧。

| 5.1 输入的接收端设置 | Android 10 | Android 16 |
|---|---|---|
| AAC 初始化配置固定双声道 `11 90`，声明声道数 2 或 6 | 0 / 1,122 | 0 / 1,122 |
| AAC 初始化配置为六声道 `11 B0`，声明声道数 2 或 6 | 1,122 / 1,122，六路均有信号 | 1,122 / 1,122，六路均有信号 |
| 正确配置六声道，另请求最多输出两声道 | 仍输出 6 声道，有信号 | 输出 2 声道，有信号 |

在同一套实验中，正常 2.0 配置输出 1,765 / 1,765。正确初始化后再请求降混与最初就按双声道解释 5.1 流，行为有明显区别。[Android 输出声道上限选项](https://developer.android.com/reference/android/media/MediaFormat#KEY_AAC_MAX_OUTPUT_CHANNEL_COUNT)在两台模拟器上的表现不同。没有据此推定 G9 使用哪一种实现。

另用 [FFmpeg 的 AAC PCE 选项](https://ffmpeg.org/doxygen/trunk/aacenc_8c_source.html)从相同测试信号生成码流内声道表，分别测试只在首帧携带和等待时重复首帧。两种方式都能由 FFmpeg 还原方向。两台模拟器的 TS 提取器打开这两种流都报错，直接给解码器输入时固定双声道配置依旧无法解出六声道。没有把这项实验加到实车 APK。

## SDK 2.0.4 能说明什么

[程序仅保留 SDK 字段的数字前缀](../iccoa-tx/src/main/java/app/ft/iccoa/IccoaPlaybackProbe.kt#L109-L123)，不保留构建号。[公开样本的配置响应](https://github.com/deku772/QPlay/blob/92dc5e5cc812a35fbbb3fabced80f7586554f01b/decompiled-sdk/sources/com/ucar/vehiclesdk/control/ControlManager.java#L861)填入 SDK 版本，其[构建定义](https://github.com/deku772/QPlay/blob/92dc5e5cc812a35fbbb3fabced80f7586554f01b/decompiled-sdk/sources/com/ucar/sdk/BuildConfig.java#L10-L11)分别定义了 SDK 和协议版本。这个样本是 1.5.3，其中 [WFD 回调把非单声道映射到双声道](https://github.com/deku772/QPlay/blob/92dc5e5cc812a35fbbb3fabced80f7586554f01b/decompiled-sdk/sources/com/ucar/vehiclesdk/cast/CastManager.java#L37-L42)，[AAC 解码器使用固定的双声道配置](https://github.com/deku772/QPlay/blob/92dc5e5cc812a35fbbb3fabced80f7586554f01b/decompiled-sdk/sources/com/ucar/vehiclesdk/player/AudioPlayerV2.java#L310-L324)。可复现本次症状的具体机制有了参考，但不能当作 G9 2.0.4 的实现证据。

[OpenXPlay 的兼容记录](https://openxplay.org/head-units)中有小鹏 G6 的 Carlink v2.0.4，列出的验证结果是 H.264、H.265 画面。[FT 的 M4 音频请求](https://github.com/OneAboveAll1964/ft-app/blob/e9782ddc00f459a55f38fbea7a844fb0dc0eb3ed/app/src/main/java/app/ft/iccoa/IccoaRtsp.kt#L229)仍选择双声道。两者均无法证明 G9 已支持六声道投屏。[杜比与 ICCOA 公告](https://news.dolby.com/zh-CN-CN/276427-iccoa-carlink/)提到的是兼容车型、Carlink v3.4 及以上和 QQ 音乐的特定合作场景。不能将 SDK 数字前缀直接与其版本门槛比较，也不能把这次 AAC-LC 5.1 测试等同于原生 Atmos 渲染。

## 值得向车机侧确认的内容

若能获得车机支持团队协助，可直接提供下列复现信息。无须提供手机身份、配对数据或完整日志。

> 小鹏 G9，XOS 5.10，车端 ICCOA SDK 返回 2.0.4。ICCOA 无线投屏测试 AAC-LC 48 kHz，2.0 左右正常、5.1 全程无声。车端声明 AAC 0000000F 00，选择 AAC 00000004 00 后返回 RTSP 200 并请求 PLAY。MPEG-TS 音频类型 0x0F，ADTS 声道配置 6。请确认这个版本的投屏音乐通道是否支持六声道 AAC，是否需要额外能力协商。若支持，烦请核实接收时实际采用的 AAC 初始化配置、解码输出声道数、PCM 是否有信号，以及播放通道的声道掩码、创建结果和输出路由。

未向外部发送反馈。手机上的 0.6.19、配对、音频偏好和诊断原件均未改动。
