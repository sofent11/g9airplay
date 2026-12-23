# M6 验证记录

[返回停车测试清单](M6.md) · 签名 APK（`dist/CarBridge-G9-M6.apk`） · 完整源码（`dist/CarBridge-G9-M6-source.zip`）

`dev.carbridge.g9.m6`，版本 `0.6.4-m6`，versionCode 9。最低 Android 10，目标 Android 16。保留 M5 的 USB 投送、音画校准、离线 H.264、实时九宫格和本机接收验证。已收到 M4 的 G9 实车通过反馈，M6 的车端结果留待实测。

## 连接行为

- 只记住一台已确认车机。当前配对码认证成功、发出确认且收到通过验证的控制帧后，才保存身份和蓝牙地址。地址只用于找到设备。快连仍须核验车机公钥，不发送旧配对码。新身份和损坏的信任记录都需用户核对后主动重置。
- 已授权、已配对并打开自动开关时，从桌面启动应用会连接已记住的车机。点击通知、旋转屏幕、授权对话框返回和从最近任务恢复不会主动创建新连接。没有开机广播或后台常驻扫描。Android 仍可能要求确认网络，详见 [Wi-Fi 连接请求和用户授权](https://developer.android.com/develop/connectivity/wifi/wifi-bootstrap)。
- 蓝牙或网络连接暂时中断时，已确认车机和已保存的快连目标分别在 2、5、10、20、30 秒后重试。每个时间均从上次失败算起，另需加上连接和协商时间。一次连续 PLAY 达 60 秒后恢复重试额度。点击立即重连沿用同一额度。
- 收到车机明确结束、用户停止、认证身份不匹配或系统拒绝时终止。快连被要求重新配对时提示本次新码。蓝牙快连无响应也会提示操作。用户取消系统 Wi-Fi 选择时不会重复弹窗。若车机直接关闭套接字，手机可能只收到异常断链，此时可点停止。
- [BridgeService](../app/src/main/java/dev/carbridge/BridgeService.kt) 用 [connectedDevice 前台服务](https://developer.android.com/develop/background-work/services/fgs/service-types) 维持一趟连接，持有部分唤醒锁，停止时撤销计时器、通知和唤醒锁。每次恢复重建车机连接和发送队列。测试源重新开始，声音开关保留，旧触点释放。仍在工作的 USB 接收会话会重新核对视频参数，等待新关键帧。手机拔线、认证失败或用户切换测试源时结束 USB 会话。
- 诊断列出处理阶段、每次连接的计数、断线到重新 PLAY 的毫秒数、RTP 最长写入时间、慢写次数、拥塞清队列、PCM 丢弃和 HID 结果。PLAY 时刻早于车机实际显示的时间。测试源九宫格允许记录触点，USB 只报告触控计数。日志默认保存在应用私有空间，只有用户复制或保存才导出。

## 验证边界

测试端使用模拟器间 BLE、隔离的虚拟 WPA2 热点、设备内 TCP 回环、Android 媒体编解码器及本项目的 M2 录像。另有 [iOS 生成实时媒体、Android 息屏转发、第二台 Android 接收并回传手势的三设备测试](M6-simulators.md)。蓝牙端在配对码用例中拒绝写入，在热点用例中只回传测试网络参数。热点上没有 ICCOA 认证服务器，最远测到拿到 IPv4、解析网关并发起 TCP 连接。没有完成车机认证。

媒体联测从配对后的监听端开始。USB 用例通过接收回调输入项目自己的素材，模拟接管和拔线。VPN 用例单独启动应用的本地隧道，检查隧道启停前后 IPv4 和媒体通信。模拟器联测使用调试包和测试包，单独核对签名包的安装与启动。

以下仍待实车确认。G9 是否接受快连、系统热点确认与漫游行为、真机锁屏策略、真实 iPhone 配件认证和流规格、实际导航音量及声道、加密触控、端到端延迟、功耗和温升。M7 的双无线、通话、Siri 和方向盘控制不在本版验证范围内。

## 签名包与断线测试

交付版 `0.6.4-m6` 使用与 M5、早期 M6 相同的签名证书。APK 为 12,248,118 字节，SHA-256 为 `90b5a57c099e83c3143d42865502b4760b921bf45da9a8fee460f141218d7abd`。在 Android 10 上从 0.6.3-m6 直接覆盖安装 0.6.4-m6，读回 APK 的校验值一致，离线回放、关闭声音和关闭自动连接三项设置均保留。此前也已在 Android 16 上从 0.6.0 升至 0.6.2，在 Android 10 上从 0.6.1 升至 0.6.2。升级后的真实车机配对记录有待实测。

- 在 Android 10、14、16 的 ARM64 模拟器上安装交付版，与 M5 同时保留并冷启动。把已安装的 APK 读回核对，SHA-256 均与交付文件一致。Android 10 的本机回放（`dist/CarBridge-G9-M6-simulator/android10-preview.png`）显示了 1080p 录像，点按和滑动产生 22 条本机 HID 报告，失败 0 次。Android 16 的早期 M6 签名版通过系统附近设备和通知授权，搜到专用的蓝牙测试端。提交模拟配对码被拒后输入框清空，通知栏停止有效，唤醒锁释放。结束应用进程后重新打开，仍可从文件选择器导出上次的记录。导出的报告没有模拟配对码和蓝牙地址。
- 在 Android 16 上分别验证找不到热点、用户取消和确认接入。前两种情况只发起一次请求，配对记录保留。允许接入后，程序拿到 IP 并连接虚拟网关，因网关无服务而进入倒计时，手动停止可以取消。
- 让模拟车端保持 RTSP 连接但不再读取媒体，使用 8 KiB 的接收窗口使发送端出现实际阻塞。Android 14 和 16 上均记录到 RTP 发送超时、队列重置和旧音频清退。点击立即重连后收到新关键帧、音频和第 2 格触控反馈。另有用例只停止应答 RTSP 心跳、仅关闭触控连接、反复断开至用完重试次数。

### 重连前后的视频和音频

下列片段取自 0.6.4-m6 在 Android 16 的 TCP 回环测试。录制保留发送端生成的 H.264 和 AAC。测试程序模拟车机接收、回传触控和切断连接。

| 片段 | 独立解码核对 |
|---|---|
| 校准源自动恢复后（`dist/CarBridge-G9-M6-after.ts`） | 第一次断线后等待自动恢复。可解码 170 帧视频与 261 帧 AAC，旧格子清空，第 8 格点亮。左右声道、两次模拟提示及背景音压低和恢复均通过。 |
| 模拟手机源断线前（`dist/CarBridge-G9-M6-usb-before.ts`） | 从实时九宫格切入测试录像。新视频与 M2 素材开头的 H.264 内容一致。断开时释放未抬起的触点。 |
| 模拟手机源恢复与拔线（`dist/CarBridge-G9-M6-usb-after.ts`） | 点击立即重连后，从原片下标 60 的新关键帧开始，连续 36 帧与原片一致。拔线后回到实时九宫格，第 7 格点亮。 |
| 首帧前重置触控连接（`dist/CarBridge-G9-M6-simulator/v064/early-reset/verification.txt`） | 进入手机投送但还没收到视频时，模拟车端强制重置触控 TCP 连接。Android 10、14、16 分别在 2,241、2,212、2,209 毫秒后恢复 PLAY。同一手机会话恢复后，各有 36 帧与原片一致。启动音均为 660.1 Hz，第 5 格的按下和抬起上报成功。 |

在项目根目录可重跑下列命令。测试不包含实际车机的显示延迟、音响或 USB 物理链路。

```sh
python3 scripts/check-m6.py dist/CarBridge-G9-M6-after.ts \
  dist/CarBridge-G9-M6-usb-before.ts dist/CarBridge-G9-M6-usb-after.ts \
  dist/CarBridge-G9-M6-simulator/v064/early-reset/android*.ts
```

### USB 权限回调

0.6.0-m6 接收 USB 授权结果时依赖系统回填的设备和授权字段。Android 16 上使用原回调发出带有授权字段的广播，接收端收到动作却取不到字段。原流程可能一直等待到 120 秒超时。[Android 的 USB 对话框](https://raw.githubusercontent.com/aosp-mirror/platform_frameworks_base/main/packages/SystemUI/src/com/android/systemui/usb/UsbDialogHelper.java)在发送时追加这些数据。[不可变 PendingIntent](https://developer.android.com/reference/android/app/PendingIntent#FLAG_IMMUTABLE) 会忽略发送方补充的 Intent。

0.6.1-m6 为每次 USB 请求注册本应用内的一次性回调。收到回调后，对原设备重新查询 [UsbManager.hasPermission](https://developer.android.com/reference/android/hardware/usb/UsbManager#hasPermission(android.hardware.usb.UsbDevice))。取消时注销接收器并作废旧请求。重新枚举后单独处理新设备。[仪器测试](../carplay-rx/src/androidTest/java/dev/carbridge/rx/UsbPermissionTest.kt) 使用真实框架分发和模拟设备授权状态，覆盖授权、拒绝、已授权不重复提示、旧请求取消后新请求可用。尚未接入实体 iPhone。

### 0.6.4 的双轨延迟修复

两路声音同时迟到时，按原播放时间算出的等待窗口可能已经快用完。比如在第 3.30 秒让音乐与导航一起延迟 75 毫秒，再让导航处理线程多等 60 毫秒。0.6.3 的音乐会先播放，等导航进来时，混音器已经越过那一段。0.6.4 在连续播放中缺少一路时，等到播放时间和手头这块数据到达时间均已过去 100 毫秒，或另一轨到齐，便可继续。两轨按时到达的情况仍按原 40 毫秒时钟处理。只有一路打开时也不受影响。

用 Android 14 上的独立调试副本，固定为校准源第 165 个 20 毫秒间隔，测试前后仅更换混音器。四份录音的 AAC 时间戳都连续。旧算法（`dist/CarBridge-G9-M6-simulator/v064/audio-delay/cp-before.ts`）丢了 5 块，在 3.34 秒起约 100 毫秒听不到 880 Hz 提示音。新算法（`dist/CarBridge-G9-M6-simulator/v064/audio-delay/cp-after1.ts`）重复三次均丢弃 0 块，逐 10 毫秒检测通过。检测结果（`dist/CarBridge-G9-M6-simulator/v064/audio-delay/verification.txt`）与各频率的振幅（`dist/CarBridge-G9-M6-simulator/v064/audio-delay/levels.txt`）可交叉核对。副本沿用 0.6.3 版本号，延迟注入只用于实验。

同一套音调检查也用于校准、重连、iOS 联测和长测末段。一次并行测试中，按收到的视频时间触发静音，应用实际在开始投送后约 8.34 秒才执行，第二轮第一声已经开始。已把测试点击提前到上一轮两声结束后的静音区间。仍按原标准核对第二轮两个声道的静音、首尾两轮的有效声音和全部六次闪光。交付版静音逻辑没有改动。

### 0.6.3 的导航和音乐混音修复

当音乐或导航的下一包迟到，另一轨即使是静音，也可能独自推进混音时间。迟到的声音随即被当成旧数据丢弃。此时视频和 AAC 时间戳都可以连续，仍会听到短暂断音。

在单独的调试副本中，把音频处理线程短暂停住 75 毫秒。0.6.2 记录（`dist/CarBridge-G9-M6-simulator/current/audio-delay/late-before720.txt`）显示有 10 块被丢弃，0.50 秒处的左声道 440 Hz 中断。只看已入队的数据无法覆盖网络收包延迟。第二次实验（`dist/CarBridge-G9-M6-simulator/current/audio-delay/late-rtp-before720.txt`）改成在入队前阻塞，仍丢弃 7 块，1.40 秒处的右声道 550 Hz 中断。

[混音器](../audio-router/src/main/java/dev/carbridge/audio/StereoMixer.kt)现在会判断缺包的轨道刚好是否在此处连续播放。仅在两轨都开启、上一段在当前位置结束且下一包尚未到达时，才允许等到该包播放时间后 100 毫秒。两路都已到齐时，仍按原来的 40 毫秒时钟输出。只有一路音频、轨道关闭或结束排空时不增加等待。音频时间戳保持不变。

用最终算法在同一调试副本分别跑 720p（`dist/CarBridge-G9-M6-simulator/current/audio-delay/edge720.txt`） 和 1080p（`dist/CarBridge-G9-M6-simulator/current/audio-delay/edge1080.txt`）。每轮对音乐和导航各做两次 75 毫秒延迟，一次在处理线程，一次在收包阶段。两轮都通过逐 10 毫秒的音调检测，混音和编码输入丢弃均为零。副本沿用旧版号，故障注入没有进入交付包。[单元测试](../audio-router/src/test/java/dev/carbridge/audio/StereoMixerTest.kt)另行覆盖迟到、等待超时和关闭一路后继续播放。

### 0.6.2 的媒体修复

- 导航声与音乐同时到达时，混音器会按两路数据的边界拆出很短的 PCM 片段。旧编码队列仅容纳 16 段，极端时一次 240 毫秒的输入就能把未编码内容挤掉。用 [Android 编码器测试](../iccoa-tx/src/androidTest/java/app/ft/iccoa/AacBurstTest.kt) 暂停编码线程并送入 36 组 11 加 309 采样帧，旧版连同已有数据共丢 14,080 个采样帧。新 [PCM 队列](../iccoa-tx/src/main/java/app/ft/iccoa/IccoaPcmQueue.kt) 只合并还在排队、来源代次一致且时间连续的小块。空队列收到小块即可取走，仍以 16 × 8 KiB 为上限。切源后不再编码旧来源的排队数据。
- 接收会话在重连时会重建音频计时。原视频计时保留了掉线前的偏移，实测一轮短音比闪光早约 90 毫秒。[回归测试](../carplay-rx/src/test/java/dev/carbridge/rx/ReceiverTest.kt) 复现两次连接缓冲不同的情况，确认恢复时从新 IDR 的到达时间重新计时，之后保留源视频帧间隔。
- 压力测试中曾记录到收包线程等待混音线程 164 毫秒。[CarPlaySource](../carplay-rx/src/main/java/dev/carbridge/rx/CarPlaySource.kt) 现在用当前播放实例的独立锁保护重采样和混音，不持有会话锁进行计算或写入。用阻塞输出测试确认其间仍能接收视频、停止和重新投送。旧的输出不能混入新的一轮。

## 息屏长测

每轮持续 90 分钟。模拟车端位于同一台 Android 模拟器中，收取应用发出的真实媒体流，每 30 秒触控一次。另有独立模拟车端的[短时息屏测试](M6-simulators.md#息屏与电源模式)。两类测试均无法推断实车无线链路、真实功耗或手机温升。

### 0.6.4 音画校准

Android 14 单独运行，记录 162,000 帧画面和 253,121 个 AAC 包。180 次定时采样均处于息屏状态，另有启动时的首个样本。257 次心跳，181 次触控均收到抬起。全程同一连接，音频接收、混音、编码输入、视频丢弃及队列重置计数均为零。最长 RTP 写入 7 毫秒，进程 PSS 中位数 54.8 MiB。

完整解码 675 轮校准，逐轮核对左右声道、导航和背景音量变化。1,350 次黄灯均匹配到短音，接收码流中声音相对画面的偏差为 −5.10 至 +0.54 毫秒，95% 的绝对偏差不超过 2.2 毫秒。此结果限于本次模拟器负载，不能排除长时间系统停顿带来的音频缺口。

每 30 秒的记录（`dist/CarBridge-G9-M6-simulator/v064/soak-calibration/g9-soak.csv`） · 逐轮结果（`dist/CarBridge-G9-M6-simulator/v064/soak-calibration/g9-soak-audit.csv`） · 核验输出（`dist/CarBridge-G9-M6-simulator/v064/soak-calibration/verification.txt`） · 末段录像（`dist/CarBridge-G9-M6-simulator/v064/soak-calibration/g9-soak-tail.ts`）

### 0.6.4 离线回放

Android 16 在校准测试结束后单独运行。691 轮完整回放和最后一轮的前 19 帧，合计 148,584 帧 H.264，逐帧与 M2 录像一致。共检测到 2,074 次短音，完整的每轮都有三次。180 次定时采样均处于息屏状态。257 次心跳，181 次点击，362 条 HID 报告，失败 0 次。未出现重连、丢弃或队列重置。最长 RTP 写入 15 毫秒，进程 PSS 中位数 62.6 MiB。

主录像有 229,437 个 AAC 包。发送端采样时已送出 229,438 个，接收端以视频帧为界切到末段文件。两段原始文件交界处相邻音频时间戳相差 1,920 个 90 kHz 时钟单位，正好是 48 kHz 下的 1,024 个采样。每轮的长间隔都落在相同的两个位置，分别对应原片内的停顿和重新开播。逐轮 CSV 按视频起点分组，首尾的音频包数因此与按音轨分组略有不同。

每 30 秒的记录（`dist/CarBridge-G9-M6-simulator/v064/soak-replay/g9-soak.csv`） · 逐轮结果（`dist/CarBridge-G9-M6-simulator/v064/soak-replay/g9-soak-audit.csv`） · 核验输出（`dist/CarBridge-G9-M6-simulator/v064/soak-replay/verification.txt`） · 末段录像（`dist/CarBridge-G9-M6-simulator/v064/soak-replay/g9-soak-tail.ts`）

两轮均在计时结束后额外录制约 20 秒，因此应用最终报告的累计数略多。交付目录保留逐轮统计、应用报告、核验结果和从完整关键帧开始的末段。两份大体积全程录像在核验后清理。可直接复核采样与末段。

```sh
base=dist/CarBridge-G9-M6-simulator/v064
python3 scripts/check-soak.py --verify-only --strict calibration 5400 "$base/soak-calibration"
python3 scripts/check-soak.py --verify-only --strict replay 5400 "$base/soak-replay"
```

### 之前发现的问题

- 0.6.3 同时运行两台模拟器。Android 14 音画校准（`dist/CarBridge-G9-M6-simulator/soak-calibration/verification.txt`）在第 3,300 秒的记录中出现 1 块接收或混音丢弃。最长视频间隔 287 毫秒，最长音频间隔 261 毫秒，严格检查失败。当时的模拟器渲染日志（`dist/CarBridge-G9-M6-simulator/soak-calibration/render.txt`）出现过 365.72 毫秒的间隔。该次丢弃的确切原因仍未确定。校准源落后超过 120 毫秒时会主动跳过过时的测试音，不能把整段时间差都算成混音损失。
- 同轮 Android 16 的 M3 回放（`dist/CarBridge-G9-M6-simulator/soak-replay/verification.txt`）通过严格检查。共 148,728 帧视频、229,661 帧 AAC，末段 524 帧 H.264 与原片一致。两台都保持连接，分别记录 257 次心跳和 181 次点击。两轮当时都只保存了末段的实际媒体。
- 更早的 0.6.1 与编译及多台模拟器并行运行，校准（`dist/CarBridge-G9-M6-simulator/pressure-061/calibration-verification.txt`）和回放（`dist/CarBridge-G9-M6-simulator/pressure-061/replay-verification.txt`）都出现丢弃。各次负载不同，不能据此量化版本间的性能变化。

## 构建和回归检查

- 本机单元测试 208 项全部通过。Lint 无错误，有 11 个警告。其一是低于 Android 13 的广播注册分支，Android 13 及以上已指定 `RECEIVER_NOT_EXPORTED`。其余为版本判断、属性和偏好设置写入建议。
- Android 10、14、16 各完成 17 项应用常规测试和 1 项新增的首帧前触控异常测试、4 项发送端测试和 14 项接收端测试。需要额外参数的场景单独统计。三台都在 VPN 启动前、运行中和关闭后完成 IPv4 回环，在隧道启用期间收到音视频和第 5、9 格触控。
- 蓝牙与热点在另外两台 Android 14 和 16 模拟器之间联测。配对被拒、超时、取消和接入无服务热点四种情况，两端都按预期退出或进入重试。
- 签名证书与 M5 相同，APK Signature Scheme v2 及 zipalign 检查通过。签名 APK 内没有调试手机源、车端模拟器、测试启动器、故障注入或私钥文件。
- 在空目录解压源码包，离线重建未签名 APK 并重跑单元测试与 Lint。解压后 APK 内 40 个条目的名称和文件内容均与交付版一致。完整 APK 的签名和归档校验另行验证。

## 复现

常规构建、仪器测试、录制和校验命令见 [README](../README.md#工程)。使用 JDK 17、Android SDK 36、Python 3 及带 `ffprobe` 的 FFmpeg。所有额外测试都在专用的 Android SDK 模拟器上执行。手机安装签名版即可。测试入口和蓝牙广播权限只存在于调试或测试包中。

### 息屏与 VPN

在已安装调试 APK 和应用仪器测试包的专用模拟器上运行。以下编号按实际设备列表替换。长测每隔至多 30 秒输出一行 CSV，逐包检查 RTP 序号、TS 同步字节、音视频时间戳以及心跳，模拟车屏触控。计时结束后继续录制同一连接约 20 秒，保留从可解码关键帧开始的末段。

`--strict` 要求所有采样中的媒体丢弃和队列重置均为零。`--full` 另存整段 TS 并逐轮核验，模拟器和主机都需要几 GB 剩余空间。校准会按帧找黄灯、按声音找短音、检查稳定音段及提示音期间的背景音量。回放会逐帧比对 M2 录像并核对每轮 0、2、4 秒附近的 660 Hz 短音。原片第 4.71 秒附近有一段停顿，之后静音。省略 `--full` 时只保留计数、诊断和末段媒体，仍会独立解码末段。

```sh
python3 scripts/check-vpn.py emulator-5554
python3 scripts/check-soak.py --strict --full emulator-5554 calibration 5400 /tmp/carbridge-calibration
python3 scripts/check-soak.py --strict --full emulator-5556 replay 5400 /tmp/carbridge-replay
adb -s emulator-5554 shell am instrument -w -e sleepDuringRetry yes \
  -e class dev.carbridge.FieldTest#foregroundServiceRestoresAfterDashboardIsDestroyed \
  dev.carbridge.g9.m6.test/androidx.test.runner.AndroidJUnitRunner
```

VPN 联测需要在模拟器上确认一次系统连接请求。息屏恢复测试会关闭界面、解除测试绑定并令设备息屏，只保留已启动的服务。车端断开 RTSP 后重建媒体通道，检查收包和触控，再发 TEARDOWN。

### 双模拟器蓝牙和 Wi-Fi

两台支持虚拟 BLE 且能互相发现的全新 SDK 模拟器，示例使用 Android 14 和 16。只在专用模拟器使用以下带 `-g` 的安装命令。测试端使用清空的应用数据和不可用于实际认证的测试标记，不读取真实配对信息。

```sh
adb -s emulator-5554 install -r -t -g iccoa-tx/build/outputs/apk/androidTest/debug/iccoa-tx-debug-androidTest.apk
adb -s emulator-5556 install -r -t -g app/build/outputs/apk/debug/app-debug.apk
adb -s emulator-5556 install -r -t -g app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb -s emulator-5554 shell am instrument -w -e peer yes -e class app.ft.iccoa.GattPeerTest \
  app.ft.test/androidx.test.runner.AndroidJUnitRunner &
peer=$!
sleep 2
adb -s emulator-5556 shell am instrument -w -e peer yes -e class dev.carbridge.LauncherTest \
  dev.carbridge.g9.m6.test/androidx.test.runner.AndroidJUnitRunner
wait "$peer"
```

不带 `wifi` 参数时，检查从桌面快连、快连遭拒后输入本次模拟配对码、手动搜索及忘记车机。热点用例在两端的 `am instrument` 命令中都加上表中同一个参数。仅用于两台专用 SDK 模拟器，系统语言为英语或简体中文。

验证正式安装流程时，在第二台专用模拟器上仅安装签名版。第一台启动 `GattPeerTest` 时改用 `-e peer manual`，90 秒内从第二台的首页搜索测试端，输入任意六位模拟配对码。测试端只检查消息格式并拒绝写入，不建立真实配对。

| 参数 | 覆盖场景 |
|---|---|
| `-e wifi timeout` | 指向不存在的测试热点，等待系统约 60 秒超时，检查没有二次请求。 |
| `-e wifi cancel` | 找到测试热点后，在系统确认框点取消，检查未重试、配对记录仍在。 |
| `-e wifi offline` | 允许连接测试热点，在没有 ICCOA 服务的网关遇到 TCP 连接失败。检查进入重试倒计时，点停止后不再尝试。 |

后两项使用同一[模拟器虚拟网络](https://developer.android.com/studio/run/emulator-networking-advanced)。实测使用 Emulator 37.3.10，启动第一台前确认使用全新隔离的 netsimd 实例。两台都传入 `-netsim-args "--wifi-ssid G9_TEST_AP --wifi-password fixture-only"`。先做取消用例再做允许连接用例，以免系统记住上一次授权。建议把超时用例放在最后。系统若仍停留在找不到设备的提示页，先关闭该页再做下一项。每次均核对报告中没有测试热点名、密码和对端蓝牙地址。

### 代码入口

[重试策略](../app/src/main/java/dev/carbridge/ReconnectPolicy.kt) · [USB 输出的暂停与恢复](../app/src/main/java/dev/carbridge/PhoneProjection.kt) · [ICCOA 会话](../iccoa-tx/src/main/java/app/ft/iccoa/IccoaSession.kt) · [音频锁与混音](../carplay-rx/src/main/java/dev/carbridge/rx/CarPlaySource.kt) · [实车前回归](../app/src/androidTest/java/dev/carbridge/FieldTest.kt) · [独立解码检查](../scripts/check-m6.py)
