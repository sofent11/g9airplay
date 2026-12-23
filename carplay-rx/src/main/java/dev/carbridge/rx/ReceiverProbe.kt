package dev.carbridge.rx

import android.content.Context
import android.view.MotionEvent
import android.view.Surface
import com.shilapi.xcertplay.network.CarPlayVpnService
import java.util.Locale

/** Foreground, local preview only. A wired attempt never falls back to the recording. */
class ReceiverProbe(
    context: Context, surface: Surface, accessory: Accessory?, private val fail: (String) -> Unit,
) : AutoCloseable {
    val offline = accessory == null
    @Volatile var status = if (offline) "离线回放 · M2 录像" else "准备 USB 接收"
        private set
    private val steps = ArrayDeque<String>()
    private val wired = accessory?.let { WiredReceiver(context, it, plan, ::progress, fail) }
    private val local = if (offline) LocalHid(plan.streamWidth, plan.streamHeight) else null
    private val source = wired?.source ?: CarPlaySource(checkNotNull(local)::encode)
    private val preview = PhonePreview(surface, plan, source, offline, fail)
    @Volatile private var closed = false
    private val replay = if (!offline) null else Thread({
        try {
            val recording = M2Recording(context.applicationContext.assets, source)
            var lap = 1
            while (!closed) {
                status = "离线回放 · M2 录像 · 第 ${lap++} 轮"
                recording.playOnce(preview::awaitPlayback)
            }
        } catch (e: Exception) {
            if (!closed) fail("回放失败 · ${e.javaClass.simpleName}")
        }
    }, "CarBridge-M2")
    var audible: Boolean
        get() = preview.audible
        set(value) { preview.audible = value }

    private fun progress(text: String) = synchronized(steps) {
        if (steps.lastOrNull() != text) {
            if (steps.size == 32) steps.removeFirst()
            steps.addLast(text)
        }
        status = text
    }

    fun start() {
        preview.start()
        source.play(plan, preview)
        if (wired != null) wired.start() else checkNotNull(replay).start()
    }

    fun touch(event: MotionEvent, width: Int, height: Int) = source.previewTouch(event, width, height)

    fun report(): String {
        val stats = source.snapshot()
        return buildString {
            if (!offline) {
                if (stats.wiredTrust.isNotEmpty()) appendLine("有线信任 · ${stats.wiredTrust}")
                appendLine(when {
                    preview.rendered > 0 -> "本机已显示 iPhone 视频"
                    stats.frames > 0 -> "已收视频帧，尚未显示"
                    else -> "尚未收到可用视频帧"
                })
            }
            val label = if (offline) "HID 本地编码" else "HID 会话发送"
            appendLine("$label  ${stats.touches} 次  ·  失败 ${stats.touchFailures} 次")
            local?.let { hid ->
                appendLine(hid.reportHex ?: "轻触预览查看 HID 字节")
            }
            appendLine()
            appendLine(stats.video)
            appendLine("接收 ${stats.frames} 帧  ·  IDR ${stats.keys}  ·  %.1f fps".format(Locale.ROOT, stats.fps))
            appendLine("本机预览 ${preview.rendered} 帧  ·  丢弃 ${stats.videoDrops + preview.videoDrops} 帧")
            appendLine("视频 PTS  ${stats.lastVideoUs} μs")
            if (stats.videoIssue.isNotBlank()) appendLine(stats.videoIssue)
            appendLine()
            appendLine(stats.audio)
            appendLine("PCM16 LE  ${stats.blocks} 块  ·  ${stats.pcmBytes} B")
            if (stats.pcmRate > 0) appendLine("媒体输入 ${stats.pcmRate} Hz  ·  ${stats.pcmChannels} 声道  ·  最近 ${stats.pcmChunk} B")
            if (stats.prompt.isNotBlank()) appendLine("${stats.prompt} · ${stats.promptBlocks} 块")
            appendLine("混音 48 kHz 双声道 · 压低 ${stats.duckCount} 次 · 限幅 ${stats.clipped} 采样")
            appendLine("播放器写入 ${preview.playbackBytes} B  ·  丢弃 ${stats.audioDrops + preview.audioDrops} 块")
            appendLine("音频 PTS  ${stats.lastAudioUs} μs")
            if (stats.audioIssue.isNotBlank()) appendLine(stats.audioIssue)
            if (stats.otherAudio.isNotBlank()) appendLine(stats.otherAudio)
            if (!offline) synchronized(steps) {
                if (steps.isNotEmpty()) {
                    appendLine()
                    appendLine("本次 USB 连接过程")
                    steps.forEach { appendLine(it) }
                }
            }
        }.trimEnd()
    }

    override fun close() {
        if (closed) return
        closed = true
        replay?.interrupt()
        if (wired != null) wired.close() else source.close()
        preview.close()
    }

    companion object {
        private val plan = M2Recording.plan
        fun vpnConsent(context: Context) = CarPlayVpnService.prepare(context)
        fun usbCheck(context: Context): String? = UsbLinkCheck.connectionIssue(context)
    }
}
