package dev.carbridge

import app.ft.iccoa.PlayerWrite
import app.ft.iccoa.PlaybackReport
import app.ft.iccoa.PlaybackResult
import app.ft.iccoa.PlaybackSample
import app.ft.iccoa.StreamStats
import dev.carbridge.core.PcmMeter
import dev.carbridge.rx.ReceiverStats
import org.junit.Assert.*
import org.junit.Test

class AudioDiagnosticsTest {
    @Test fun distinguishesReceiverTimeFromMissingAndRejectedPlaybackReadings() {
        val first = PlaybackSample(PlaybackResult.DATA, 200, 90, 0, 1500)
        val second = first.copy(bufferMs = 40, ptsField = 180000L shl 7, elapsedMs = 3510)
        val good = PlaybackReport(PlaybackResult.DATA, "3.4.1", listOf(first, second), sampling = false)
        assertTrue(good.summary().contains("PTS 前进 2000 ms · 缓冲 90 → 40 ms"))
        assertTrue(good.details().contains("查询后 3510 ms · RTSP 200"))
        assertTrue(good.details().contains("车机 SDK  3.4.1"))
        assertTrue(good.copy(round = 2).summary().contains("第 2 轮查询"))
        assertTrue(good.details().contains("0x0000000000"))
        assertTrue(good.copy(samples = listOf(first, first)).summary().contains("两次 PTS 相同"))
        assertTrue(good.copy(samples = listOf(second, first)).summary().contains("PTS 跳变"))
        for (reply in listOf(PlaybackResult.MISSING, PlaybackResult.TIMEOUT, PlaybackResult.NONE,
            PlaybackResult.REJECTED, PlaybackResult.INVALID, PlaybackResult.NOT_SENT)) {
            val report = good.copy(samples = listOf(first, PlaybackSample(reply)))
            assertFalse(report.summary().contains("PTS 前进"))
            assertFalse(report.summary().contains("PTS 相同"))
            assertTrue(report.details().contains("读数 1"))
        }
        val unaligned = good.copy(samples = listOf(first, second.copy(ptsField = 1)))
        assertTrue(unaligned.summary().contains("PTS 无法比较"))
        assertTrue(unaligned.details().contains("对齐方式未知"))
        assertTrue(good.copy(interrupted = true).summary().contains("查询中断"))
    }

    @Test fun controlDiagnosticsDistinguishQueuedWrittenAndUnsolicitedMessages() {
        val waiting = StreamStats(playerPending = true, remotePlayback = listOf("RTSP PLAY"), incomingPlayerMessages = 1)
        assertTrue(waiting.playbackStatus().contains("等待控制通道"))
        assertTrue(waiting.playbackStatus().contains("RTSP PLAY"))
        assertTrue(waiting.playerSummary().contains("尚未写出"))
        val queued = waiting.copy(playerPending = false, playerQueued = 3)
        assertTrue(queued.playbackStatus().contains("已入队，等待写出"))
        val written = queued.copy(playerWrite = PlayerWrite(3, 3, 6, "audio/mp4a-latm", listOf(0, 2, 3)))
        assertTrue(written.playerSummary().contains("已入队 3 次 · 写出顺序 启动 → 暂停 → 恢复"))
        assertTrue(written.playbackStatus().contains("已写出 启动 → 暂停 → 恢复 · 字段 4 = 6"))
        assertFalse(written.playbackStatus().contains("已出声"))
    }

    @Test fun distinguishesSignalBeforeMuteFromSilentEncoderInput() {
        val before = PcmMeter()
        val after = PcmMeter()
        assertNull(before.snapshot())
        val block = ByteArray(4800 * 12)
        block[1] = -128
        block[4] = -1
        block[5] = -1
        block[11] = 64
        before.accept(block, 6, 48000)
        block.fill(0)
        after.accept(block, 6, 48000)
        val input = ReceiverStats(decodedLevel = before.snapshot())
        assertEquals(listOf(32768, 0, 1, 0, 0, 16384), input.decodedLevel!!.peaks)
        val output = requireNotNull(after.snapshot())
        assertEquals(0L, output.nonzeroBlocks)
        assertEquals(100L, output.trailingZeroMs)
        block[0] = 1
        after.accept(block, 6, 48000)
        val active = requireNotNull(after.snapshot())
        assertEquals(2L, active.blocks)
        assertEquals(1L, active.nonzeroBlocks)
        assertEquals(0L, active.trailingZeroMs)
        assertEquals(0, output.peaks[0])
    }

    @Test fun formatSwitchResetsPeaksAndInvalidBlocksAreIgnored() {
        val meter = PcmMeter()
        meter.accept(ByteArray(12) { 22 }, 6, 48000)
        meter.accept(ByteArray(4 * 441), 2, 44100)
        meter.accept(ByteArray(3), 1, 48000)
        val level = requireNotNull(meter.snapshot())
        assertEquals(listOf(0, 0), level.peaks)
        assertEquals(10L, level.trailingZeroMs)
        assertEquals(1L, level.blocks)
    }

    @Test fun onlyInputTestOffersApacWithoutACarSurroundPath() {
        assertFalse(MusicMode.AUTO.requestApac(false))
        assertTrue(MusicMode.AUTO.requestApac(true))
        assertTrue(MusicMode.INPUT.requestApac(false))
        assertTrue(MusicMode.INPUT.requestApac(true))
        assertFalse(MusicMode.STEREO.requestApac(false))
        assertFalse(MusicMode.STEREO.requestApac(true))
    }

    @Test fun neverDescribeAnOfferAsDecodedAudio() {
        val offered = ReceiverStats(bufferedStatus = "mainBuffered · 提供 APAC 65 / AAC 23")
        assertFalse(StreamStats().audioSummary(offered).contains("累计解码"))
        val active = offered.copy(pcmRate = 48_000, pcmChannels = 6, apacFrames = 42)
        assertTrue(StreamStats().audioSummary(active).contains("累计解码 42 帧"))
    }

    @Test fun waitingForPeerCannotBeReportedAsStereoNegotiation() {
        val waiting = StreamStats().audioReport(null)
        assertTrue(waiting.contains("等待车机回复"))
        assertFalse(waiting.contains("双声道"))
        assertFalse(waiting.contains("iPhone"))
    }

    @Test fun phoneFormatAndDecodedOutputAreDistinctFromEachOtherAndTheCar() {
        val input = ReceiverStats(audio = "原始格式未知 (0x1000000)", pcmRate = 44100, pcmChannels = 2,
            otherAudio = "未播放的音频流 100 · LPCM · 48000 Hz · 6 声道")
        val summary = StreamStats().audioSummary(input)
        assertTrue(summary.contains("iPhone 输入  ·  原始格式未知"))
        assertTrue(summary.contains("解码输出  ·  PCM 16 位 / 44100 Hz / 2 声道"))
        assertTrue(summary.contains(input.otherAudio))
        assertFalse(summary.contains("手机发送"))
    }
}
