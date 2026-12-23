# 实车前联测 · iOS 与 Android

[停车测试清单](M6.md) · [M6 验证记录](M6-validation.md) · [检查脚本](../scripts/check-apple.py)

这套测试回答三个问题。手机收到的编码画面能否原样到达另一个设备，音乐与导航能否一起听清，断线重连后手势和画面能否继续对应。

## 0.6.4 联测结果

1080p 车端录像和双声道声音（`dist/CarBridge-G9-M6-simulator/v064/1080p/preview.mp4`） · 六轮数据与原始记录校验值（`dist/CarBridge-G9-M6-simulator/v064/verification.csv`） · [两路音频同时迟到的实测](M6-validation.md#064-的双轨延迟修复)

普通 iOS 27.3 模拟器里的 Swift 程序负责生成 H.264、双声道音乐和单声道提示音，接收触控后改变下一帧画面。Android 16 运行接收和投送模块。另一台 Android 16 模拟车机，在独立进程经虚拟 Wi-Fi 收包、解码和发回手势。每轮测试都包括掉线、自动恢复、拔线回到实时九宫格和车端结束。六轮全部通过。

| 规格 | 车端解码帧数 | 其中与 iOS 逐帧匹配 | 回到 iOS 的 HID 报告 | 断线到再次 PLAY | 短音相对黄灯 |
|---|---:|---:|---:|---:|---:|
| 1080p × 3（`dist/CarBridge-G9-M6-simulator/v064/1080p/verification.txt`） | 1,605 / 1,605 | 1,400 | 87 | 2,198–2,222 毫秒 | −1.6 至 +6.8 毫秒 |
| 720p × 3（`dist/CarBridge-G9-M6-simulator/v064/720p/verification.txt`） | 1,605 / 1,605 | 1,403 | 87 | 2,171–2,212 毫秒 | −8.2 至 +4.8 毫秒 |

2,803 帧手机画面的 H.264 数据与源端一致。另有 407 帧由 Android 绘制，分别出现在手机接管前和退出后。音乐、两次导航、背景音压低和恢复均通过，四类媒体丢弃及重置计数均为零。24 次闪光与短音的偏差都在一个视频帧内。负值代表声音较早。这项测量只比较接收码流中的时间，实际显示、音响和触控延迟仍需上车测量。

在[首帧前触控连接异常](#首帧前触控连接异常)场景中分别重测 1080p（`dist/CarBridge-G9-M6-simulator/v064/startup-1080p/verification.txt`） 和 720p（`dist/CarBridge-G9-M6-simulator/v064/startup-720p/verification.txt`）。车端主动重置触控连接，2,240 和 2,203 毫秒后恢复 PLAY。两次都保留了原手机会话，各匹配 269 帧、回传 25 条 HID 报告。

另外在 Android 10（`dist/CarBridge-G9-M6-simulator/v064/android10/verification.txt`） 上用本机回环验证 1080p。手机源断线前后分别匹配 270 和 169 帧，收到 29 条 HID 报告。

### 息屏与电源模式

两轮都让发送端解绑界面，只保留正在投送的前台服务。车端是第二台 Android。重连后再切入强制休眠，测试已建立连接的传输情况。休眠时重建 Wi-Fi 仍待实测。

| 条件 | 断线前与重连后解码 | 恢复到 PLAY | 重连后心跳 | 息屏采样 |
|---|---|---|---|---|
| 1080p 省电模式（`dist/CarBridge-G9-M6-simulator/v064/saver-1080p/verification.txt`） | 310 + 2,625 帧 | 2,190 毫秒 | 4 | 省电开关为 1（`dist/CarBridge-G9-M6-simulator/v064/saver-1080p/power.csv`），未进入深度休眠。 |
| 720p 强制深度休眠（`dist/CarBridge-G9-M6-simulator/v064/doze-720p/verification.txt`） | 310 + 1,665 帧 | 2,207 毫秒 | 2 | 四次 IDLE 采样（`dist/CarBridge-G9-M6-simulator/v064/doze-720p/power.csv`）跨 28 秒，车端文件从 537,116 增至 2,924,152 字节。 |

另做了两次独立的 [90 分钟息屏长测](M6-validation.md#息屏长测)。Android 14 校准完成 675 轮，Android 16 回放收到的 148,584 帧 H.264 全部与原片匹配。这两轮用设备内回环，不经过 iOS 模拟器和虚拟 Wi-Fi。

## 0.6.3 联测记录

本轮车端画面和双声道声音（`dist/CarBridge-G9-M6-simulator/current/1080p/preview.mp4`） · 六轮数据和校验值（`dist/CarBridge-G9-M6-simulator/current/verification.csv`） · [混音修复与故障复现](M6-validation.md#063-的导航和音乐混音修复)

一台 iPhone 17 Pro 模拟器产生画面和两路声音。一台 Android 16 转发，另一台 Android 16 模拟车端，负责接收、解码并发送触控。1080p、720p 交替跑了六轮，每轮模拟一次异常掉线、一次切回九宫格和一次正常结束。六轮均通过。

| 规格 | 车端解码帧数 | 与 iOS 逐帧匹配 | 回到 iOS 的 HID 报告 | 断线到再次 PLAY | 声音相对黄灯的偏差 |
|---|---:|---:|---:|---:|---:|
| 1080p × 3（`dist/CarBridge-G9-M6-simulator/current/1080p/verification.txt`） | 1,605 / 1,605 | 1,398 | 87 | 2,200–2,208 毫秒 | −3.9 至 +10.6 毫秒 |
| 720p × 3（`dist/CarBridge-G9-M6-simulator/current/720p/verification.txt`） | 1,605 / 1,605 | 1,398 | 87 | 2,204–2,266 毫秒 | −8.0 至 +7.0 毫秒 |

2,796 帧来自 Swift 编码器，按帧还原后 H.264 数据完全一致。其余 414 帧是接管前和切回后的 Android 实时九宫格。左右声道、两次导航提示、背景音压低和恢复都通过检测。未记录到音频接收、混音或编码输入丢弃，也没有视频队列重置。24 对短音与黄灯的偏差都在一个视频帧内。负值表示声音早，正值表示声音晚，测量范围仅限接收码流。PLAY 到车屏出现画面的时间尚未实测。

另在 Android 10（`dist/CarBridge-G9-M6-simulator/current/android10/verification.txt`） 上做了 1080p 本机回环。首段与恢复后分别匹配 269、169 帧，Swift 收到 29 条触控报告。此轮未接第二台 Android。

### 息屏时只运行前台服务

这两轮使用独立的调试启动器。发送端没有仪器测试进程，界面解除绑定后退到后台。模拟器关闭充电、打开系统空闲模式，接到首个关键帧后息屏。车端单独运行接收和解码。重连后测量系统状态和车端收包量，最后让车端正常结束。

| 运行条件 | 断线前与重连后解码 | 恢复到 PLAY | 重连后心跳 | 实际电源状态 |
|---|---|---|---|---|
| 1080p 省电模式（`dist/CarBridge-G9-M6-simulator/current/saver-1080p/verification.txt`） | 310 + 2,625 帧 | 2,213 毫秒 | 4 | 采样（`dist/CarBridge-G9-M6-simulator/current/saver-1080p/power.csv`）中省电开关为 1，仍在等候进入深度休眠。 |
| 720p 强制深度休眠（`dist/CarBridge-G9-M6-simulator/current/doze-720p/verification.txt`） | 310 + 1,665 帧 | 2,159 毫秒 | 2 | 四个 IDLE 采样（`dist/CarBridge-G9-M6-simulator/current/doze-720p/power.csv`）中，车端文件从 495,568 增至 2,902,720 字节。 |

两轮均收到 29 条 HID 报告，音乐与提示声完整，车端每个收到的视频帧均成功解码。主动制造的断线期间仍有手机帧生成，恢复时从新关键帧继续。发送端报告中的一次断线和等待关键帧时舍弃的画面，与正常播放区间的队列丢弃分别统计。强制深度休眠只持续约 30 秒。恢复播放发生在强制休眠之前，尚未验证在深度休眠期间重新建立 Wi-Fi。

### 首帧前触控连接异常

另有两次测试在触发深度休眠前已退出。一次发送端记录（`dist/CarBridge-G9-M6-simulator/current/early-disconnect.txt`）显示切入手机源时触控连接发生 SocketException，另一次车端记录到连接重置。Swift 未收到完整启动请求。当时尚未收到第一帧。加入连接日志后连续四次 720p 冷启动均跑完，未能确定最初的触发条件。实车若在「等待 iPhone 画面」时断开，请保留两端现象和带时间的发送端诊断。

为验证出现这种断开后的恢复行为，增加一项可重复的三设备试验。Swift 连接后推迟 3.5 秒发首帧。车端先接收 12 帧 Android 九宫格，确认切换阶段没有手机帧，然后主动重置 UIBC 触控连接，保留 RTSP 到发送端发现故障。手机自动重连，继续使用原有 Swift 会话。恢复 PLAY 后，车端解码 330 帧，含从第 0 帧开始连续匹配的 269 帧 H.264，音乐、导航与 25 条触控报告通过核验。模拟手机拔线后，原九宫格第 7 格有反馈。

| 验证记录 | 断线到 PLAY | 短音相对黄灯 | 手机会话 |
|---|---:|---:|---|
| 1080p（`dist/CarBridge-G9-M6-simulator/current/startup-1080p/verification.txt`） | 2,230 毫秒 | +5.1 毫秒 | 仅启动一次（`dist/CarBridge-G9-M6-simulator/current/startup-1080p/g9-apple-resume.txt`） |
| 720p（`dist/CarBridge-G9-M6-simulator/current/startup-720p/verification.txt`） | 2,208 毫秒 | +3.5 毫秒 | 仅启动一次（`dist/CarBridge-G9-M6-simulator/current/startup-720p/g9-apple-resume.txt`） |

这一项的 Swift 请求已成功建立，随后才推迟媒体发出。它验证了接管初期的触控断线恢复，最初的启动异常仍须在实机上观察。

## 0.6.2 历史对照

车端接收录像，1080p 含双声道（`dist/CarBridge-G9-M6-simulator/1080p/preview.mp4`） · 六轮明细与原始数据摘要（`dist/CarBridge-G9-M6-simulator/verification.csv`） · 重连后的显示画面（`dist/CarBridge-G9-M6-simulator/1080p/g9-apple-resume.png`）

iOS 模拟器加两台 Android 16 模拟器，交替运行 1080p 和 720p 各三次。第一台 Android 开始转发后退出界面、解除测试绑定并息屏。第二台 Android 通过虚拟 Wi-Fi 接收媒体，再发出点按、滑动、双指和按住手势。断线、重连与回到原测试源后分别核对息屏状态。每轮最后收到车端正常结束命令，自动重连随之停止。

| 指标 | 六轮实测 |
|---|---|
| 车端接收及解码 | 收到 3,210 帧，车端 MediaCodec 输出 3,210 帧。每轮首段 310 帧，第二段 225 帧。 |
| 视频直通 | 其中 2,801 帧来自 iOS，每个有效区间都能与 Swift 源按帧连续匹配。其余 409 帧来自切换前后的 Android 实时九宫格。 |
| 导航和声音 | 440 Hz 左声道、550 Hz 右声道和 880、1,100 Hz 两段提示均可解码。330 Hz 背景音在提示时约为原振幅的 1/4，结束后恢复。六轮均无混音或编码队列丢弃。 |
| 图像与声音 | 24 对黄灯与短音，偏差介于提前 2.2 毫秒和延后 3.4 毫秒。正值表示声音晚于黄灯。 |
| 输入回传 | 每轮 29 条 HID 报告，合计 174 条。九格依次按 1、9、3、7、2、8、4、6、5 点亮。第 4 格在断线前为按住状态，重连前已自动释放。 |
| 断线恢复 | 从手机检测到 RTSP 异常断开到新的 PLAY，六轮为 2,165–2,246 毫秒，包含 2 秒重试等待。没有重跑车机蓝牙、热点和身份协商。 |

第二轮保留了两档完整收包。录像是车端第一段收到的 H.264 和 AAC 直接换成 MP4 容器，视频和音频解码结果分别与原始 TS 核对。重连期间源还在生成帧，接收端等待新 IDR。第二轮两档均从源第 297 帧断开，从第 364 帧恢复。恢复前被过滤的非关键帧会进入手机的直通丢弃计数。完成接管后车端画面和回传触控都来自当前连接。

| 记录 | 1080p | 720p |
|---|---|---|
| 来源与显示 | iOS（`dist/CarBridge-G9-M6-simulator/1080p/ios.png`） · 模拟车屏（`dist/CarBridge-G9-M6-simulator/1080p/g9-apple.png`） | iOS（`dist/CarBridge-G9-M6-simulator/720p/ios.png`） · 模拟车屏（`dist/CarBridge-G9-M6-simulator/720p/g9-apple.png`） |
| 原始收包 | 断线前（`dist/CarBridge-G9-M6-simulator/1080p/g9-apple.ts`） · 恢复后（`dist/CarBridge-G9-M6-simulator/1080p/g9-apple-resume.ts`） | 断线前（`dist/CarBridge-G9-M6-simulator/720p/g9-apple.ts`） · 恢复后（`dist/CarBridge-G9-M6-simulator/720p/g9-apple-resume.ts`） |
| 核验 | 帧记录（`dist/CarBridge-G9-M6-simulator/1080p/frames.csv`） · 独立检查（`dist/CarBridge-G9-M6-simulator/1080p/verification.txt`） | 帧记录（`dist/CarBridge-G9-M6-simulator/720p/frames.csv`） · 独立检查（`dist/CarBridge-G9-M6-simulator/720p/verification.txt`） |

初次使用新的 iOS 模拟设备时，旧版曾在一轮中丢弃 46,570 个 48 kHz 采样帧，约 0.97 秒。修复后同样新建模拟设备再做 720p 回环联测，断线前 273 帧、重连后 169 帧匹配，混音和 AAC 输入队列没有丢弃，四组黄灯与声音偏差的绝对值最大为 7.8 毫秒。并发冷启动的负载不可完全重复。

### 持续投送时的同步

在以上六轮以外，每种分辨率各增加一次三设备联测。恢复后多播放 15 个 8 秒循环，检查每个循环的左右声道、背景和提示声。在约两分钟的连续测量内，短音与黄灯在码流内的时间差没有随时间扩大。这里的毫秒数不包含屏幕和扬声器的播放延迟。

| 分辨率 | 车端解码帧数，断开前 / 恢复后 | 来自 iOS 的匹配帧 | 恢复用时 | 恢复后 32 次短音相对黄灯 |
|---|---|---|---|---|
| 1080p 记录（`dist/CarBridge-G9-M6-simulator/extended-1080p/verification.txt`） | 310 / 3,825 | 297 / 3,769 | 2,232 毫秒 | 均晚 2.4 毫秒 |
| 720p 记录（`dist/CarBridge-G9-M6-simulator/extended-720p/verification.txt`） | 310 / 3,825 | 298 / 3,769 | 2,170 毫秒 | 均早 0.5 毫秒 |

两次均完成 6 次 RTSP 心跳应答，回传 29 条 HID 报告。媒体接收、混音、AAC 输入队列均无丢弃，未发生视频队列重置。加长测试保留收发记录、逐次测量和原始文件的摘要。可直接离线复验的完整媒体为上表的两组短录制。

### 测试源启动时序

改用 Mac 上的 Swift 程序测试同一套接收代码时，一台 Android 16 模拟器连续两次未通过断线前的音频完整性检查。最后一个 AAC 包的 PTS 分别早于最后画面约 212 和 431 毫秒。播放期间的提示声与黄灯对齐，混音和编码队列的丢弃计数均为零。问题出在开始送流的时刻。旧测试源发完临时密钥就开始计时，Android 仍在创建接收端，首批媒体积压。

当前联测协议 `G9L2` 要求 Android 在视频和两路声音都能收包后发回就绪确认。Swift 收到后才开始生成实时媒体。该设备上实测准备花费 401–404 毫秒。按同一阈值复测 3 次 720p 和 1 次 1080p，断线时的末包差为 117–130 毫秒，全部通过。Android 10 搭配 iOS 模拟器的 1080p 回环也通过了，断线前后分别匹配 269 和 169 帧。以上修正仅涉及 Swift 测试源和 Android 调试包。使用新脚本须重装配套调试包。前述六轮和两轮加长联测在增加就绪确认前完成，保留原始结果。

## 覆盖范围

本机使用 Xcode 27.3、iPhone 17 Pro 模拟设备、iOS 27.3 运行时（24C64）和 Android 16 ARM64 模拟器。开发联测使用调试包和仪器测试包。独立安装的签名 APK 不带联测入口。

[Apple 的 CarPlay Simulator](https://developer.apple.com/documentation/carplay/testing-your-app-in-carplay-simulator) 模拟车载显示屏。Apple 说明 iOS 27 起需要将真实 iPhone 接到 Mac 进行 CarPlay 应用开发。本项目在普通 iOS 模拟器内运行专用 Swift 程序，自行生成媒体和处理触控。它不能验证 iPhone 会同意配件认证，也不能复现系统 CarPlay 界面。

1. [Swift 源](../tools/simulator/ApplePhone.swift) 用 [VideoToolbox](../tools/simulator/AppleVideo.swift) 编码动态九宫格，生成 48 kHz 双声道媒体与 24 kHz 单声道提示。每次运行创建临时测试密钥，通过宿主机回环地址的随机端口交付测试数据。CSV 保存编码帧摘要及触控状态。
2. 发送端使用 [调试适配器](../carplay-rx/src/debug/java/dev/carbridge/rx/SimulatorPhone.kt) 把这些测试包分给进程内的 TCP 视频和 UDP 音频接收端。随后经过项目实际的 ScreenStream、AudioStream、CarPlaySource、混音器、BridgeService 和 ICCOA 媒体发送模块。音频由 Android 编成 AAC，视频只适配 NAL 格式。
3. [模拟车端](../app/src/androidTest/java/dev/carbridge/VehicleTest.kt) 可在第二台 Android 模拟器上通过虚拟 Wi-Fi 协商显示参数、接收 RTP/TCP、对 H.264 做实时解码并保存画面。它通过 UIBC 回传触控，Android 发送端按当前分辨率映射并生成 HID 报告。只有 Swift 收到手势并处理抬起后，下一帧相应格子才变绿。
4. 车端按住第 4 格时关闭 RTSP，模拟异常掉线。发送端应释放触点，保留手机输入并自动重连。第二段应从新 IDR 开始，继续响应第 5 格。随后关闭 Swift 输入，检查原实时九宫格第 7 格可点，最后由车端正常结束。

媒体测试起点是已确定对端地址的媒体连接。未覆盖真实 USB 设备、配件凭据、蓝牙和 ICCOA 身份协商、真实加密触控或 G9 的显示及扬声器。加密媒体用临时测试数据在本机产生。Apple 侧宿主机回环传输也不能衡量真实 USB 吞吐。蓝牙、热点、VPN、USB 权限及息屏分别测试，见[验证记录](M6-validation.md)。

## 如何复测

实时运行需要 Apple 芯片 Mac、Xcode、[iOS 模拟器运行时](https://developer.apple.com/documentation/Xcode/downloading-and-installing-additional-xcode-components)、Android SDK、JDK 17、Python 3、FFmpeg 与 ffprobe。使用专门的 Android 模拟器，脚本会唤醒它并切换测试设置。示例编号请按 `adb devices` 替换。第二台设备须与第一台使用同一个[虚拟 Wi-Fi 网络](https://developer.android.com/studio/run/emulator-networking)，两台的 wlan0 地址应不同。

```sh
./gradlew :app:assembleDebug :app:assembleDebugAndroidTest
for serial in emulator-5554 emulator-5556
do
  adb -s "$serial" install -r -t app/build/outputs/apk/debug/app-debug.apk
  adb -s "$serial" install -r -t app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
done
python3 scripts/check-apple.py /tmp/g9-1080 --android emulator-5554 --vehicle emulator-5556
python3 scripts/check-apple.py /tmp/g9-720 --height 720 --android emulator-5554 --vehicle emulator-5556
```

交付目录下可以直接复核 0.6.4 两种分辨率各一轮的原始记录。只需 Python 3、ffprobe 与 FFmpeg，无需模拟器或手机。

```sh
python3 scripts/check-apple.py --verify-only --height 1080 dist/CarBridge-G9-M6-simulator/v064/1080p
python3 scripts/check-apple.py --verify-only --height 720 dist/CarBridge-G9-M6-simulator/v064/720p
```

每次实时运行指定一个新目录。默认在临时设备集中创建 iPhone 模拟器并在运行结束后删除。只安装一台 Android 时可省略 `--vehicle`，此时模拟车端在同一台 Android 内通过回环地址工作，仍独立解码保存的媒体流。添加 `--source mac` 可在 Mac 上运行同一 Swift 编码器，无需启动 iOS。此模式验证的是 macOS 生成的测试流。

### 发送端不挂接仪器测试

先按照上文安装两台专用模拟器，再仅替换发送端的调试包。启动器只在显式指定构建选项时加入调试包，只允许持有 `android.permission.DUMP` 的调用方在 Android SDK 模拟器上启动。常规调试包及签名版均不包含此入口。发送端请用没有已配对车机记录的独立模拟器。

```sh
./gradlew -PstandaloneSender :app:assembleDebug
adb -s emulator-5554 install -r -t app/build/outputs/apk/debug/app-debug.apk
python3 scripts/check-apple.py /tmp/g9-service --android emulator-5554 --vehicle emulator-5556 \
  --standalone --height 720 --extra-laps 6
```

脚本会在收到第一个关键帧后息屏，检查前台服务和唤醒锁，结束后唤醒。默认保留模拟器电源策略。上述两轮另用专用模拟器的 [Doze 测试命令](https://developer.android.com/training/monitoring-device-state/doze-standby) 或省电模式控制电源状态。可用以下命令直接复核保存的媒体和诊断。系统电源读数单独保存在同目录的 `power.csv`。

```sh
base=dist/CarBridge-G9-M6-simulator/v064
python3 scripts/check-apple.py --verify-only --height 720 --extra-laps 6 "$base/doze-720p"
python3 scripts/check-apple.py --verify-only --height 1080 --extra-laps 10 "$base/saver-1080p"
```

使用同一套独立启动器，添加 `--startup-reset` 即可在第一帧之前重置触控连接。此场景时长固定，不加 `--extra-laps`。把示例中的 720 改为 1080 可测另一分辨率。

```sh
python3 scripts/check-apple.py /tmp/g9-startup-720 --android emulator-5554 --vehicle emulator-5556 \
  --startup-reset --height 720
python3 scripts/check-apple.py --verify-only --startup-reset --height 720 \
  dist/CarBridge-G9-M6-simulator/v064/startup-720p
```

### 持续投送和独立核验

复现 0.6.2 的两分钟加长测试时，在实时运行和离线核验命令末尾都加上 `--extra-laps 15`。跨设备测试同时核对模拟车端 MediaCodec 实时解码帧数与 TS 中的帧数，读取发送端的重连、HID、媒体队列及结束记录，并对加长段检查心跳回执。

独立核对使用 ffprobe 读取每个 H.264 访问单元，还原四字节长度字段，去除额外插入的 SPS、PPS，再与 Swift 编码当时的 SHA-256 逐帧比较。视频内容由 FFmpeg 解码，逐帧检查按下、抬起、颜色及黄灯。音频按 AAC 的 PTS 还原，检测单侧声道、背景音、提示音、短音频率和起点。在稳定音段额外逐 10 毫秒检查音调，避免某一声道静音但 AAC 时钟依旧连续时漏报。断线时手机仍在生成帧，检查重连首帧必须新于掉线前的最后一帧。闪光与短音的偏差只反映码流内同步，不能代替对实际投屏延迟的测量。
