package app.ft.iccoa

import dev.carbridge.core.SpeakerTest
import dev.carbridge.core.SpeakerTrial
import java.util.Locale

// CarBridge. WFD v2.1 tables 43–45 apply to wfd_audio_codecs only, not to wfd2_*.
data class WfdAudioCodec(val name: String, val mask: Long, val latency: Int) {
    fun has(bit: Int) = mask and (1L shl bit) != 0L
    val modes: String get() = modeLine(name, mask, latency)
    val channels: List<Int> get() = when (name) {
        "LPCM" -> if (has(0) || has(1)) listOf(2) else emptyList()
        "AAC" -> (0..3).filter(::has).map { 2 + 2 * it }
        "AC3" -> (0..2).filter(::has).map { 2 + 2 * it }
        else -> emptyList()
    }

    val unknownBits: Boolean get() = mask > when (name) {
        "LPCM" -> 3L
        "AAC" -> 15L
        "AC3" -> 7L
        else -> 0L
    }
}

private fun modeLine(name: String, mask: Long, latency: Int) =
    "%s %08X %02X".format(Locale.ROOT, name, mask, latency)

data class IccoaAudioPath internal constructor(
    val codecs: List<WfdAudioCodec>,
    val declaration: Declaration,
    val extended: Boolean,
    val trial: SpeakerTrial?,
    val status: Int? = null,
    val playReceived: Boolean = false,
    val surround: Boolean = false,
    val stereoReason: String = "",
    val sinkAudioSettings: Set<String> = emptySet(),
    val m4ReplyAudio: String? = null,
) {
    enum class Declaration { ABSENT, NONE, PARTIAL, PRESENT }
    val test get() = trial?.test
    val declaredModes get() = codecs.joinToString(", ") { it.modes }.ifEmpty { declaration.name }
    val availableTests = SpeakerTest.entries.filter { trial ->
        codecs.any { it.name == trial.codec && trial.channels in it.channels }
    }
    val offered get() = test == null || test in availableTests
    // M4, the TS audio header and the head unit's player must describe the same output.
    private val selectedMode get() = if (surround) SpeakerTest.AAC_51 else test
    val outputChannels get() = selectedMode?.channels ?: 2
    val outputMime get() = if (selectedMode?.isAc3 == true) "audio/ac3" else "audio/mp4a-latm"
    val selection: String get() {
        val mode = selectedMode ?: return STEREO
        return modeLine(mode.codec, 1L shl (mode.channels / 2 - 1), 0)
    }
    val liveChannels get() = if (surround) SpeakerTest.AAC_51.channels else 2
    val liveBitrate get() = if (surround) AAC_51_BITRATE else AAC_BITRATE

    companion object {
        const val AAC_BITRATE = 192_000
        const val AAC_51_BITRATE = 384_000
        internal const val STEREO = "AAC 00000001 00"
        private val field = Regex("""(LPCM|AAC|AC3)[ \t]+([0-9a-f]{8})[ \t]+([0-9a-f]{2})""", RegexOption.IGNORE_CASE)

        /** Store only known codec tokens and numeric fields. Never persist the response or EDID. */
        internal fun parse(body: String, trial: SpeakerTrial? = null): IccoaAudioPath {
            var extended = false
            var state = Declaration.ABSENT
            val codecs = mutableListOf<WfdAudioCodec>()
            for (line in body.lineSequence()) {
                val key = line.substringBefore(':').trim().lowercase(Locale.ROOT)
                if (key == "wfd2_audio_codecs" || key == "wfd2_cta_datablock_collection") extended = true
                if (key != "wfd_audio_codecs") continue
                if (state != Declaration.ABSENT) {
                    // Multiple declarations are ambiguous. Do not auto-select any of them.
                    state = Declaration.PARTIAL
                    codecs.clear()
                    continue
                }
                val value = line.substringAfter(':', "").trim()
                if (value.equals("none", true)) {
                    state = Declaration.NONE
                    continue
                }
                state = Declaration.PRESENT
                for (part in value.split(',')) {
                    val values = field.matchEntire(part.trim())?.groupValues
                    if (values == null || codecs.size == 8) {
                        state = Declaration.PARTIAL
                        continue
                    }
                    val codec = WfdAudioCodec(values[1].uppercase(Locale.ROOT), values[2].toLong(16), values[3].toInt(16))
                    if (codec.unknownBits) state = Declaration.PARTIAL
                    codecs += codec
                }
            }
            return IccoaAudioPath(codecs.toList(), state, extended, trial)
        }
    }
}

/** Per-connection snapshot. UI readers can also see M3 when M4 or SETUP never succeeds. */
internal class IccoaAudioNegotiation(val trial: SpeakerTrial? = null, private val prefer51: Boolean = false) {
    @Volatile var path: IccoaAudioPath? = null
        private set

    fun received(body: String, prepare51: () -> Boolean = { false }): Boolean {
        val next = IccoaAudioPath.parse(body, trial)
        path = when {
            trial != null || !prefer51 -> next
            next.declaration != IccoaAudioPath.Declaration.PRESENT ||
                next.codecs.count { it.name == "AAC" } != 1 ||
                SpeakerTest.AAC_51 !in next.availableTests -> next.copy(stereoReason = "未明确声明 AAC 5.1")
            !prepare51() -> next.copy(stereoReason = "手机六声道 AAC 编码器不可用")
            else -> next.copy(surround = true)
        }
        return next.offered
    }

    /** A negative response to the first live 5.1 selection gets exactly one stereo M4. */
    fun response(status: Int?, body: String = ""): Boolean {
        val current = path ?: return false
        if (current.surround && status != 200 && !current.playReceived) {
            path = current.copy(surround = false, status = null,
                stereoReason = "AAC 5.1 被拒绝 · RTSP ${status ?: "未知"}")
            return true
        }
        // A 200 by itself need not contain any audio confirmation. Keep only normalized codec fields.
        val reply = if (body.isBlank()) null else IccoaAudioPath.parse(body)
        path = current.copy(status = status, m4ReplyAudio = when (reply?.declaration) {
            null, IccoaAudioPath.Declaration.ABSENT -> null
            IccoaAudioPath.Declaration.PRESENT -> reply.declaredModes
            else -> reply.declaration.name
        })
        return false
    }

    fun play() {
        if (trial != null || prefer51) check(path?.status == 200 && path?.offered == true)
        path = path?.copy(playReceived = true)
    }

    /** Observe sink-initiated SET_PARAMETER names only. Do not change our negotiated output. */
    fun observeSinkSettings(body: String) {
        val current = path ?: return
        val names = body.lineSequence().map { it.substringBefore(':', "").trim().lowercase(Locale.ROOT) }
            .filter { it == "wfd_route" || it == "wfd_audio_codecs" || it == "wfd2_audio_codecs" }
            .toSet()
        if (names.isNotEmpty()) path = current.copy(sinkAudioSettings = current.sinkAudioSettings + names)
    }
}
