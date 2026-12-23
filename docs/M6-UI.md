# CarBridge 0.6.8 · 日常投屏与调试

安装包（`dist/CarBridge-G9-M6-0.6.8.apk`） · 校验文件（`dist/CarBridge-G9-M6-0.6.8.apk.sha256`） · 对应源码（`dist/CarBridge-G9-M6-0.6.8-source.zip`）

包名 `dev.carbridge.g9.m6`，版本号 13。直接覆盖同签名的 M6 即可。升级时保留配对记录和日常偏好。应用显示名改为 **CarBridge**。

## 日常使用

1. 停好车，在 G9 打开手机互联，保持中转机的蓝牙和 Wi-Fi 开启。在首页（`dist/CarBridge-G9-M6-simulator/v068/home.png`）点 **搜索车机**，选择自己的车机。已配对时可直接连接。
2. 连接后车屏会显示等待接入 iPhone（`dist/CarBridge-G9-M6-simulator/v068/standby.png`），期间保持静音。用 USB 线连接 iPhone 和中转机，在有线 CarPlay（`dist/CarBridge-G9-M6-simulator/v068/connected.png`）点 **接入 iPhone**。
3. 投屏中（`dist/CarBridge-G9-M6-simulator/v068/projecting.png`）可以开关车机声音。**断开 iPhone** 保留车机连接并回到接入前的画面。**断开车机** 结束本次连接。
4. 需要更改音乐模式（`dist/CarBridge-G9-M6-simulator/v068/music.png`）时先断开车机。**自动 5.1** 保留有线 APAC 5.1 协商及双声道回退。**仅双声道** 始终走双声道。首页显示的模式是偏好，播放状态取自输入声道数和发送链路。车机扬声器实际出声方向仍需在车内核对。

## 调试

从右上角进入调试页（`dist/CarBridge-G9-M6-simulator/v068/debug.png`），点左上角箭头或用系统返回键回到首页。切换页面不会主动断开 iPhone 或切换画面。调试功能首次打开时加载。

| 目的 | 操作 |
|---|---|
| 核对画面、声音和触控 | 降低音量，选择 **音画校准**、**离线回放** 或 **九宫格**。投屏期间切换会要求确认断开 iPhone。点 **恢复静音待机** 可停止测试画面。 |
| 分别检查输入与输出 | 查看 **音频诊断 → 协商详情**。需要单测输入时先断开车机，开启 **单测 iPhone 输入**，再返回首页连接。关闭后恢复日常偏好。 |
| 逐声道试听 | 车机声明可试听的格式且 USB 会话已结束时，选择多声道试听。按提示回首页重连，再到调试页播放一轮、记录听感和退出。 |
| 查看或导出 | 顶部 **保存诊断** 写入系统文件选择器指定的位置。**连接记录 → 复制诊断** 可直接复制。 |
| 预览与 USB 检查 | 断开车机后，在调试页下方打开 **本机接收验证**。 |

测试画面和单测输入只在当前服务会话生效。测试期间返回首页会看到调试提示。冷启动时回到普通待机。连接设置、声音开关以及日常音乐模式仍会保存。

## 验证与复现

Android 16 模拟器上从 0.6.7 直接安装 0.6.8，首次安装时间保持不变。旧版预选九宫格、关闭自动连接和声音、选择仅双声道，升级后两个开关仍为关闭，音乐模式仍为仅双声道，测试源未启动。系统文件选择器可以导出诊断。Android 10 和 Android 16 均测试了进入调试再返回、待机、离线媒体接管和断开。Android 14 和 16 两台模拟器互相发现，验证了蓝牙搜索、快连拒绝、配对码输入（`dist/CarBridge-G9-M6-simulator/v068/pair.png`）、拒绝提示和忘记设备。模拟端主动拒绝本次配对，不保存真实配对资料。

本次运行的 207 项单元测试及 Android 14 上 30 项本地投屏测试通过。独立解码 720p 和 1080p 的待机录制，每段 31 帧，左右各 143,360 个零采样。另用原有检查脚本复核了切源、音画校准、重连及 5 种逐声道试听录制。

连接及投屏截图来自模拟车机和离线媒体。没有使用真实 iPhone 或 G9 验证这一版。5.1 的链路限制和实车判读见 [M6 有线音乐](M6-APAC.md)。

常用的 720p、1080p 待机图采用两帧交替的预编码 H.264 关键帧，按不高于 10 fps 发送。其他协商尺寸用同一份 Canvas 图形在手机上绘制。保持静音音频时钟并忽略待机画面的车机触控。更新待机图时，在专用 SDK 模拟器上运行 `dev.carbridge.demo.PatternArtwork#exportStandby`，取出该测试包缓存里的 `standby.zip`，再运行 `python3 scripts/build-patterns.py standby.zip`。

以下命令仅用于已安装调试包与仪器测试包的专用模拟器。设置 `ANDROID_SERIAL` 指向该模拟器。

```sh
adb shell am instrument -w -e class 'dev.carbridge.FieldTest#dailyStandby720,dev.carbridge.FieldTest#dailyStandby1080,dev.carbridge.FieldTest#dashboardPreservesLivePhoneAndRestoresSilentStandby' dev.carbridge.g9.m6.test/androidx.test.runner.AndroidJUnitRunner
for size in 720 1080
do
  adb exec-out run-as dev.carbridge.g9.m6 cat "cache/standby-$size.ts" > "standby-$size.ts"
done
python3 scripts/check-standby.py .
```

确认仪器测试已结束再取出文件，避免读取尚未写完的最后一帧。两种分辨率均检查车机端收到的画面和声音，要求图像静止且可见、音视频时间戳单调递增、两个声道解码为全零采样。
