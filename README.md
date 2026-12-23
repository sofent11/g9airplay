# CarBridge G9

这是一个独立的 Android 车机互联研究项目。Android 设备通过 USB 接收 iPhone 的 CarPlay 音视频，再通过无线 ICCOA CarLink 投送到小鹏 G9，并将触控和方向盘媒体键事件传回手机。

研究重点是跨协议的音画同步、多声道协商和断线恢复。项目与 Apple、小鹏及 ICCOA 无官方关联，未获官方认证。请在有权使用的设备上停车测试，先调低音量。研究用途说明不增加 GPL 之外的使用限制。

仓库不提供配件身份、配对记录或签名密钥。没有 iPhone 或配件凭据时，可使用内置测试源。

## 许可与致谢

整合项目以 [GNU GPL 第 3 版](LICENSE)（`GPL-3.0-only`）发布，不提供任何担保。第三方代码保留各自的版权、许可和声明。

- ICCOA 发送端基于 [OneAboveAll1964](https://github.com/OneAboveAll1964) 的 [FT](https://github.com/OneAboveAll1964/ft-app)，保留 Apache-2.0 许可和原作者声明。
- CarPlay 接收端改自 [DiPlay](https://github.com/shihabal3amri/DiPlay) 的 shared 模块，源自 [shilapi/xcertplay](https://github.com/shilapi/xcertplay)。两部分的固定版本、改动和许可见[源码来源](#源码来源)。
- APAC 声道解码器来自 LuKa 和贡献者的 [mhi2-carplay-cluster](https://github.com/maxim-smirnov/mhi2-carplay-cluster/tree/58fb9582b60255a7921e8fc63baddc7c83112965/apac_decoder)，按 GPL-3.0-or-later 提供。上游注明部分解码表源自 Pioneer 实现，详见[来源与修改声明](carplay-rx/src/main/assets/licenses/APAC-NOTICE.txt)。
- 配件资源选择流程参考 [WheelPlay](https://github.com/fython/wheelplay)。协议研究还参考了 [MiAuto](https://github.com/PiggyBackBayonet/MiAuto)、[CarBridge](https://github.com/karllee830/CarBridge)、[QPlay](https://github.com/deku772/QPlay)、[OpenCarLink](https://github.com/xhcoding1998/Carlink)、[touareg-iccoa](https://github.com/luanqibazao0123-bot/touareg-iccoa) 和 [DPcar](https://github.com/nuking303/DPcar)。

## 工程

| 模块 | 职责 |
|---|---|
| app | 系统授权、设备选择、配对码、前台服务、计数和诊断文件 |
| bridge-core | ProjectionSource、MediaSink、视频计划、触控数据和日志计数 |
| iccoa-tx | 蓝牙发现、临时 Wi-Fi、认证及控制、RTSP、AAC、RTP/TS 和触控回传 |
| demo-source | 离线回放直通、实时绘制测试画面、生成校准音频、处理九宫格 |
| audio-router | 音频重采样、双声道和 5.1 时间对齐、导航混音、媒体音量压低及恢复 |
| carplay-rx | DiPlay USB 接收、缓冲音乐协商、APAC 解码、H.264 与 PCM 输出、触控、离线回放和本机预览 |

每轮连接持有独立的 CarLinkSender 和传输队列。切换时替换 ReplaySource、DemoSource 或 PhoneProjection，沿用已建立的控制通道、媒体连接和 AAC 编码器。使用当前车机配对码，按 FT 的单车策略保存首次验证并经控制通道确认的车机公钥，不保存配对码。仅车机连接使用协商的网络。编码规格沿用 FT 的 IccoaVideoPlan，最高 1920×1080、30 fps。CarPlaySource 与 DemoSource 共同实现 ProjectionSource 接口。

使用 JDK 17、Android SDK 36、NDK 28.2.13676358、CMake 3.22.1 和项目自带的 Gradle Wrapper。首次在新环境构建时设置 ANDROID_HOME 或 local.properties 中的 sdk.dir。

```sh
./gradlew :app:assembleDebug testDebugUnitTest lintDebug
```

## 源码来源

FT by [OneAboveAll1964](https://github.com/OneAboveAll1964)，固定 [ft-app 提交 5acda767bf83a010b1e5811bd6e557b63ce32a0a](https://github.com/OneAboveAll1964/ft-app/tree/5acda767bf83a010b1e5811bd6e557b63ce32a0a)。复用 app.ft 下的 ICCOA、ProtoLite、SurfaceEncoder、CarTouch、VideoPlan 和相关测试。保留 [Apache-2.0 许可](iccoa-tx/src/main/assets/ft/LICENSE)及 [NOTICE](iccoa-tx/src/main/assets/ft/NOTICE)，两者已打入 APK。调整了独立配置和中文资源、发现字段、会话生命周期、媒体接口、传输计数、断线触控取消和脱敏日志。

接收端选用 [DiPlay 固定提交](https://github.com/shihabal3amri/DiPlay/tree/bf1238ee49dde1f23dd0b8ced1f46893107095f8) 的 shared Kotlin 源码，原项目为 [shilapi/xcertplay](https://github.com/shilapi/xcertplay)。保留各组件原始声明。见 [DiPlay 引入和修改清单](carplay-rx/src/main/assets/licenses/DiPlay-NOTICE.txt)、[GPL-3.0](carplay-rx/src/main/assets/licenses/DiPlay-GPL-3.0.txt) 和 [Bouncy Castle 1.79 声明](carplay-rx/src/main/assets/licenses/BouncyCastle.txt)。未引入上游应用界面、图标或预览版配件身份。
