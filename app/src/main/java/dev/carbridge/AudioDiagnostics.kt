package dev.carbridge

import app.ft.iccoa.IccoaAudioPath
import app.ft.iccoa.IccoaAudioPath.Declaration
import app.ft.iccoa.PlaybackReport
import app.ft.iccoa.PlaybackResult
import app.ft.iccoa.PlaybackSample
import app.ft.iccoa.StreamStats
import app.ft.iccoa.WfdAudioCodec
import dev.carbridge.core.PcmLevel
import dev.carbridge.rx.ReceiverStats
import java.util.Locale
import kotlin.math.log10
import kotlin.math.roundToInt

internal enum class MusicMode(val label: String, val detail: String) {
    AUTO("自动 5.1", "车机接受时发送 5.1，否则发送双声道"),
    INPUT("5.1 转双声道", "优先接收 iPhone 的 APAC 5.1，混为双声道发给 G9"),
    STEREO("仅双声道", "iPhone 输入和车机传输都使用双声道");

    fun requestApac(carSurround: Boolean) = this == INPUT || (this == AUTO && carSurround)
}

/** The phone can switch codecs mid-song while the G9 stream stays in its negotiated layout. */
internal fun StreamStats.audioRoute(input: ReceiverStats?): String? {
    val path = audioPath ?: return null
    if (input == null || input.blocks == 0L || audio == 0L || path.test != null ||
        path.status != 200 || !path.playReceived || surroundFailure ||
        encoderLevel?.peaks?.size != path.outputChannels) return null
    val source = when (input.pcmChannels) {
        1 -> "单声道"
        2 -> "双声道"
        6 -> "5.1"
        else -> return null
    }
    return "iPhone $source → G9 ${if (path.surround) "5.1" else "双声道"}"
}

internal enum class ListeningResult(val label: String) {
    DISTINCT("各方向与提示相符"), FRONT("主要从前方或左右两侧出声"),
    PARTIAL("部分声道无声或方向不符"), SILENT("全程无声"), UNSURE("听不清方向")
}

private fun WfdAudioCodec.description(): String {
    val label = if (name == "AC3") "AC-3" else name
    if (channels.isEmpty()) return "$label 暂无已识别模式"
    if (name == "LPCM") {
        val rates = listOf("44.1", "48").filterIndexed { bit, _ -> has(bit) }
        return "LPCM ${rates.joinToString("/")} kHz 双声道"
    }
    return "$label ${channels.joinToString("/")} 声道"
}

internal fun IccoaAudioPath.summary(): String {
    val line = codecs.joinToString("  ·  ") { it.description() }
    return when (declaration) {
        Declaration.ABSENT -> "未返回音频列表，能力未知"
        Declaration.NONE -> "车机回复 none，未声明音频格式"
        Declaration.PARTIAL -> if (line.isBlank()) "无法确定音频格式" else "$line（部分已识别）"
        Declaration.PRESENT -> line
    }
}

internal fun StreamStats.audioSummary(input: ReceiverStats?): String = buildString {
    val path = audioPath
    append("车机声明  ·  ${path?.summary() ?: "等待车机回复"}")
    if (input != null) {
        append("\niPhone 输入  ·  ${input.audio}")
        if (input.inputRoute.isNotEmpty()) {
            append("\n${input.inputRoute}")
            append("\n音频 SETUP · ${input.setups.ifEmpty { "未收到" }}")
            append("\n音乐首包 · ${input.firstPacketMs?.let { "$it ms" } ?: "未收到"} · 有效 ${input.mediaPackets} · 异常 ${input.rejectedPackets}")
            append("\n音乐 PCM · ${input.blocks} 块 · 混音 ${input.mixedFrames} 采样帧")
            append("\n" + when {
                input.blocks > 0 -> "已解码 iPhone 音乐"
                input.mediaPackets > 0 -> "已收到音乐包，等待解码"
                input.rejectedPackets > 0 -> "收到音乐包但未通过校验"
                input.mediaSetup -> "音乐流已建立，等待 iPhone 发送数据"
                else -> "尚未建立音乐流，请检查 iPhone 播放和输出设备"
            })
        }
        if (input.bufferedStatus.isNotBlank()) append("\n缓冲音频  ·  ${input.bufferedStatus}")
        if (input.apacFrames > 0) append("\nAPAC 5.1  ·  累计解码 ${input.apacFrames} 帧")
        if (input.otherAudio.isNotBlank()) append("\n${input.otherAudio}")
        if (input.pcmRate > 0) append("\n解码输出  ·  PCM 16 位 / ${input.pcmRate} Hz / ${input.pcmChannels} 声道")
    }
    if (path == null) return@buildString
    audioRoute(input)?.let { append("\n音频路径  ·  $it") }
    val test = path.test
    append("\n手机发送  ·  ")
    when {
        !path.offered -> append("本次未声明 ${test?.label}，未发送")
        path.status == null -> append("等待参数确认")
        path.status != 200 -> append("参数未获接受，RTSP ${path.status}")
        !path.playReceived -> append("车机已接受参数，等待 PLAY")
        audio == 0L -> append("已收到 PLAY，等待首个音频帧")
        test != null -> append("${path.trial?.label} / 48 kHz")
        path.surround -> append("AAC-LC 5.1 / 48 kHz · 目标 ${path.liveBitrate / 1000} kbps")
        else -> append("AAC-LC 双声道 / 48 kHz · 目标 ${path.liveBitrate / 1000} kbps")
    }
    if (path.stereoReason.isNotEmpty()) append("\n双声道原因  ·  ${path.stereoReason}")
    if (surroundFailure) append("\n六声道 AAC 编码失败")
    if (discreteBlocks > 0) append("\n六声道送编码  ·  累计 $discreteBlocks 块")
    if (downmixedBlocks > 0) append("\n六声道混为双声道  ·  累计 $downmixedBlocks 块")
    if (path.surround && audio > 0 && (input == null || input.pcmChannels in 1..2))
        append("\n当前普通音源仅送前左、前右")
}

private fun PcmLevel.levelReport(label: String): String {
    val layout = when (peaks.size) {
        6 -> "C / L / R / Ls / Rs / LFE"
        2 -> "L / R"
        else -> "${peaks.size} 声道"
    }
    val levels = peaks.joinToString(" / ") {
        if (it == 0) "全零" else (20 * log10(it / 32768.0)).roundToInt().toString()
    }
    return "$label · 非零 $nonzeroBlocks/$blocks 块 · 末尾连续全零 ${trailingZeroMs} ms\n" +
        "峰值 dBFS（$layout）  $levels"
}

private fun playerAction(state: Int) = when (state) {
    0 -> "启动"
    2 -> "暂停"
    3 -> "恢复"
    else -> "状态 $state"
}

private val StreamStats.withoutMethod8 get() = audioPath?.trial?.wfdOnly == true
private val StreamStats.unexpectedControl get() = playerPending || playerQueued != 0 || playerWrite != null

internal fun StreamStats.playerSummary(): String = buildString {
    append("车机播放器（方法 8）· ")
    val sent = playerWrite
    if (withoutMethod8) {
        append("对照不发 · ")
        if (unexpectedControl) append("控制异常，对照无效 · ")
    }
    if (sent == null) append(if (withoutMethod8) "写出 0 次" else "尚未写出") else {
        append("写出 ${sent.count} 次 · 最近${playerAction(sent.state)} · 字段 4 = ${sent.field4} · ${sent.mime}")
        val path = audioPath
        if (path != null && (sent.field4 != path.outputChannels || sent.mime != path.outputMime))
            append(" · 与 M4 预期发送值不一致")
    }
    if (playerPending) append(" · 等待控制通道") else if (withoutMethod8) append(" · 无待发")
    append("\n已入队 $playerQueued 次 · 写出顺序 " +
        (sent?.recent?.joinToString(" → ") { playerAction(it) } ?: "无"))
}

internal fun StreamStats.playbackStatus(): String = buildString {
    val sent = playerWrite
    append("手机  ·  ")
    append(when {
        withoutMethod8 && unexpectedControl -> "方法 8 控制异常，对照无效"
        withoutMethod8 -> "对照不发方法 8 · 写出 0 次"
        playerPending -> "等待控制通道"
        playerQueued > (sent?.count ?: 0) -> "已入队，等待写出"
        sent == null -> "尚未写出播放请求"
        else -> "已写出 ${sent.recent.takeLast(3).joinToString(" → ") { playerAction(it) }} · 字段 4 = ${sent.field4}"
    })
    append("\n车机  ·  ${remotePlayback.lastOrNull() ?: "暂无播放指令"} · 收到方法 8 消息 $incomingPlayerMessages 次")
}

private fun PlaybackResult.message() = when (this) {
    PlaybackResult.WAITING -> "等待回复"
    PlaybackResult.DATA -> "已返回"
    PlaybackResult.NONE -> "未提供数值"
    PlaybackResult.MISSING -> "未返回该字段"
    PlaybackResult.INVALID -> "格式无法识别"
    PlaybackResult.REJECTED -> "车机拒绝查询"
    PlaybackResult.NOT_SENT -> "未发出"
    PlaybackResult.TIMEOUT -> "未收到回复"
    PlaybackResult.INTERRUPTED -> "查询中断"
}

private fun PlaybackSample.description(): String {
    val code = status?.let { "RTSP $it · " }.orEmpty()
    if (result != PlaybackResult.DATA) return code + result.message()
    val buffer = bufferMs?.let { "$it ms" } ?: "未提供"
    val pts = ptsField?.let {
        "0x%010X".format(Locale.ROOT, it) + (pts90k?.let { value -> "（$value / 90 kHz）" } ?: "（对齐方式未知）")
    } ?: "未提供"
    return "${code}缓冲 $buffer · PTS $pts"
}

internal fun PlaybackReport.summary(): String = buildString {
    append(if (round == null) "单独查询" else "第 $round 轮查询")
    val sdk = if (sdkResult == PlaybackResult.NOT_SENT) "查询未入队" else sdkVersion ?: sdkResult.message()
    append("  ·  车机 SDK  $sdk")
    val last = samples.lastOrNull()
    append("\n")
    when {
        interrupted -> append("查询中断")
        sampling -> append("读取播放状态  ·  ${samples.size} / 2")
        last == null -> append("没有播放读数")
        last.result != PlaybackResult.DATA -> append(last.description())
        else -> {
            val delta = ptsDelta
            append(when {
                delta == null && samples.any { it.ptsField != null } -> "PTS 无法比较"
                delta == null -> "PTS 未提供"
                delta == 0L -> "两次 PTS 相同"
                delta > 900_000L -> "PTS 跳变，请看详情"
                else -> "PTS 前进 ${(delta + 45) / 90} ms"
            })
            if (samples.any { it.bufferMs != null })
                append(" · 缓冲 " + samples.joinToString(" → ") { it.bufferMs?.toString() ?: "—" } + " ms")
        }
    }
}

internal fun PlaybackReport.details(): String = buildString {
    appendLine("车机播放状态查询 · 方法 24/25 与 WFD 音频状态，读数不证明扬声器出声")
    append(summary())
    for ((i, sample) in samples.withIndex())
        append("\n读数 ${i + 1} · 查询后 ${sample.elapsedMs} ms · ${sample.description()}")
}

internal fun StreamStats.audioReport(input: ReceiverStats?): String = buildString {
    appendLine("音频诊断 · ICCOA 投屏通道")
    appendLine(audioSummary(input))
    if (input != null && input.bufferedStatus.isNotBlank()) {
        appendLine("APAP 接收 ${input.bufferedPackets} 包 · 异常 ${input.bufferedRejected} 包 · 最近播放速率 ${input.bufferedRate ?: "未收到"}")
    }
    val path = audioPath ?: return@buildString
    val trial = path.trial
    if (trial != null && !trial.test.isAc3) {
        appendLine("试听封装 ${trial.framing.label} · ${trial.framing.headers} · 声道配置 ${trial.test.adtsConfiguration}")
        if (trial.test.channels == 2) appendLine("双声道基准 · 使用与多声道试听相同的发送路径")
        if (trial.test.channels == 8) appendLine("7.1 的前侧和环绕声道映射取决于接收端解码器。")
    }
    appendLine("M3 wfd_audio_codecs = ${path.declaredModes}")
    if (path.extended) appendLine("另有 WFD2 扩展字段，未按传统声道位图解释")
    if (path.offered) {
        appendLine("M4 选择 ${path.selection} · RTSP ${path.status ?: "未确认"} · PLAY ${if (path.playReceived) "已收到" else "未收到"}")
        if (path.status != null) appendLine("M4 应答 wfd_audio_codecs = ${path.m4ReplyAudio ?: "未返回该字段"}")
    }
    appendLine("车机发来 · AUDIO 端口请求 $audioPortRequests 次 · 方法 8 消息 $incomingPlayerMessages 次（含义未确认）")
    appendLine("M3 后车机 SET_PARAMETER 音频字段 · " + path.sinkAudioSettings.joinToString().ifEmpty { "未观察到" })
    if (path.playReceived) {
        appendLine("播放控制 · 最近最多 8 条，写出不代表车机出声")
        appendLine(playerSummary())
        appendLine("车机播放指令 · " + remotePlayback.joinToString(" → ").ifEmpty { "未观察到" })
        playbackReport?.let { appendLine(it.details()) }
    }
    input?.decodedLevel?.let { appendLine(it.levelReport("音乐解码后")) }
    encoderLevel?.let { appendLine(it.levelReport("AAC 编码前")) }
    if (audio > 0 && audioBytes > 0) {
        val samples = path.test?.samples ?: 1024
        val kbps = (audioBytes.toDouble() * 8 * 48 / (audio * samples)).toInt()
        val kind = if (path.test == null) "AAC 裸帧" else "测试音帧（含静音及帧头）"
        appendLine("$kind · 已写出 $audio 帧 · $audioBytes B · 平均 $kbps kbps")
    }
    audioTiming?.let {
        fun ms(ticks: Long) = String.format(Locale.ROOT, "%.1f", ticks / 90.0)
        appendLine("最近发送段 · 音频 PTS 早于最近 PCR ${it.beforePcr}/${it.frames} 帧 · " +
            "最小差 ${ms(it.minTicks)} ms · 最近差 ${ms(it.lastTicks)} ms · 最大音频帧 ${it.maxFrameBytes} B")
        appendLine("以上为发送端时间戳对比，不能据此判定车机丢帧。")
    }
    if (path.availableTests.isEmpty()) appendLine("未识别到可试听的 AAC 或 AC-3 格式")
    append("车机声明与参数应答不能证明独立声道出声或杜比全景声播放。")
}.trimEnd()
