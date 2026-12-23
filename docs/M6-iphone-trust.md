# M6 0.6.12 · 记住有线 iPhone 配对

签名 APK（`dist/CarBridge-G9-M6-0.6.12.apk`） · SHA-256（`dist/CarBridge-G9-M6-0.6.12.apk.sha256`） · 对应源码（`dist/CarBridge-G9-M6-0.6.12-source.zip`）

## 首次连接和复测

同签名 M6 直接覆盖升级，保留车机配对、偏好和已经导入的 CarPlay 认证资源。0.6.11 每次接线都会创建新的主机标识和证书，连接结束后不会保存。升级前的信任无法恢复。

1. 停车后照常连接 G9 和 USB iPhone。解锁 iPhone，确认是自己连接的 Pixel 后点“信任”。按 iOS 提示输入锁屏密码。
2. 等待 CarPlay 出画面，在「调试」的连接统计里查看「有线信任 · 已加密保存 iPhone 配对」。也可在无车机时通过「调试 → 本机接收验证 → 连接 USB iPhone」复测。
3. 结束 USB 会话，拔线重插，重新连接同一部 iPhone。预期显示「有线信任 · 已复用 iPhone 配对」。重启 Pixel 并解锁后可以再测一次。
4. 如仍重复提示，请记录弹窗出现在哪部手机、弹窗标题和两次「有线信任」状态。需要排查时在结束投屏前保存诊断。无需提供任何配对凭据。

## 解读提示

| 看到的提示或状态 | 含义与处理 |
|---|---|
| 已更新 iPhone 配对 | iOS 明确拒绝旧记录，重新信任后已更新本机记录。 |
| 仅本次有效 | 本次可继续使用。加密存储未成功，下次可能再次提示。请检查 Pixel 可用空间，解锁后重试。 |
| 无法读取 iPhone 配对 | 先解锁 Pixel 后重试。若持续失败，在断开 USB 会话后使用「调试 → 忘记 iPhone 配对」，再重新信任。 |
| Android 询问是否允许访问 USB 设备 | 这是 Android 的 USB 设备授权。设备重新枚举后可能再次询问。 |
| iPhone 要求解锁、允许连接有线配件或允许锁定时使用 CarPlay | 这些由 iOS 独立控制，保留有线配对不会替代它们。 |

「忘记 iPhone 配对」需要二次确认，仅删除 CarBridge 本机保存的所有 iPhone 配对及对应加密密钥，不影响车机快连或配件认证资源。它不会在 iPhone 上执行全局信任重置。换手机、卸载或清除应用数据、在 iPhone 上还原位置与隐私，或配对记录长期未使用而过期，都可能需要再次授权。参见 [Apple 的信任提醒说明](https://support.apple.com/zh-cn/109054) 和 [Apple 平台安全的物理配对说明](https://support.apple.com/guide/security/physical-pairing-model-security-secadb5b6434/web)。

## 实现与边界

- [WiredReceiver](../carplay-rx/src/main/java/dev/carbridge/rx/WiredReceiver.kt) 通过 USB Lockdown 读取当前 iPhone 的设备公钥。按摘要选择记录，不尝试使用另一台手机最近保存的记录。首次配对、车机投送、本机预览和 APAC 回退共用同一接收入口。
- [WiredTrust](../carplay-rx/src/main/java/dev/carbridge/rx/WiredTrust.kt) 优先用原身份建立经过证书验证的会话。只有未找到该手机的记录，或 StartSession 明确返回 `InvalidHostID`、`InvalidPairRecord` 时，才发起正常配对。拒绝后停止本次尝试。超时、锁屏、拔线或 TLS 异常不会删除记录或自动重新配对。
- [WiredPairings](../carplay-rx/src/main/java/dev/carbridge/rx/WiredPairings.kt) 在 CarKit 通道建立后，将本次主机身份和 TLS 必要材料以 AES-GCM 加密，按设备绑定后原子写入应用私有免备份目录。密钥由 [Android Keystore](https://developer.android.com/privacy-and-security/keystore) 管理。不存储 EscrowBag、Wi-Fi 地址和闲置的主机私钥。诊断仅记录固定状态文案。加密失败时禁止明文回退。

## 本版验证

- 发布包版本为 `0.6.12-m6`，包名 `dev.carbridge.g9.m6`，版本号 17。与 0.6.11 的签名、权限及四种架构的 APAC 库一致。SHA-256 为 `d6740e68c78a46f86ead3295530aee21019ae34446382da16af92a5d53e82e99`。
- 265 项本地单元测试通过，其中 10 项覆盖首次授权、正常复用、明确失效、拒绝、取消、临时故障与存储失败。应用与接收模块 Lint 共 0 个错误，14 个警告，均位于本次未改动的代码和构建配置中。
- Android 16 ARM64 模拟器通过 23 项接收与 USB 相关测试、4 项 ICCOA 媒体回环测试和 13 项投屏回归测试。Android 10 ARM64 模拟器另跑了 9 项 USB 与配对测试。
- Android 10 和 16 上都完成了 0.6.11 → 0.6.12 覆盖升级及启动检查。使用合成身份验证加密落盘、设备隔离、损坏处理、清除、强制停止进程后的恢复，以及同一份恢复记录连续建立两条双向认证 TLS 通道并收发数据。
- Pixel 10a 已从 0.6.11 覆盖安装。系统显示版本正确，原始安装时间不变，读回 APK 的校验值与发布包一致。模拟对端无法验证 iPhone 的真实 USB 枚举与 iOS 信任弹窗，需按上面的步骤复测。
