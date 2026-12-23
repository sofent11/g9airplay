# M6 0.6.10 · G9 桌面与仪表曲目信息

覆盖安装（`dist/CarBridge-G9-M6-0.6.10.apk`） · 校验（`dist/CarBridge-G9-M6-0.6.10.apk.sha256`） · 对应源码（`dist/CarBridge-G9-M6-0.6.10-source.zip`）

## 实车核对

0.6.9 在 G9 XOS 5.10 上已能播放音频。CarPlay 内的歌曲信息正确，车机系统卡片只显示 Remote Service。0.6.10 对接系统卡片，不改 CarPlay 画面、音频协商、APAC 解码、触控或麦克风设置，也不增加 Android 权限。车机可能把 Remote Service 固定显示在来源栏，验收时要单独看标题和歌手是否跟随歌曲变化。

停车连接车机，接入有线 iPhone，打开 Apple Music。建议选两首歌手和封面明显不同的歌。

1. 播放约 15 秒，回到 G9 桌面观察音乐卡片和仪表。核对歌名、歌手、封面及进度。
2. 切歌、暂停、继续，检查标题、封面和播放状态。切回 CarPlay 确认音频仍正常。
3. 若显示异常，在 USB 断开前点「调试 → 保存诊断」。再试一次断开 USB，检查旧曲目是否清除。

| 诊断现象 | 下一步判断 |
|---|---|
| iAP2 0x5001 收到 0 次 | 本次有线会话没有收到曲目更新。先核对 iPhone 订阅和回调。 |
| 收到更新但一直等待歌名 | 可能只有播放状态或时间。换歌后再次核对。 |
| 有歌名，方法 10 写出 0 次且待发送 | 重点检查 ICCOA 控制通道是否就绪和队列是否积压。 |
| 方法 10 写出次数增加，卡片仍空白 | Pixel 已写入控制连接。需对照 G9 的卡片位置、来源栏和 XOS 对消息的支持情况。计数不代表车机已显示。 |
| 有歌名但封面 0 B | 未收到匹配的可用封面，或图片超限、解码失败。文字仍可单独发送。 |

## 实现与验证范围

[有线接收](../carplay-rx/src/main/java/dev/carbridge/rx/WiredReceiver.kt)复用已有的 iAP2 订阅和文件传输回调。[DiPlay 的增量解析器](https://github.com/shihabal3amri/DiPlay/blob/bf1238ee49dde1f23dd0b8ced1f46893107095f8/shared/src/main/java/com/shilapi/xcertplay/media/CarPlayPlaybackStatus.kt)处理 0x5001。按传输 ID 关联封面。换歌重置旧进度和旧封面，断开车机时保留当前 USB 会话的最新状态。图片在后台降采样为不超过 48 KiB 的 JPEG。诊断不保存曲目文本或图片。

[发送端](../iccoa-tx/src/main/java/app/ft/iccoa/IccoaMusicInfo.kt)经已有 ICCOA 控制通道发送 [NotifyMusicInfo 方法 10](https://github.com/luanqibazao0123-bot/touareg-iccoa/blob/5c1d5f93759938e4ccda8a80a41ca8118ae99966/src/iccoa_crc_pb.h#L76-L88)。[字段定义参考](https://github.com/luanqibazao0123-bot/touareg-iccoa/blob/5c1d5f93759938e4ccda8a80a41ca8118ae99966/src/iccoa_crc_pb.c#L1049-L1100)来自另一款车机的公开实现，G9 的实际显示仍需现场验证。iPhone 播放应用名称不写入歌名或作者字段。

| 信息 | iAP2 组 / 字段 | ICCOA 字段 |
|---|---|---|
| 歌名 | 0 / 1 | 6 |
| 歌手 | 0 / 12 | 1 |
| 专辑 | 0 / 6 | 2 |
| 时长（毫秒） | 0 / 4 | 5 |
| 进度（毫秒） | 1 / 1 | 10 |
| 正在播放 | 1 / 0 | 12 |
| 封面 | 0 / 26 关联文件 | 13 |

普通播放时每推进约 5 秒同步一次进度。变更曲目、收到封面、暂停、恢复及向后跳转会触发更新。控制通道繁忙时仅保留最新待发状态。USB 拔线或换回测试源时清除已发曲目。播放状态消息与原来的音频启停消息独立。

使用合成 iAP2 数据，经本版 Release 的 Kotlin 接收、合并和发送编码，再交给独立的 C 语言接收端解码。核对播放、暂停、切歌和清空四组消息，包括中文、表情、封面和毫秒数。Android 16 模拟器另测后台封面压缩、USB 会话保留、控制通道缺席、诊断脱敏及投屏回归。以上测试无法代替 G9 系统卡片的实际显示验证。
