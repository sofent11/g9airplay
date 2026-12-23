# CarBridge 0.6.18 · G9 播放器启动对照

安装包（`dist/CarBridge-G9-M6-0.6.18.apk`） · APK 校验（`dist/CarBridge-G9-M6-0.6.18.apk.sha256`） · 源码（`dist/CarBridge-G9-M6-0.6.18-source.zip`） · 调试页示例（`output/screenshots/CarBridge-G9-0.6.18.png`）

**最值得查的是 G9 投屏播放器如何启动、如何初始化 AAC 解码器。** 这次把 iPhone 和 APAC 解码移出测试链路，依旧只有双声道有声。改变 ADTS 标记和 PES 补齐方式没有改善。手机日志能确认发送行为，无法确认 G9 内部采用的代码或最终输出。日常使用仍建议「5.1 转双声道」，车机收到的是双声道。

## 下一次上车只做两组

1. 停车，先调低音量，不接 iPhone。打开「车机声音」并连接 G9。保持两次的音量、车机媒体源和音效设置相同。
2. 在「调试 → 音频诊断 → 声道试听与封装对照」选 **AAC-LC 2.0**，点最后的 **「A · 不发方法 8」**，确认「断开并准备」。回首页重新连接车机，再回到调试页。
3. 看见「对照不发方法 8 · 写出 0 次」后，点「播放一轮」。等左右两声道结束，点「记录听感」，再点「保存诊断」。如果没听见，也记录「全程无声」。
4. 点「退出试听」。重新进入格式选择，改选 **AAC-LC 5.1 → A · 不发方法 8**。如果没有格式列表，先回首页连接一次。按相同步骤重新连接并播放，等左前、右前、中置、低频、左环绕、右环绕结束，记录听感并另存第二份诊断。
5. 退出试听，回首页恢复普通投屏。两次对照不修改日常音乐偏好。无需重复 B、C、D 或 7.1。

这两组都使用原版 A 的 48 kHz AAC-LC、ADTS FF F1、PES 可选头 5 字节。仅停用本次连接中手机发往车机的 ICCOA 方法 8 启动、暂停和恢复。保留 RTSP PLAY/PAUSE、媒体传输和入站消息记录。手机不再提供「请求暂停 / 恢复」按钮，仍可手动播放测试音或静音。选项在退出或断开试听后失效。

**先确认对照有效。** 在每份报告的本次投送源下，确认 M4 选择、RTSP 200、PLAY 已收到、声音开启、完成一轮、有音频帧、方法 8 写出和入队均为 0 且无待发。入站方法 8 另计。不要拿「试听前普通投屏记录」里的播放器启动当成本次写出。

| 2.0 不发方法 8 | 5.1 不发方法 8 | 下一步判断 |
|---|---|---|
| 有声 | 有声 | 优先复查普通 5.1 A 与不发方法 8 的差异。再核对每个方向，排除车机内部降混后才考虑用于音乐。 |
| 有声 | 无声 | 方法 8 缺失不会阻止双声道播放。省略该命令仍未打通六声道，应查接收端 AAC 配置、声道布局及音频输出策略。 |
| 无声 | 无声 | 对照没有建立可发声的基准。可能依赖方法 8 来启动或取得音频焦点。用普通 2.0 A 复核，无法据此判定解码器。 |
| 无声 | 有声 | 核对本次连接和音源，交换顺序复测，检查前次播放器是否未释放。 |

任何「部分有声」都要按实际听感记录。逐声道识别音不携带 Atmos 元数据，六路可听也不能单独证明原生全景声渲染。

## 0.6.17 的九份实车诊断

2026-12-21，Pixel 10a，G9 XOS 5.10。按保存时间排序，只统计本次试听段。两个 2.0 A 分别在多声道测试前后，听感均与方向提示相符。7.1 保存了 A、B、D 三份。

| 本地时间 | 试听 | M4 中的 AAC 位图 | 已写出帧数 | 含静音的音频字节 | 最小 PTS − 最近 PCR | 记录听感 |
|---|---|---|---:|---:|---:|---|
| 18:33:08 | 2.0 A | 00000001 | 1,252 | 82,947 | +10.8 ms | 方向相符 |
| 18:34:16 | 5.1 A | 00000004 | 1,243 | 177,925 | +11.4 ms | 全程无声 |
| 18:35:12 | 5.1 B | 00000004 | 1,119 | 172,841 | +10.9 ms | 全程无声 |
| 18:36:11 | 5.1 C | 00000004 | 1,055 | 170,217 | +12.7 ms | 全程无声 |
| 18:37:00 | 5.1 D | 00000004 | 1,139 | 173,661 | +10.6 ms | 全程无声 |
| 18:37:54 | 7.1 A | 00000008 | 1,218 | 240,512 | +11.2 ms | 全程无声 |
| 18:38:41 | 7.1 B | 00000008 | 1,110 | 237,164 | +10.1 ms | 全程无声 |
| 18:39:36 | 7.1 D | 00000008 | 1,160 | 238,714 | +10.8 ms | 全程无声 |
| 18:40:21 | 2.0 A | 00000001 | 760 | 69,171 | +10.9 ms | 方向相符 |

- 九次车机 M3 均声明 `AAC 0000000F 00`。M4 均获 RTSP 200，但应答未回显所选音频字段。车机均发来 PLAY，没有观察到后续音频 SET_PARAMETER、AUDIO 端口请求或入站方法 8。车机响应没有提供解码成功的证据。
- 每次手机均入队并写出一次方法 8 启动，字段 4 分别填 2、6、8。没有手机请求暂停或恢复的记录。各次「车机声音」开启，无音频清退、传输或编码警告。最长一次 RTP 写入为 14 ms。10,056 帧里没有音频 PTS 早于最近已写 PCR 的情况。
- 从已安装的 0.6.17 同版本 APK 核对试听素材。2.0、5.1、7.1 一轮各含 240、624、816 帧，对应 54,611、152,546、228,050 字节。等候时重复首帧静音，分别每帧 28、41、31 字节。按「一轮字节数 + 额外帧数 × 静音帧长度」计算，九份报告逐一吻合。例如 5.1 A 为 152,546 + (1,243 − 624) × 41 = 177,925 字节。
- 用这些素材、封装和帧数重建等量测试流，前后静音分配按点击时刻估算，视频用合成画面。Android 10 和 16 分别从 MPEG-TS 中提取全部 10,056 帧，AAC 数据与重建输入一致，时间戳递增。FFmpeg 解码的测试音能量和顺序正常。重建流不能替代 G9 接收端抓包。

## 为什么做播放控制对照

公开的 [CarLink 协议实现](https://github.com/karllee830/CarBridge/blob/d309f85fc8aa3c5353c1e78f037ad682b0dd5f5d/crates/carlink-proto/proto/carlink.proto#L250-L257)把方法 8 的字段 4 解释为通道枚举。一个公开的车端 SDK 样本中，[控制通道](https://github.com/deku772/QPlay/blob/92dc5e5cc812a35fbbb3fabced80f7586554f01b/decompiled-sdk/sources/com/ucar/vehiclesdk/control/ControlManager.java#L90-L98)只显式映射单声道和双声道，其他值返回 −1。所以手机写入 6 并不能证明接收端按六声道配置播放器。0.6.18 保留普通组的原始发送值，诊断改为显示「字段 4」。

同一份样本还会从 [WFD 音频初始化回调](https://github.com/deku772/QPlay/blob/92dc5e5cc812a35fbbb3fabced80f7586554f01b/decompiled-sdk/sources/com/ucar/vehiclesdk/cast/CastManager.java#L37-L42)获取媒体格式，并[触发音乐播放启动](https://github.com/deku772/QPlay/blob/92dc5e5cc812a35fbbb3fabced80f7586554f01b/decompiled-sdk/sources/com/ucar/vehiclesdk/UCarAdapter.java#L603-L609)。这给了我们一个可验证的假设，车机可能在没有手机启动命令时自行建播放器。但这个回调也把非单声道映射到双声道，省略方法 8 并不保证多声道有声。

该样本的 [AAC 解码器](https://github.com/deku772/QPlay/blob/92dc5e5cc812a35fbbb3fabced80f7586554f01b/decompiled-sdk/sources/com/ucar/vehiclesdk/player/AudioPlayerV2.java#L310-L324)固定设置 `csd-0 = 11 90`。这是 AAC-LC、48 kHz、双声道的初始化配置。公开样本来自其他项目，无法确认 G9 使用相同版本。Android [MediaCodec 配置说明](https://developer.android.com/reference/android/media/MediaCodec#CSD)、[ADTS 输入说明](https://developer.android.com/reference/android/media/MediaFormat#KEY_IS_ADTS)以及 [AOSP 软解码实现](https://android.googlesource.com/platform/frameworks/av/+/refs/heads/main/media/codec2/components/aac/C2SoftAacDec.cpp#618)说明了为什么还要单独检验解码初始化配置。

## 解码器实验

分别用 Android 10 和 16 模拟器的 `c2.android.aac.decoder` 解码上述重建音频，保持同一份 ADTS 数据不变，独立改变 `channel-count` 和 `csd-0`。下表为每个系统的非空 PCM 输出缓冲区数，两套结果一致。

| AAC 输入 | 总帧数 | 两项固定双声道 | 只改声道数 | 只改 AAC 配置 | 两项都匹配 |
|---|---:|---:|---:|---:|---:|
| 2.0 | 2,012 | 2,012 | 2,012 | 2,012 | 2,012 |
| 5.1 | 4,556 | 0 | 0 | 4,556 | 4,556 |
| 7.1 | 3,488 | 0 | 0 | 3,488 | 3,488 |

5.1 对应 `11 B0`，7.1 对应 `11 B8`，后者的声道配置编号 7 表示 8 个输出声道。表中的 0 表示没有返回非空 PCM 缓冲区。正确配置能恢复实际有信号的 PCM。把发送端的六声道流标为双声道无法改变接收端的初始化逻辑，当前版本不这样做。

## 0.6.18 工程验证

`dev.carbridge.g9.m6`，`0.6.18-m6`（23）。签名、权限、原生库及 6 段试听素材与 0.6.17 一致。Pixel 10a 已从 22 覆盖升级至 23，包管理器中的应用 ID、首次安装时间保留，回读 APK 的 SHA-256 与发布包相同。没有清除数据或替用户选择音频模式。另在 Android 14 模拟器预先选中「5.1 转双声道」，升级后两次启动均保留该选项。

| 检查 | 结果 |
|---|---|
| 本地单元测试 | 295 项通过，含接收端相关的 92 项定向测试。六个模块 debug 和应用 release 的 Lint 无错误，已有警告仍在。 |
| 试听和投屏回归 | Android 10 和 16 各通过 14 项试听及控制、19 项音乐与投屏用例。Android 14 也通过新增的两种试听和跨连接恢复测试。 |
| 码流与控制 | 两组新试听分别与 A 的 240 帧、624 帧逐字节吻合。Android 和 FFmpeg 均能解码、核对方向。模拟车机提供 RTSP 与媒体通道，未提供 G9 的真实播放控制通道。另用状态机测试检查可写、延迟建立、重连和重试时都不会主动发送方法 8。 |
| APAC 和解除静音 | Android 10、14、16 各通过 5 项媒体回环检查。六声道输出、降混、静音解除后信号均经独立解码验证。 |
| 解码器配置复测 | 三个系统分别用 APK 内完整的 2.0、4.0、5.1、7.1 素材执行 13 种配置，结果一致。5.1 全文件 673 帧，固定双声道配置无 PCM，正确配置输出 4,134,912 个 16 位采样值。全文件包含一轮之外的静音尾部。 |

**时序限制。** 实时编码回环仍可观察到音频 PTS 落后最近 PCR，双声道和六声道均有。Android 10 模拟器的一次新试听中，2.0 和 5.1 最小差分别为 −9.7、−5.4 ms，音频内容仍完整。上表九次实车试听未见此现象。为了只改变播放器控制，本版没有调整时间戳或缓冲策略。

### 复现

[接收端配置测试](../app/src/androidTest/java/dev/carbridge/AacSinkTest.kt)仅在 SDK 模拟器运行，直接解码 APK 内的合成 ADTS 素材，无扬声器播放。用一台已安装 debug 和 androidTest 包的一次性模拟器执行以下命令，按实际端口调整 `device`。

```sh
device=emulator-5662
test "$(adb -s "$device" shell getprop ro.hardware | tr -d '\r')" = ranchu || exit 1
runner=dev.carbridge.g9.m6.test/androidx.test.runner.AndroidJUnitRunner
adb -s "$device" shell am instrument -w -e class dev.carbridge.AacSinkTest "$runner"
adb -s "$device" exec-out run-as dev.carbridge.g9.m6 cat cache/aac-sink.txt
```

运行[原来的九组媒体测试](M6-g9-audio-trials.md#工程验证)，保留同一 `captures` 目录，再加入两组对照。校验脚本会同时核对媒体文件和本次报告，排除前一连接的控制记录。

```sh
adb -s "$device" shell am instrument -w -e class 'dev.carbridge.FieldTest#speakerAac20WithoutMethod8,dev.carbridge.FieldTest#speakerAac51WithoutMethod8,dev.carbridge.FieldTest#comparisonHistoryAndDownmixSurviveSeparateConnections' "$runner"
for name in AAC_20_WFD AAC_51_WFD
do
  for ext in ts txt
  do
    adb -s "$device" exec-out run-as dev.carbridge.g9.m6 cat "cache/$name.$ext" > "$captures/$name.$ext"
  done
done
python3 scripts/speaker-check.py --streams "$captures" --compare --without-method8
```
