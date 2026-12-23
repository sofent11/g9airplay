# CarBridge 0.6.19 · G9 音频播放状态

安装包（`dist/CarBridge-G9-M6-0.6.19.apk`） · 校验值（`dist/CarBridge-G9-M6-0.6.19.apk.sha256`） · 源码（`dist/CarBridge-G9-M6-0.6.19-source.zip`） · 调试页入口（`output/screenshots/CarBridge-G9-0.6.19.png`）

**0.6.18 实车结果为 2.0 左右正常，5.1 全程无声。** 两组都没有发送方法 8。结合 [0.6.17 发出方法 8 的对照](M6-g9-aac-sink.md)，只改变这条播放器启动命令无法恢复六声道。下一步要观察 G9 在收到 5.1 后有没有推进播放时间。0.6.19 新增手动诊断，保留原音频路径。日常听歌继续用「5.1 转双声道」，G9 收到两声道。

## 下一次上车

1. 停车，调低音量，先不接 iPhone。开启「车机声音」，连接 G9。两次保持同一媒体源和音量。
2. 在「调试 → 音频诊断 → 声道试听与封装对照」选择 **AAC-LC 2.0 → A · 不发方法 8**，点「断开并准备」，回首页重连，进入调试页。
3. 确认「对照不发方法 8 · 写出 0 次」。点「播放控制」下方的 **「查询车机播放状态 → 播放一轮并查询」**。此操作会同时启动一轮测试。上方「播放一轮」只播放，单点「仅查询当前状态」可能只测到待机静音。
4. 等到本轮结束，点「记录听感」，再点右上角「保存诊断」。即使车机拒绝查询、未回复或只返回部分数值，也保留文件。保存前不要再次查询，以免覆盖本轮读数。
5. 退出试听，改选 **AAC-LC 5.1 → A · 不发方法 8**。若没有格式列表，先回首页连接一次。重新连接后按第 3、4 步另存第二份。只做这两组即可。退出试听，回首页重连恢复普通投屏。

### 怎样判断

先核对本轮音源、M4 选择、PLAY、方法 8 写出和入队均为 0、完成一轮、实际听感和「第 1 轮查询」。以 2.0 有声为对照。将两次 PTS 差值与实际读数间隔对照，缓冲大小只作辅助。

| 两份报告中观察到的结果 | 优先调查方向 |
|---|---|
| 2.0 播放时间推进，5.1 停在同一个值，尤其是缓冲上升时 | 查六声道流是否开始被消费，重点看 AAC 初始化、解码及播放器启动。两个相同值也可能来自占位或更新过慢。 |
| 两组播放时间都在推进，但仅 2.0 有声 | 查解码后是否产生非静音 PCM、声道布局、音频焦点及输出路由。车机上报播放时间仍不能确认扬声器出声。 |
| 2.0 可听但播放时间也不动，或只有缓冲、无读数、拒绝、超时、跳变 | 不能凭此判定解码失败。优先找与该车机版本匹配的接收端说明，或取得获准的车机播放器日志。 |
| 2.0 也无声、连接结束或本轮被中断 | 保留报告。先确认音量和媒体源，按普通「播放一轮」复核基准，区分查询对连接的影响。 |

## 0.6.18 的两份实车记录

Pixel 10a，G9 XOS 5.10（用户提供的版本）。取每份保存时本次投送源的计数。两组都是内置 AAC-LC 48 kHz 测试音，ADTS 为 FF F1，PES 可选头长 5 字节。iPhone、Apple Music 和 APAC 解码均未参与。

| 本次连接 | 2.0 A 不发方法 8 | 5.1 A 不发方法 8 |
|---|---:|---:|
| 诊断文件末尾编号 | 1797852959386 | 1797853067299 |
| 记录的听感 | 各方向与提示相符 | 全程无声 |
| M3 声明 | AAC 0000000F 00 | AAC 0000000F 00 |
| M4 选择 | AAC 00000001 00 | AAC 00000004 00 |
| M4 应答及播放请求 | RTSP 200，收到 PLAY | RTSP 200，收到 PLAY |
| 方法 8 入队 / 写出 / 待发 | 0 / 0 / 无 | 0 / 0 / 无 |
| 完成轮次 | 1 | 1 |
| 测试音写出帧数，含静音 | 716 | 1,449 |
| 含帧头字节数 | 67,939 | 186,371 |
| PTS 早于最近 PCR 的帧数 | 0 | 0 |
| PTS 相对最近 PCR 的最小差 | +11.1 ms | +11.1 ms |
| 最长 RTP 写入 | 3 ms | 15 ms |
| 清退 AAC 帧数 | 0 | 0 |

两组 M4 响应都未回显音频字段，均无独立 AUDIO 端口请求、车机入站方法 8 或后续音频 SET_PARAMETER 记录。RTSP 200 说明车机接受请求，无法确认它按 6 声道配置了解码器。报告后部「试听前普通投屏记录」中的方法 8、静音及 PTS 数据属于另一条连接。

从同一签名的 0.6.18 APK 读取试听素材，按每轮帧数与首帧静音填充核算。2.0 为 `54,611 + (716 − 240) × 28 = 67,939` 字节，5.1 为 `152,546 + (1,449 − 624) × 41 = 186,371` 字节。两次都与实车记录一致。总量吻合不能证明每个字节都被车机接收。

## 接收端实验

用原试听素材、上述帧数和工程的 TS 封装器重建两条流，配合合成视频。手机报告没有保存实车上的原始数据包和逐帧时序。FFmpeg 核对了 240 和 624 帧以及各方向能量，Android 10 和 16 的 MediaExtractor 取出的共 2,165 帧与重建的 AAC 一致。下表为两台模拟器的 `c2.android.aac.decoder` 输出。非空 PCM 帧包括静音段。

| 输入 | 声道数参数 | AAC 配置 ASC | 非空 PCM 帧 / 输入帧 |
|---|---:|---|---:|
| 2.0 | 2 | 1190（双声道） | 716 / 716 |
| 5.1 | 2 | 1190（双声道） | 0 / 1,449 |
| 5.1 | 6 | 1190（双声道） | 0 / 1,449 |
| 5.1 | 2 或 6 | 11B0（六声道） | 1,449 / 1,449，输出 6 声道 |

去掉 ADTS 头、按裸 AAC 配置解码时也测到了相同的固定双声道与匹配配置差异。即使能解出六路，输出层若只开放单声道或双声道，也可能中断播放。一个公开接收端示例同时具备[声明 AAC 0000000F](https://github.com/xhcoding1998/Carlink/blob/c0fd9f603602a9d4b7852e478c0e9b90c578d90f/android/app/src/main/java/com/opencarlink/receiver/RtspSinkSession.java#L87-L94)和[输出仅接受一、二声道](https://github.com/xhcoding1998/Carlink/blob/c0fd9f603602a9d4b7852e478c0e9b90c578d90f/android/app/src/main/java/com/opencarlink/receiver/DirectTsVideoDecoder.java#L592-L598)的行为。两条机制都能解释现象，尚无证据确认 G9 使用了其中哪一种。不能从投屏表现推断丹拿系统的硬件上限，也不能把六声道试听等同于原生 Atmos 渲染。

## 0.6.19 如何取样

- 仅在用户点查询且媒体已开始传输时使用当前连接。普通投屏、自动重连、普通试听默认不查。保留原 APAC 协商、自动回退、双声道混音与 A–D 封装。
- ICCOA 参考 [FT 的方法 24](https://github.com/OneAboveAll1964/ft-app/blob/0b88c498498df0252bbd5db66747e4e155695ded/app/src/main/java/app/ft/iccoa/IccoaService.kt#L189)和[配置响应字段定义](https://github.com/karllee830/CarBridge/blob/d309f85fc8aa3c5353c1e78f037ad682b0dd5f5d/crates/carlink-proto/proto/carlink.proto#L329-L356)。通过现有控制通道请求配置信息，仅从已验证控制通道的方法 25 响应中提取字段 17 的数字版本前缀。其余配置内容不写入诊断。等待上限 3 秒，同一连接已获得版本时复用。SDK 数字本身不表示协议支持范围。
- 参照 [Wi-Fi Display 2.1 §6.1.27](https://raw.githubusercontent.com/wiki/albfan/miraclecast/files/Wi-Fi_Display_Technical_Specification_v2.1_0.pdf#page=128)，用 RTSP GET_PARAMETER 读取 `wfd2_audio_playback_status`。缓冲以毫秒表示，播放 PTS 取十位十六进制值的高 33 位，按 90 kHz 换算。低位异常时保留原值，不强行换算。G9 是否实现这个扩展还需实测。
- 同步试听在约 1.5 秒时首次查询。首个应答有有效数值时，目标间隔 2.048 秒再查一次。「仅查询当前状态」立即取第一次。每次等候回复最多 1.8 秒。记录的是收到结果的时刻。缺字段、无数值、实际为零、拒绝、超时、中断分开呈现。RTSP 心跳与查询用独立的请求序号。
- 界面结果示例（`output/screenshots/CarBridge-G9-0.6.19-result.png`）使用模拟 RTSP 车机。模拟器没有 ICCOA 控制通道，因此 SDK 一栏显示「查询未入队」。示例数值仅用来检查界面和保存功能。

## 验证与复现

本次选定的 303 项 JVM 测试通过。Android 10 和 16 各通过 33 项原有应用测试和 3 项查询测试，两台各校验 13 组试听录制。Android 14 完成 5 项媒体回环及从 0.6.18 到 0.6.19 的签名版覆盖更新，重启应用后保留「5.1 转双声道」。模拟车机覆盖时间戳推进、静止、不回复、暂停和恢复，另有单元和套接字测试覆盖版本字段、拒绝、迟到应答和时间戳回绕。真实 G9 的方法 25 和播放读数尚未验证。

额外并行压力测试时，第三台模拟器有一次 5.1 的帧间隔达到 149.3 ms，原测试音调度器跳过了 6 帧。校验脚本检出缺口，同台单独重跑完整。部分模拟器录制也出现 PTS 早于 PCR，两份实车试听均为 0 帧。本版保持原有时间策略，避免更改对照条件。

在一次性 SDK 模拟器先完成 [0.6.18 的 11 组采集](M6-g9-aac-sink.md#复现)，沿用其 `device`、`runner` 和 `captures`，使用 0.6.19 的 debug 和 androidTest 包。下面的校验要求模拟车机预设的两组读数，不能用于推断实车是否出声。

```sh
adb -s "$device" shell am instrument -w -e class 'dev.carbridge.FieldTest#speakerAac20PlaybackStatus,dev.carbridge.FieldTest#speakerAac51PlaybackStatus,dev.carbridge.FieldTest#optionalQueryTimeoutAndPauseKeepOrdinaryStreamAlive' "$runner"
for name in AAC_20_QUERY AAC_51_QUERY
do
  for ext in ts txt
  do
    adb -s "$device" exec-out run-as dev.carbridge.g9.m6 cat "cache/$name.$ext" > "$captures/$name.$ext"
  done
done
python3 scripts/speaker-check.py --streams "$captures" --compare --without-method8 --playback-status
```
