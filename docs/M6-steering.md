# M6 0.6.11 · G9 方向盘控制有线 CarPlay

同签名安装包（`dist/CarBridge-G9-M6-0.6.11.apk`） · 校验（`dist/CarBridge-G9-M6-0.6.11.apk.sha256`） · 源码（`dist/CarBridge-G9-M6-0.6.11-source.zip`）

方向盘按键能否控制 Apple Music，取决于 G9 是否把按键事件交给 ICCOA。0.6.11 自动处理两种已知的车端格式，不需要新权限或在 Pixel 上启用无障碍。车机保留的按键不会传给 CarBridge。不同车机、媒体来源和前后台状态可能有差异。目前尚未确认 XOS 5.10 的实际行为。

## 停车验证

1. 保持低音量，照常连接 G9 和有线 iPhone。在 CarPlay 中打开 Apple Music，播放含多首歌的播放列表。先确认触屏切歌正常。
2. 让 CarPlay 保持前台。依次短按下一曲、上一曲、暂停、播放。每次间隔约两秒。若只有一个播放/暂停键，按两次。注意上一曲也可能先让本曲从头播放。
3. 以 iPhone 或 CarPlay 内的歌曲与播放进度为准。G9 卡片显示是另一条链路。观察是否一次按键跳两首，或触发了车机自己的播放器。
4. 保持 USB 连接，在 Pixel 点「调试 → 保存诊断」。若返回 G9 桌面后音乐仍在继续，可在该状态下重复一轮再导出一份，便于区分前后台差异。

## 怎么读诊断

| 字段 | 含义 |
|---|---|
| 车机按键 · UIBC / 方法 12 | 本次车机连接中，两条通道收到的按键事件数。一次按下及释放通常共计两条。 |
| 转交 / 重复 | 当前 iPhone 接收端接受的命令次数，以及被过滤的重复按下次数。 |
| 未转交 / 其他或无效 | 未处于有效投送、等待超时、队列已满，或收到非目标键及格式不匹配的消息。 |
| 最近按下 | 最多六次已识别媒体键的来源和键码，U 表示 UIBC，C 表示控制方法 12。不会导出任意键盘输入或原始载荷。 |
| CarPlay 媒体键 HID | 当前 iPhone 会话的按下与释放都写出才计一次成功。不能据此推断 iPhone 一定执行了命令。 |
| 正在播放 · iAP2 0x5001 | iPhone 回传的播放状态，帮助区分歌曲操作与车机卡片更新。 |

若两个车端计数都没增加，先核对投屏是否仍在播放、媒体来源是否仍为互联，以及车机是否接管了按键。若计数增加而转交为零，查看重复、未转交和其他或无效。若 HID 完整写出而 Apple Music 无反应，核对 iPhone 当前媒体应用、播放队列及 CarPlay 内触屏操作。发生异常时保留现场诊断、当时按键顺序和界面位置即可。

## 映射

| 车机动作 | 输入键码 | CarPlay 媒体 HID 按下 / 释放 |
|---|---:|---|
| 上一曲 | 88 | 05 / 00 |
| 下一曲 | 87 | 04 / 00 |
| 播放 | 126 | 01 / 00 |
| 暂停 | 127 | 02 / 00 |
| 播放与暂停切换 | 85 | 03 / 00 |

[车端事件解析](../iccoa-tx/src/main/java/app/ft/iccoa/IccoaMediaKeys.kt)识别 UIBC 的 type 2 JSON 及已认证控制通道上的 CustomKeyEvent。方法 12 的 Protobuf 字段 1 是动作、2 是键码、3 是修饰状态、4 是时间戳。DOWN 为 0，允许按 proto3 规则省略。UP 只清除按住状态。不同通道在 180 毫秒内重复报告同一动作时只转发一次，同通道收到完整的两次按下和释放仍可快速连按。按住时过滤重复 DOWN，丢失释放后允许在静默超过 1.2 秒时重新识别。

[接收端](../carplay-rx/src/main/java/dev/carbridge/rx/CarPlaySource.kt)复用有线会话的控制线程和 CarPlay 媒体 HID 设备 2a2a2a2c。按下与释放成对写入，切换来源、暂停投送或重新连接后不补发旧按键。音量、语音、电话及焦点移动键不映射。该版本不做长按快进快退，不接管 Pixel 全局蓝牙媒体键，也不启动或强制选择 Apple Music。

## 依据和离线验证

- [Android 媒体键定义](https://developer.android.com/reference/android/view/KeyEvent)与[车端媒体键映射](https://github.com/nuking303/DPcar/blob/0f5e3462a694ab5700c0376c9be7246762e79954/source/app/src/main/java/com/qplay/app/MediaKeyMap.java)用于核对标准键码。
- [UIBC 按键事件](https://github.com/luanqibazao0123-bot/touareg-iccoa/blob/5c1d5f93759938e4ccda8a80a41ca8118ae99966/src/iccoa_session.c#L2182-L2188)和[方法 12 编码](https://github.com/luanqibazao0123-bot/touareg-iccoa/blob/5c1d5f93759938e4ccda8a80a41ca8118ae99966/src/iccoa_crc_pb.c#L1143-L1152)来自其他车端的公开实现。用该 C 编码器生成含时间戳的 14 条按键事件，Release Kotlin 解析后得到 5 个媒体命令，过滤了音量和语音。
- [DiPlay 媒体按钮](https://github.com/shihabal3amri/DiPlay/blob/bf1238ee49dde1f23dd0b8ced1f46893107095f8/shared/src/main/java/com/shilapi/xcertplay/airplay/CarPlayMediaButton.kt)与本地 AirPlayHid 描述符用于核对按下索引。单元测试检查双声道和 APAC 两套配置中的设备声明。
- Android 16 模拟器通过本地 UIBC 套接字发送分片、连续和重复按键，检查触控并行、暂停、恢复及拔线。另在会话层之后注入方法 12 消息，核对 HID 报告字节、APAC 5.1 和双声道回退。未模拟 G9 的物理按键分发或 Apple Music 的实际响应。
