# G9 有线音乐实车测试 · CarBridge 0.6.7-m6

安装 APK（`dist/CarBridge-G9-M6-0.6.7.apk`） · SHA-256 校验（`dist/CarBridge-G9-M6-0.6.7.apk.sha256`） · 模式选择截图（`dist/CarBridge-G9-M6-simulator/v067/music-modes.png`） · 对应源码（`dist/CarBridge-G9-M6-0.6.7-source.zip`）

**本次验证的目标是六个独立声道。** iPhone 经 USB 向 Pixel 10a 发送 APAC 5.1，Pixel 解码到 48 kHz 六声道 PCM，混入提示音后重编码为 AAC-LC 5.1，通过 ICCOA 发送到 G9 XOS 5.10。车机接收的目标码率为 384 kbps。有损重编码会改变信号，本版不传输 Atmos 对象、高度声道或无损音轨。

## 停车后测试

1. 直接覆盖安装原 M6。包名为 `dev.carbridge.g9.m6`，版本号 12。请保留原应用数据。若提示签名冲突，先保留旧版，核对版本和签名。此包不含配件认证材料。
2. 调低车上音量，打开「车机声音」。在「音频诊断」保留 **自动 5.1**，先连接 G9，再点 USB CarPlay 接入有线 iPhone。音乐模式在连接前选择，若已自动连接，先断开投屏。
3. 在 iPhone 的「设置 → App → 音乐 → 杜比全景声」确认已启用。选一首标有杜比全景声的曲目在线播放 30 秒，再切到普通立体声曲目，最后切回第一首。中间暂停并恢复一次。记录 iOS 版本，以及有无静音、爆音、卡顿或方向错误。[Apple Music 设置和曲目标识说明](https://support.apple.com/zh-cn/109354)
4. **在第一首播放期间保存一次诊断**，切歌和恢复后再保存一次。「协商详情」看本次链路，「保存诊断」记录完整计数。若能进行逐声道试听，先保存以上结果，再断开 USB，按[原有试听步骤](M6-audio.md)核对各方向。

| 看到的结果 | 判读与操作 |
|---|---|
| M4 选择 `AAC 00000004 00`，RTSP 200，已收到 PLAY | G9 同意六声道传输。仍需确认节目输入、实际写出以及车内出声。|
| 当前 iPhone 输入为 `103 · APAC`，PCM 48000 Hz / 6 声道，APAC 累计解码及六声道送编码持续增长 | 已收到并解码六声道，正在送往六声道编码器。还要确认手机发送 AAC-LC 5.1 和写出帧数增长。|
| 初始协商 65，当前显示 AAC_LC / 2 声道 | 同一连接可以切换节目格式。初始选择、歌曲标识和历史计数都不能代替当前的 PCM 声道数。固定 5.1 传输中的普通立体声只占前左和前右。|
| G9 未明确支持 AAC 5.1，或 M4 拒绝后改选 `AAC 00000001 00` | 自动模式使用双声道。断开投屏后选 **单测 iPhone 输入**，重连车机和 USB，重复同一首曲目。此模式固定发送双声道，六声道输入会显示「六声道混为双声道」。|
| 提供了 65 / 23，但没有 APAC 帧 | 看实际流类型、缓冲接收包数、异常包数和最近播放速率。23 是 AAC，100 / 102 是常规流。速率 0 表示暂停。提供 65 不保证 iPhone 选用它。|
| 无声、异常或反复断开 | 保存诊断并断开投屏，选 **仅双声道** 重连。此模式沿用 0.6.6 的普通音频路径。若 USB 重启时系统重新请求访问权限，按手机提示处理。|

## 安全回退及范围

- 自动模式仅在读到完整且明确的 AAC 5.1 声明、手机可加载 APAC 库且能启动系统六声道 AAC 编码器时尝试 5.1。M4 拒绝后在当前控制连接再试一次双声道。六声道编码器运行失败或首帧前传输中断时，符合原有自动重连条件的下一次车机连接改用双声道。
- USB 只在手机提出 `mainBuffered` 后提供扩展格式 65 和 23。支持完整的 48 kHz、每包 1024 个采样帧、MPEG 5.1 D 或 A 布局。识别不到的 APAP 参数、解码配置不支持、连续 4 个无效包或连续 4 帧解码失败会触发一次 USB 常规音频重连。期间会短暂切回测试画面。手动断开可以取消重试。车机若已协商 5.1，此时双声道放在前左、前右，不改变当前传输格式。
- **单测 iPhone 输入** 可隔离车机声道限制。双声道混音会把中置及对应环绕以约 −3 dB 分配到左右并预留余量，不折入 LFE。导航提示只混入前方左右声道，媒体压低作用于全部音乐声道。原手动 AAC、AC-3 试听仍可单独运行。
- 不支持需要额外场景描述的配置、APAC 帧类型 2 及其他沉浸式布局。诊断记录格式与计数，新增字段不记录音频内容、曲名、配置原始字节或会话密钥。

## 本次验证记录

- Android 16 ARM64 模拟器中 11 项接收测试、5 项发送测试、13 项应用测试通过。另有 207 项本地单元测试通过。Android 10 ARM64 模拟器复跑 3 项接收测试与两条 5.1 / 双声道回环。Android 14 和 16 均从 0.6.6 覆盖安装发布包，原九宫格设置保留。未验证真实手机配对记录或 USB 硬件。
- 使用 macOS 生成的分时正弦测试音。独立声道核心与 macOS 解码对照中，5.1 共 1,376,256 个采样值，仅 11 个相差 1 个最低有效位。工具只处理自制音源，生成设备测试样本时构造纯声道配置并转换已知的文件同步包。线上接收器不会改写 iPhone 配置。
- 在配对后的媒体入口模拟 APAP 数据、播放控制和 ICCOA 车机。两条回环各接收 226 个 APAC 包，再在同一连接切换至 22 个 AAC 包，均无异常包。六声道发送与双声道混音分别处理 226 个块，各收到 215 帧视频和 18 个触控事件。FFmpeg 反解写出的 TS，六个音调分别落在 L、R、C、LFE、Ls、Rs。见各时段声道电平（`dist/CarBridge-G9-M6-simulator/v067/channel-levels.txt`）。
- 验证范围没有覆盖真实 iPhone 的 Apple Music 输出选择、Pixel 10a 的 USB / VPN 链路、G9 对 AAC 5.1 的接受及丹拿扬声器的独立播放。Apple Music 标识和软件回环均无法证明这些结果。

### 复核与来源

构建环境为 JDK 17、SDK 36、NDK 28.2.13676358、CMake 3.22.1。使用项目根目录的 Gradle Wrapper，见 [README](../README.md)。在专用模拟器执行下列命令复核媒体回环。脚本参数 `--fixture` 仅用于在对应 macOS 编码器环境重建已附带的自制测试样本。

```sh
./gradlew :iccoa-tx:assembleDebugAndroidTest
adb install -r -t iccoa-tx/build/outputs/apk/androidTest/debug/iccoa-tx-debug-androidTest.apk
adb shell am instrument -w -e class app.ft.iccoa.MediaLoopbackTest app.ft.test/androidx.test.runner.AndroidJUnitRunner
adb exec-out run-as app.ft.test cat cache/g9-apac51.ts > /tmp/g9-apac51.ts
adb exec-out run-as app.ft.test cat cache/g9-apac2.ts > /tmp/g9-apac2.ts
python3 scripts/check-apac.py --transport /tmp/g9-apac51.ts /tmp/g9-apac2.ts
```

本版在现有 DiPlay 接收器基础上实现有线缓冲音频。格式参考公开项目的[缓冲路径互通记录](https://github.com/maxim-smirnov/mhi2-carplay-cluster/blob/58fb9582b60255a7921e8fc63baddc7c83112965/docs/audio/BUFFERED_AUDIO_PATH.md)和[APAC 声道说明](https://github.com/maxim-smirnov/mhi2-carplay-cluster/blob/58fb9582b60255a7921e8fc63baddc7c83112965/docs/audio/APAC_CODEC.md)。使用其[独立 C++ 解码器](https://github.com/maxim-smirnov/mhi2-carplay-cluster/tree/58fb9582b60255a7921e8fc63baddc7c83112965/apac_decoder)，保留 GPL 许可和[来源说明](../carplay-rx/src/main/assets/licenses/APAC-NOTICE.txt)。部分常量表的源码标注来自 Pioneer 实现，公开分发前需另核对授权。本次仅供个人实车互通验证。
