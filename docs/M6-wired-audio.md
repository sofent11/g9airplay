# 有线 CarPlay 能否接收 Apple Music 多声道

> 本文记录 0.6.6 的限制。0.6.7 已接入 APAC 5.1 解码和 ICCOA 多声道发送，见[新版本验证说明](M6-APAC.md)。

2026-12-20 · CarBridge 0.6.6-m6 · iPhone 经 USB 接 Pixel 10a，Pixel 经 ICCOA 接 G9 XOS 5.10

**兼容的有线 CarPlay 接收机可以播放 Apple Music 空间音频。当前 CarBridge 的音乐接收、混音和普通投屏发送三处都限制在最多两声道。** 本次新增离线测试、复现工具和研究记录，未改动产品代码或实车测试 APK。真实 iPhone 的输出选择和 G9 车内出声仍待核对。

## 怎么读这次实车结果

在 Apple Music 播放期间保存的[音频诊断](M6-audio.md)中，先看「车机声明」，再看「iPhone 输入」和「手机发送」。

| 实车观察 | 判断和下一步 |
|---|---|
| iPhone 输入为双声道 | 当前接收端就只提供了最多两声道的选项。这次协商不能测出 iPhone 的能力上限。|
| 原始格式未知、未播放的音频流 | 保留对应编号、采样率和声道数。兼容解码可能显示两声道，不能由此反推源格式。|
| G9 的已识别模式都为 2 声道 | 先查投屏通道是否另有多声道入口。只改 iPhone 接收侧也无法让目前这条输出路径变成独立环绕。|
| G9 未返回音频列表或仅返回未知字段 | 能力未定。当前解析器只解读传统 WFD 音频字段，无法由此认定整台车只有双声道。|
| G9 声明 6 或 8 声道 | 用已有试听检查中置、侧面、后方的实际方向。参数确认、收到 PLAY 和成功写出音频帧均不能排除车内降混。|
| 普通 5.1 或 7.1 听起来方向正确 | 值得继续推进接收侧验证。此时只能确认对应的平面声道路线有希望。现有 7.1 音源没有高度声道，不能当作 7.1.4 的证据。|

## 有线连接的能力边界

- Apple 在 [iOS 18 功能说明第 17 页](https://www.apple.com/in/ios/ios-18/pdf/iOS_18_All_New_Features_Sept_2024.pdf#page=17)说明兼容车辆可以通过 CarPlay 播放 Apple Music 空间音频。[先锋的接收机兼容说明](https://usa.pioneer/blogs/tech-tips/pioneer-sphera-dmh-wt8000nex-dolby-atmos%C2%AE-iphone-compatibility-guide-may-2026)明确涵盖有线和无线 CarPlay。
- [杜比与高通的白皮书第 12 页图 6](https://professional.dolby.com/globalassets/dolby-qualcomm-white-paper-1.pdf#page=12)说明接收端先报告可用格式，iPhone 经 CarPlay 传输，接收 SDK 解码出 PCM，支持的布局包括 2.0、5.1、7.1、5.1.4 和 7.1.4。不能假设 USB 上直接传输 12 路裸 PCM，或存在可原样转发的 Apple Music 原始杜比码流。
- [杜比车端集成条件](https://professional.dolby.com/music/dolby-atmos-for-cars/carplay-support-for-dolby-atmos)列出 iOS 18 及以上、CarPlay SDK R18A（2024 年 2 月）及以上，以及相应的 Dolby Car Experience 实现。适配新版本需核对[苹果的车载系统开发资料](https://developer.apple.com/carplay/)。更改版本字符串不会实现这些能力。
- [杜比的 iOS 应用开发指南](https://professionalsupport.dolby.com/s/article/Dolby-Atmos-for-Cars-CarPlay-Support-and-iOS-Applications-Developer-Guide)说明播放应用需要支持增强缓冲并识别接收端布局。缓冲解决的是提前送达与播放时序，不能替代布局声明和多声道解码。苹果也单独介绍了 [CarPlay 增强缓冲机制](https://developer.apple.com/videos/play/wwdc2023/10150/)。

## DiPlay 实际向 iPhone 提供了什么

核对时 [DiPlay 主分支](https://github.com/shihabal3amri/DiPlay/commit/bf1238ee49dde1f23dd0b8ced1f46893107095f8) 与项目固定提交相同。能力表生成器、配置类、媒体引擎和缓冲流实现同上游逐文件一致。本地的 AudioStream 额外标记未识别的格式位，PCM 通道映射及 AAC-LC 双声道定义与上游一致。

[WiredReceiver](../carplay-rx/src/main/java/dev/carbridge/rx/WiredReceiver.kt#L251) 将娱乐音频采样率设为 48 kHz，沿用 [AirPlayConfig 的默认缓冲开关](https://github.com/shihabal3amri/DiPlay/blob/bf1238ee49dde1f23dd0b8ced1f46893107095f8/shared/src/main/java/com/shilapi/xcertplay/airplay/AirPlayConfig.kt#L75-L95)。[AirPlayInfoPlist](https://github.com/shihabal3amri/DiPlay/blob/bf1238ee49dde1f23dd0b8ced1f46893107095f8/shared/src/main/java/com/shilapi/xcertplay/airplay/AirPlayInfoPlist.kt#L124-L173) 生成接收机的 `/info`，随后序列化为二进制 plist。下表仅列出 `audioType=media` 的 `audioOutputFormats`。它和 G9 的 `wfd_audio_codecs` 使用不同的位定义。

| 接收机配置 | 100 主音频 PCM | 102 高质量音频 AAC-LC | 103 缓冲音乐 AAC-LC |
|---|---|---|---|
| **48 kHz，缓冲关，实车版本配置** | `0x0000C3FC` | `0x00800000` | 未提供 |
| 48 kHz，缓冲开 | `0x0000C3FC` | `0x00800000` | `0x00800000` |
| 44.1 kHz，缓冲关 | `0x00000FFC` | `0x00400000` | 未提供 |
| 44.1 kHz，缓冲开 | `0x00000FFC` | `0x00400000` | `0x00400000` |

表中各行由本地 release 类和与有线接收相同的音频配置生成，使用虚拟设备标识。macOS `plutil` 检查格式，Python `plistlib` 独立解读。未连接真实手机。普通模式共有 9 个音频条目，其中 2 个是音乐，启用缓冲后多 1 个音乐条目。每个音乐条目只有类型、音频类别和格式位图，未见独立的声道布局列表。

- [AudioStreamCodec](https://github.com/shihabal3amri/DiPlay/blob/bf1238ee49dde1f23dd0b8ced1f46893107095f8/shared/src/main/java/com/shilapi/xcertplay/airplay/AudioStream.kt#L221-L262) 将主音频掩码拆解为 8、16、24、32 kHz 加所选娱乐采样率的单声道或双声道 PCM。默认 48 kHz 的单声道位是 `0x4000`，双声道位是 `0x8000`。多个置位代表多个备选格式，不能相加为声道数量。
- [CarPlayMediaEngine](https://github.com/shihabal3amri/DiPlay/blob/bf1238ee49dde1f23dd0b8ced1f46893107095f8/shared/src/main/java/com/shilapi/xcertplay/airplay/CarPlayMediaEngine.kt#L209-L236) 按手机所选的 `audioFormat` 建立接收格式。当前两档 AAC-LC 都解析为 2 声道。现版报告依赖这套映射，不能独立证明源文件声道数。
- [缓冲流处理](https://github.com/shihabal3amri/DiPlay/blob/bf1238ee49dde1f23dd0b8ced1f46893107095f8/shared/src/main/java/com/shilapi/xcertplay/airplay/CarPlayMediaEngine.kt#L314-L334) 只接受当前 AAC-LC 路径。还要由手机提出 `mainBuffered` 才能启用。[上游实现记录](https://github.com/shihabal3amri/DiPlay/commit/e028347444a1a2292714c9fd8f5c80f6a142275b)提到他们的测试中给缓冲流提供 PCM 或 ALAC 曾导致音乐回到手机播放。这个观察不能外推到所有 iPhone 或日常有线 PCM 流。

## 新线索和本次验证

目前最有根据的试验路线是 **103 缓冲音乐流 → APAC 5.1 → 保留六路 PCM → 按车机协商格式发送**。这条路线尚未在 CarBridge 中接通。现有 0.6.6 没有向手机宣告多声道能力。先看 G9 是否真的能通过投屏分别播放六路，再决定是否值得改造接收端。

| 环节 | 依据 | 目前的结论 |
|---|---|---|
| iPhone 经 CarPlay 送出 5.1 | [另一套车机上的实测记录](https://github.com/maxim-smirnov/mhi2-carplay-cluster/blob/58fb9582b60255a7921e8fc63baddc7c83112965/README.md#L125-L135) | 该项目报告 Apple Music 空间音频能以 APAC 5.1 到达接收端。其他车型的结果仅作线索。|
| DiPlay 接收该格式 | 本项目接收引擎与合成的 SETUP 参数 | 未通过。仅给扩展编号时，接收引擎在解码前便拒绝。|
| Android 软件解码 | 自制 48 kHz APAC 逐声道测试音，Android 16 ARM64 模拟器与 macOS 系统解码对比 | 六种已知布局的声道核心通过，包括 7.1.4。没有验证真实音乐流里的场景信息、对象渲染或动态换轨。|
| 5.1 重新编码与封装 | 模拟器 AAC-LC 编码，项目 ICCOA 试听封装，FFmpeg 独立解码 | 发送端离线测试通过。输入顺序需要匹配编码器。普通投屏仍为双声道。|
| Pixel 10a 接真实 iPhone，G9 车内各扬声器出声 | 尚无这一整条多声道链路的测试 | 待验证。即使车上播放页出现杜比标志，也要检查实际布局和每路输出。|

### 为什么只改格式位图无效

[另一套接收机记录的音乐协商](https://github.com/maxim-smirnov/mhi2-carplay-cluster/blob/58fb9582b60255a7921e8fc63baddc7c83112965/docs/audio/BUFFERED_AUDIO_PATH.md#L47-L55)在 103 项中另有 `audioOutputFormatsExtended`。该项目把扩展编号 65 关联到 APAC 5.1，把 23 关联到 AAC-LC 立体声。[它记录的 5.1 会话](https://github.com/maxim-smirnov/mhi2-carplay-cluster/blob/58fb9582b60255a7921e8fc63baddc7c83112965/docs/audio/BUFFERED_AUDIO_PATH.md#L73-L85)中 `audioFormat` 为 0，实际选择在 `audioFormatIndex`。这些观察来自第三方项目，未在手头 iPhone 上确认。65 是格式编号，不能当作声道数或旧位图中的第 65 位。

[Android 接收测试](../carplay-rx/src/androidTest/java/dev/carbridge/rx/MediaTest.kt#L138-L161)在本地回环端口调用 DiPlay 的 `onBufferedAudio`，只传合成元数据，不发送音频。

| 旧字段 `audioFormat` | 扩展字段 `audioFormatIndex` | 接收结果 |
|---|---|---|
| 0 | 65 | 拒绝，未建立音频流 |
| 0 | 23 | 拒绝，说明只给 AAC 扩展编号也不够 |
| `0x800000` | 23 | 建立 AAC-LC 48 kHz 立体声监听端口 |

[DiPlay 的类型 103 处理函数](../carplay-rx/src/diplay/java/com/shilapi/xcertplay/airplay/CarPlayMediaEngine.kt#L314-L334)只读旧字段。[缓冲接收器](../carplay-rx/src/diplay/java/com/shilapi/xcertplay/airplay/BufferedAudioStream.kt#L87-L99)按带长度的 RTP 读取，和对方报告的 APAP 音频封装不同。[接收端定义的编解码类型](../carplay-rx/src/diplay/java/com/shilapi/xcertplay/airplay/AudioStream.kt#L14)也没有 APAC。第三方项目还观察到[同一会话中换歌可切换 AAC 和 APAC](https://github.com/maxim-smirnov/mhi2-carplay-cluster/blob/58fb9582b60255a7921e8fc63baddc7c83112965/docs/audio/BUFFERED_AUDIO_PATH.md#L208-L215)。即使能识别初始参数，仍要处理每首歌的格式、布局和播放时钟变化。

### Android 解码和发送实测

APAC 是 [Apple Positional Audio Codec](https://developer.apple.com/av-foundation/Apple-Positional-Audio-Codec.pdf)。Android 16 API 36 的这套 AOSP 镜像在 `MediaCodecList` 中没有列出名称或类型带 APAC 的解码器。试验临时用 NDK 编译[外部 C++ 声道解码器](https://github.com/maxim-smirnov/mhi2-carplay-cluster/tree/58fb9582b60255a7921e8fc63baddc7c83112965/apac_decoder)，未把第三方代码或二进制加入 APK。该项目[说明了参考实现的来源](https://github.com/maxim-smirnov/mhi2-carplay-cluster/blob/58fb9582b60255a7921e8fc63baddc7c83112965/apac_decoder/README.md)，产品集成前还需核对来源和分发条件。

[测试脚本](../scripts/check-apac.py)生成每次只有一路有声的波形，macOS 27.3 的 `afconvert` 编码成 APAC，并独立解码作为参考。[Android 临时程序](../tools/simulator/ApacChannels.cpp)在 ARM64 模拟器中解码相同的音频帧。下表按每个声道的每个 16 位采样值计数。所有测试的最大绝对差均为 1 个量化单位，每个时间段的主声道都与预定位置一致。

| 布局 | APAC 包 | 多次运行中不同的采样值数量 / 总数 |
|---|---:|---:|
| 5.1 | 226 | 11–14 / 1,376,256 |
| 5.1.2 | 290 | 17 / 2,359,296 |
| 7.1 | 290 | 17–18 / 2,359,296 |
| 5.1.4 | 354 | 23 / 3,604,480 |
| 7.1.2 | 354 | 23 / 3,604,480 |
| 7.1.4 | 418 | 20 / 5,111,808 |

**测试边界**　本次测试文件直接交给这个解码器时，附带的场景信息返回 `kLimitNeedsAudioScene`，原始同步包也会被拒绝。脚本只在已知布局的自制音频上按本次编码器的封装整理同步包，验证声道核心，不解析场景信息。这个实验没有解码 Apple Music 内容，也不代表 iPhone 会为本车选择 7.1.4。参考和实测都解码同一份压缩数据，差异很小也不能当作无损传输的证明。

另做了一次 5.1 发送试验，用项目内置的六路提示音生成 APAC，解码后送入模拟器的 `c2.android.aac.encoder`，再把带 ADTS 的 AAC 帧送给 `IccoaTsMuxer(..., SpeakerTest.AAC_51)`。试验使用 48 kHz、384 kbps AAC-LC，生成 675 帧音频、144 帧黑色视频和 819 个 RTP 包。解封装所得 AAC 与编码器输出加 ADTS 后的字节完全一致。

- **错误对照**　把 5.1 D 的音频先改成左、右、中、低音、左环绕、右环绕，再送给该编码器，左声道跑到了中置，右环绕信号进入低频通道后被明显削弱。文件依旧标为 5.1。
- **通过对照**　保留 5.1 D 的中、左、右、左环绕、右环绕、低音顺序，[原有逐声道校验器](../scripts/speaker-check.py)核对六个时段均通过，最大其他声道能量占比约为 `1.1e-7`。这与 [Android 开源 AAC 编码库区分的 MPEG 和 WAVE 顺序](https://android.googlesource.com/platform/external/aac/+/master/libAACenc/include/aacenc_lib.h)相符。不能把这个顺序硬编码到所有 Pixel 编码器和所有输入布局。
- 该模拟器的 AAC 编码器报告支持 6 声道，未报告支持 8 或 12 声道。上面的发送试验使用临时测试程序，未连接 G9，也未经过应用中现有的双声道混音器。

## 还需打通哪些环节

1. **接收端协商和解码。** 优先在已有缓冲路径验证 5.1 扩展格式、每首歌的音频配置和解码器切换，或采用支持这些功能的接收 SDK。只有能稳定处理目标音频、切回双声道并保持导航提示时，才把相应能力提供给手机。不能直接把数字 6、8、12 或车机的 AAC 掩码填进 DiPlay。
2. **保留声道布局。** [CarPlaySource](../carplay-rx/src/main/java/dev/carbridge/rx/CarPlaySource.kt#L252-L268) 明确拒绝超过 2 声道的流。[StereoMixer](../audio-router/src/main/java/dev/carbridge/audio/StereoMixer.kt#L61-L68) 也拒绝多声道并按立体声处理。要传递声道顺序、低频和高度位置，再决定如何混入导航提示。相同声道数可以对应不同布局，例如 7.1 与 5.1.2。
3. **车机输出。** [普通编码器](../iccoa-tx/src/main/java/app/ft/iccoa/IccoaAacEncoder.kt#L32) 使用 48 kHz 双声道 AAC-LC。[封装器](../iccoa-tx/src/main/java/app/ft/iccoa/IccoaTsMuxer.kt#L60-L77) 对试听使用预编码测试音。当前已实现的常规 ICCOA 路径无法原样承载 7.1.4 的 12 个独立声道。若 G9 实测只接受平面布局，完整高度声道需另外验证双方兼容的车端输入和渲染方式。

## 可复现的检查

[能力声明测试](../carplay-rx/src/test/java/dev/carbridge/rx/WiredAudioCapabilityTest.kt)对四种配置做二进制 plist 往返、逐位解析并检查缓冲功能协商。[接收测试](../carplay-rx/src/test/java/dev/carbridge/rx/ReceiverTest.kt#L203)直接构造 48 kHz 的 6、8、12 声道 PCM 格式并送入合成样本，均报告未播放，随后双声道对照正常输出。53 项相关 JVM 测试和 8 项 Android 接收测试全部通过。

```sh
./gradlew --offline --max-workers=2 \
  :carplay-rx:testDebugUnitTest --tests '*WiredAudioCapabilityTest' --tests '*ReceiverTest' --tests '*MediaCodecSupportTest' \
  :audio-router:testDebugUnitTest \
  :iccoa-tx:testDebugUnitTest --tests '*IccoaAudioPathTest' \
  :app:testDebugUnitTest --tests '*AudioDiagnosticsTest'
```

复核接收端需先启动专用 ARM64 Android 模拟器。以下命令只在该模拟器运行现有模块的测试，不安装到手机。把 `SERIAL` 设为 `adb devices` 列出的模拟器编号。

```sh
./gradlew --offline :carplay-rx:assembleDebugAndroidTest
adb -s "$SERIAL" install -r -t carplay-rx/build/outputs/apk/androidTest/debug/carplay-rx-debug-androidTest.apk
adb -s "$SERIAL" shell am instrument -w -e class dev.carbridge.rx.MediaTest \
  dev.carbridge.rx.test/androidx.test.runner.AndroidJUnitRunner
```

复核 APAC 声道测试需要能编码 APAC 的 macOS、Python 3、NDK 和同一模拟器。外部源码只用于这次测试。下面的命令在项目根目录执行，临时检出随子进程退出回收。NDK 路径按本机版本调整。脚本会在模拟器中创建一个临时命令行程序，验证完自动删除。它只测试上表六组解码数据，不运行后续的 AAC 发送试验。

```sh
(
  set -eu
  TEMP_APAC=$(mktemp -d)
  trap 'rm -rf "$TEMP_APAC"' EXIT
  git init -q "$TEMP_APAC/src"
  git -C "$TEMP_APAC/src" remote add origin https://github.com/maxim-smirnov/mhi2-carplay-cluster.git
  git -C "$TEMP_APAC/src" fetch --depth=1 --filter=blob:none origin 58fb9582b60255a7921e8fc63baddc7c83112965
  git -C "$TEMP_APAC/src" sparse-checkout set --no-cone '/apac_decoder/include/' '/apac_decoder/src/' '/LICENSE'
  git -C "$TEMP_APAC/src" checkout --detach FETCH_HEAD
  python3 scripts/check-apac.py --serial "$SERIAL" --decoder "$TEMP_APAC/src/apac_decoder" \
    --ndk "$HOME/Library/Android/sdk/ndk/28.2.13676358"
)
```

<details>
<summary>研发复核时，如何从 iPhone 端观察路由能力</summary>

在已有 iOS 测试播放器自身处于活动音频会话、有资格成为「正在播放」应用、输出已切到车载音频时，读取 [supportedOutputChannelLayouts](https://developer.apple.com/documentation/avfaudio/avaudiosession/supportedoutputchannellayouts)。会话不满足条件也可能返回空数组。该接口显示可用布局，不会读取 Apple Music 的内部会话。实际渲染模式可另查当前应用的 [renderingMode](https://developer.apple.com/documentation/avfaudio/avaudiosession/renderingmode-swift.property)。

以下只读示例已通过 iPhoneOS 27.3 SDK 类型检查，目标 iOS 18。没有安装到 iPhone，也没有得到实车返回值。本次停车测试无需运行这段代码。

```swift
import AVFAudio
import AudioToolbox

@available(iOS 18.0, *)
func describeCarRoute(_ session: AVAudioSession) -> String {
    guard session.currentRoute.outputs.contains(where: { $0.portType == .carAudio }) else {
        return "当前输出未走车载音频"
    }
    let layouts = session.supportedOutputChannelLayouts.map { layout in
        switch layout.layoutTag {
        case kAudioChannelLayoutTag_Stereo: return "2.0"
        case kAudioChannelLayoutTag_AAC_5_1: return "5.1"
        case kAudioChannelLayoutTag_MPEG_7_1_C: return "7.1"
        case kAudioChannelLayoutTag_Atmos_7_1_4: return "7.1.4"
        case kAudioChannelLayoutTag_Atmos_7_1_2: return "7.1.2"
        case kAudioChannelLayoutTag_Atmos_5_1_4: return "5.1.4"
        case kAudioChannelLayoutTag_Atmos_5_1_2: return "5.1.2"
        default: return "\(layout.channelCount) ch (tag \(layout.layoutTag))"
        }
    }
    return layouts.isEmpty ? "当前会话未返回布局" : layouts.joined(separator: ", ")
}
```

</details>
