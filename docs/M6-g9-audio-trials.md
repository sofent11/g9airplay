# CarBridge 0.6.17 · G9 音频对照

安装包（`dist/CarBridge-G9-M6-0.6.17.apk`） · APK 校验（`dist/CarBridge-G9-M6-0.6.17.apk.sha256`） · 源码（`dist/CarBridge-G9-M6-0.6.17-source.zip`） · 模拟车机调试页（`output/screenshots/CarBridge-G9-0.6.17.png`）

针对 G9 XOS 5.10 上「5.1 转双声道」有声、独立多声道试听无声的问题。先确认同一条试听路径的双声道能出声，再分别检查声道数、播放控制和封装。前次记录见[实车诊断与 FT 核对](M6-ft-audio.md)。

## 第一次只做两组

1. 停车后调低车机音量。先不接 iPhone，打开 Pixel 上的「车机声音」，从首页连接 G9。音乐模式可保持「5.1 转双声道」。
2. 打开「调试 → 音频诊断 → 声道试听与封装对照」。列表只显示车机本次声明的格式。选「AAC-LC 2.0 · 双声道基准」和「A · 原封装」，点「断开并准备」。
3. 回首页重新连接车机，在「调试」点「播放一轮」。先听左前再听右前。开头约一秒静音，结束后继续送静音帧。点「记录听感」，再点右上角「保存诊断」，保存到 Download。
4. 点「退出试听」，继续选择「AAC-LC 5.1」和「A · 原封装」，准备后重新连接、播放、记录并保存。顺序为左前、右前、中置、低频、左环绕、右环绕。低频不对应唯一的物理扬声器。

## 根据结果继续

| 现场结果 | 下一步 |
|---|---|
| 2.0 A 也无声 | 先核对车机媒体音量、首页声音开关和「播放控制」。试一次下方的暂停、恢复，再播放一轮。先保存这组诊断，暂缓多声道排列测试。 |
| 2.0 A 有声，5.1 A 无声 | 先在 5.1 A 的同一条连接测试播放控制。若仍无声，按 B、C、D 分别重新连接试听。只换封装，音量和声道数保持一致。 |
| 某组 5.1 能出声 | 记录是否各方向均与画面一致。重测 A，再测有声的那组，排除重连本身的影响。 |
| 需要复核 7.1 | 车机声明 8 声道时选择 7.1 A。最后四段依次提示左侧、右侧、左后、右后。若对应关系不同，按实际方向记录。 |

**播放控制对照**　在一轮结束并记录听感后，点「请求暂停」，确认手机写出暂停，再点「请求恢复」，确认写出恢复后重播并再次记录。两次操作都只控制 ICCOA 播放器，保持 RTSP 会话、声道数和静音帧传输。若显示「等待控制通道」或「已入队，等待写出」，先保存这一状态。静音、车机暂停和正在播放测试音时，手机不会发起额外的手动控制。

**结束后**　点「退出试听」，回首页连接 G9，再插入 iPhone。试听不修改音乐偏好。日常「5.1 转双声道」仍可接收 APAC 5.1 并混为双声道发往 G9。「自动 5.1」原有协商和双声道回退保持不变。车机同意六声道但实际静音时，发送端无法自动识别该情况。

## 四种 AAC 封装

| 选项 | ADTS 开头 | PES 可选头 | 相对 A 的变化 |
|---|---|---:|---|
| A 原封装 | FF F1 | 5 B | 与日常发送相同 |
| B 仅 PES 补齐 | FF F1 | 7 B | PTS 后补两个 FF，并更新 PES 长度 |
| C 仅改 ADTS 标记 | FF F9 | 5 B | 只改 MPEG ID 位 |
| D 两项同时改 | FF F9 | 7 B | B 与 C 合并 |

同一声道数使用同一段 48 kHz AAC-LC 预编码测试音。改 ID 不涉及转码。四种方式均使用相同的音频 PID、流类型和播放器声道数。AC-3 沿用原封装。所有对照限于独立试听会话，普通投屏与 Apple Music 都不使用 B、C、D。

## 如何看诊断

- 先看「投送源」和「试听封装」，再核对 M3 声明、M4 选择、实际应答字段、PLAY 以及测试音帧数。M4 的 200 和 PLAY 不能证明扬声器出声。
- 方法 8 区分等待控制通道、已入队和本机写出。写出顺序及车机指令各保留最近 8 条。入站方法 8 的含义未确认，单独计数。报告还包含 AUDIO 端口请求数、音频时间戳与 PCR 的差值及最大音频帧长度。
- 「试听前普通投屏记录」属于早先的普通连接。「其他已完成的试听」在同一服务内按格式和封装保留最近一次完成的结果，未完成的连接不会覆盖已完成的记录。建议每组退出前单独保存，以保留该组完整的控制时序和听感。

## 工程验证

2026-12-21，`dev.carbridge.g9.m6`，`0.6.17-m6`（22）。与 0.6.16 的签名、权限和原生库一致。Android 14 模拟器在旧版选中「5.1 转双声道」，覆盖升级后重新打开，首页仍选中该模式。

| 验证 | 结果 |
|---|---|
| JVM 与 Lint | 292 项测试通过，含接收端相关的 92 项定向测试。六个模块的 debug 检查和应用 release 检查均无错误，已有警告仍在。 |
| Android 10 和 16 的应用测试 | 每台通过 12 项试听与控制用例、19 项投屏与音乐回归用例。验证了跨连接保留不同封装的听感、暂停和恢复、退出试听后恢复降混。 |
| Android 10 和 16 的媒体回环 | 每台通过 5 项测试，独立解码确认 APAC 转六声道、降混双声道、解除静音后各声道信号。 |
| 模拟车机接收端 | 每台取回 9 份 TS。5.1 A、B、C、D 每组的 624 帧均与源文件逐帧匹配，只有预期的头部字段不同。误用其他组的校验参数时，脚本能检出不匹配。 |

18 份试听报告的音频队列清退均为 0。Android 10 模拟器启用了兼容画面，Android 16 偶有编码警告。在独立的临时构建中复测 5 组，只记录警告来自哪个源码位置。重现的警告分别来自 H.264 编码器选择、兼容回退和画面编码延迟。若看到「车屏为兼容画面」，请按手机上的声道提示判断方向。正式 APK 仍只统计警告数量。

7.1 旧样本依赖 PCE，部分 Android TS 提取器无法打开。新样本实际编码八路测试音，使用 ADTS 配置 7。Android 10 和 16 的模拟器提取阶段都报告数值 7，解码输出均为 48 kHz、8 声道 PCM。两台模拟器的侧、后声道顺序一致，其他解码器对配置 7 的映射可能不同。测试没有覆盖真实 G9 的解码、声音路由和物理扬声器，也没有验证杜比全景声渲染。

在[项目专用模拟器](M6-g9-downmix.md#在专用模拟器复测)中安装 debug APK 和应用测试包。使用 `adb -s` 指定一次性模拟器，以下命令只用于该模拟器。测试会切换应用设置并生成合成音视频。

```sh
device=emulator-5662
adb -s "$device" shell am instrument -w -e class 'dev.carbridge.FieldTest#speakerAac20,dev.carbridge.FieldTest#speakerAac40,dev.carbridge.FieldTest#speakerAac51,dev.carbridge.FieldTest#speakerAac51Padded,dev.carbridge.FieldTest#speakerAac51Id,dev.carbridge.FieldTest#speakerAac51Both,dev.carbridge.FieldTest#speakerAac71,dev.carbridge.FieldTest#speakerAc340,dev.carbridge.FieldTest#speakerAc351' dev.carbridge.g9.m6.test/androidx.test.runner.AndroidJUnitRunner
captures=$(mktemp -d)
for name in AAC_20 AAC_40 AAC_51 AAC_51_B AAC_51_C AAC_51_D AAC_71 AC3_40 AC3_51
do
  adb -s "$device" exec-out run-as dev.carbridge.g9.m6 cat "cache/$name.ts" > "$captures/$name.ts"
done
python3 scripts/speaker-check.py --streams "$captures" --compare
```

[Android 回归测试](../app/src/androidTest/java/dev/carbridge/SpeakerDecoder.kt)直接用 MediaExtractor 和 MediaCodec 解码接收的 AAC 传输流，校验每段主声道、能量、串音和时间戳。媒体模拟器不提供真实 G9 播放控制通道。方法 8 的状态机、发送队列和写出顺序另用单元测试覆盖。

[独立校验脚本](../scripts/speaker-check.py)需要 FFmpeg 和 ffprobe。直接运行可验证内置文件，使用上面的参数可复核实际 PES 和每一帧 AAC 载荷。2.0、4.0、5.1、7.1 的单轮帧数分别为 240、432、624、816。7.1 使用 FFmpeg 严格解码模式检查配置 7。重新生成素材的 `--generate` 还需要 macOS 的 afconvert，日常编译直接使用已提交的音频文件。
