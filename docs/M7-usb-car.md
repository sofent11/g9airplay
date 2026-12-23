# G9 有线与 iPhone 无线的可行性验证

CarBridge 0.6.14 检测版（`dist/CarBridge-G9-M6-0.6.14.apk`） · 校验文件（`dist/CarBridge-G9-M6-0.6.14.apk.sha256`） · 源码（`dist/CarBridge-G9-M6-0.6.14-source.zip`）

目标是让 iPhone 无线接入 Pixel 10a，由 Pixel 通过 USB 向小鹏 G9 发送画面和声音、接收触控。先验证 G9 这端。当前安装包保留 0.6.13 的日常连接方式，仅在调试页增加只读检测。USB 投屏和无线 CarPlay 均未接入。

## 停车后做一次测试

1. 覆盖安装，打开 CarBridge，先断开正在运行的无线投屏。让 iPhone 保持断开。无需清除配对或关闭插线自动接入。
2. 在 G9 打开「手车互联 → ICCOA CarLink」。若有「有线连接」或「USB 连接」，选择它。
3. 在 Pixel 的「调试」页向下找到「车机 USB 检测」，点「开始检测」。解锁并保持屏幕亮起，用已确认能传数据的线，将 Pixel 直接接到车机的数据口。仅充电的接口无法完成测试。
4. 记录车机和 Pixel 的系统提示。如果出现应用选择框，先记录提示，无需为本次检测设置默认应用、授予 USB 访问权或开启 USB 调试。保留当前调试页，等待 60 秒或手动停止。
5. 点右上角「保存诊断」。分析这次测试只需文件中的「车机 USB 检测（最近一次）」一段，另附 G9 年款、XOS 版本、所用接口和车机提示。换线或换口前先保存。重新点「开始检测」会替换上一轮结果。

## 如何判断

| 检测结果 | 含义与下一步 |
|---|---|
| AOA · ICCOA 字样 | 车机或相连设备主动让手机进入 Android USB 配件模式，并给出了 ICCOA 标识。优先验证有线握手、媒体和控制通道。 |
| AOA · CarLink 字样 | 有相关名称，仍需结合车机页面和其他线索确认协议。 |
| 通用 AOA、CarLife、Android Auto | 确实出现 USB 配件模式。重新确认车机上选择的是 ICCOA，不能据此判定有线 ICCOA 可用。 |
| 手机作为 USB 主机发现外设 | 手机在枚举外设。预期由车机承担 USB 主机角色。检查接线、接口和所选车机功能。 |
| 有线供电但未见 USB 配件 | 只能确认供电。核对数据线、车机数据口，尝试先插线再打开 CarLink。一次阴性不能判定车型不支持。 |
| 未见有线供电、无法读取状态或手机未声明 AOA | 本轮证据不足。检查手机系统提示、接口与数据线。有条件可用车机明确支持的原生 CarLink 安卓手机做有线对照。 |

检测通过 Android 的 [USB 配件枚举接口](https://developer.android.com/develop/connectivity/usb/accessory) 约每 350 毫秒观察一次，记录本轮看到的模式、首次出现时间和供电线索。供电时间来自系统电池广播。短于采样间隔的事件可能漏掉。检测不打开配件，不申请权限，不切换 USB 模式，不发起网络连接。只按厂商、型号和描述判断类别，不记录原始字段、序列号或 URI。回到首页或重建页面会结束采样，最近结果可随当前页面状态恢复，关闭应用前请保存。

## 为什么要先测车机

[ICCOA 联盟](https://www.iccoa.cn/news/60.html) 介绍过 USB 和无线两种接法。[小鹏 G9 配置表](https://www.xiaopeng.com/g9_2026/configuration.html) 列有 ICCOA CarLink，未明确这辆 XOS 5.10 的 G9 是否开放 USB 模式。车机支持 USB 存储、视频输入或其他投屏应用，都无法单独证明有线 ICCOA 可用。[vivo 的有线连接说明](https://bbs.vivo.com.cn/newbbs/thread/37540772) 和 [OpenCarLink 的 USB 配件标识](https://github.com/xhcoding1998/Carlink/blob/c0fd9f603602a9d4b7852e478c0e9b90c578d90f/src/open_carlink_pc/aoa.py) 提供了这次检测的参考。配件标识未经协议验证。

当前 [ICCOA 会话](../iccoa-tx/src/main/java/app/ft/iccoa/IccoaSession.kt) 通过蓝牙发起连接，再接入车机 Wi-Fi 并建立网络会话。[FT 的 USB 过滤器](https://github.com/OneAboveAll1964/ft-app/blob/0b88c498498df0252bbd5db66747e4e155695ded/app/src/main/res/xml/usb_car.xml) 针对百度 CarLife。如果实车看到了 ICCOA 配件，先用现有九宫格和声道测试独立验证 USB 收发，再接 iPhone。

## iPhone 无线和音乐效果

[Apple 的无线 CarPlay 说明](https://support.apple.com/zh-cn/105109) 涉及蓝牙和 Wi-Fi。[DiPlay 上游](https://github.com/shihabal3amri/DiPlay/blob/bf1238ee49dde1f23dd0b8ced1f46893107095f8/shared/src/main/java/com/shilapi/xcertplay/orchestration/CarPlayController.kt#L1430) 有无线接收流程，CarBridge 当前使用 [USB 接收入口](../carplay-rx/src/main/java/dev/carbridge/rx/WiredReceiver.kt)。在 Pixel 上还要验证蓝牙连接、Wi-Fi 直连或本地热点、服务发现与自动重连。

若 G9 只能无线，可继续评估双无线。诊断中的 [Wi-Fi 与热点并发](https://developer.android.com/reference/android/net/wifi/WifiManager#isStaApConcurrencySupported()) 是手机的系统能力声明。它不能证明手机在连接 G9 热点时能同时维持 iPhone 的无线 CarPlay，也不能替代 Wi-Fi 直连并发实测。Android 10 不能通过此接口查询，会显示未知。

当前项目的 [无线音频配置](../carplay-rx/src/diplay/java/com/shilapi/xcertplay/airplay/AirPlayConfig.kt#L135) 会关闭 APAC 5.1。[Pioneer 指定接收机](https://usa.pioneer/blogs/tech-tips/pioneer-sphera-dmh-wt8000nex-dolby-atmos%C2%AE-iphone-compatibility-guide-may-2026) 公开支持无线 CarPlay 的 Atmos 播放，不能据此推断 Pixel 和 G9 的能力。后续需分别确认 iPhone 实际输入格式、解码声道数、车机协商格式、各声道听感和双声道回退。收到 6 声道 PCM 或转发 AAC 5.1 也不能证明车机收到了原生 Atmos 对象音频。

## 0.6.14 的验证范围

- 与 0.6.13 相同的包名和签名，versionCode 19。安装权限清单一致，四种 ABI 的 APAC 库与上一版逐字节相同，安装包对齐检查通过。
- 本轮 277 项 JVM 测试通过。Android 16 模拟器通过 19 项投屏回归，Android 10 另跑 5 项插线自动接入回归。两种系统各通过 2 项检测页测试。应用与接收模块的 Lint 均无错误，分别有 4 和 10 条警告。
- 两个模拟器均用正式包从 0.6.13 覆盖升级并核对了下载目录中的诊断文件。Android 10 模拟切换供电，60 秒后自动停止。Android 16 手动停止。两者均未把供电判成有线 ICCOA。
- 模拟器未连接真实 USB 配件。尚未在 Pixel 10a 或 G9 上验证本版，也未实测无线 iPhone 的输入格式。
