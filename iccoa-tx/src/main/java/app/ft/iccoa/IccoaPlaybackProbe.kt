package app.ft.iccoa

import app.ft.core.ProtoReader

/** The two queries are independent. A missing value is never converted to zero. */
enum class PlaybackResult { WAITING, DATA, NONE, MISSING, INVALID, REJECTED, NOT_SENT, TIMEOUT, INTERRUPTED }

data class PlaybackSample(
    val result: PlaybackResult,
    val status: Int? = null,
    val bufferMs: Int? = null,
    val ptsField: Long? = null,
    val elapsedMs: Long = 0
) {
    // WFD 2.1 §6.1.27 puts the 33-bit, 90 kHz PTS in the upper bits of ten hex digits.
    // Keep a non-aligned value for diagnosis without guessing its clock scale.
    val pts90k get() = ptsField?.takeIf { it and 127L == 0L }?.ushr(7)

    internal companion object {
        const val PARAMETER = "wfd2_audio_playback_status"
        private val value = Regex("""(none|[0-9]{4})[ \t]+(none|[0-9a-f]{10})""", RegexOption.IGNORE_CASE)

        fun parse(status: Int?, body: String): PlaybackSample {
            if (status == null) return PlaybackSample(PlaybackResult.INVALID)
            if (status != 200) return PlaybackSample(PlaybackResult.REJECTED, status)
            val fields = body.lineSequence().filter { it.substringBefore(':').trim().equals(PARAMETER, true) }
                .take(2).toList()
            if (fields.isEmpty()) return PlaybackSample(PlaybackResult.MISSING, status)
            val field = fields.singleOrNull()?.substringAfter(':', "")?.trim()
                ?: return PlaybackSample(PlaybackResult.INVALID, status)
            if (field.equals("none", true)) return PlaybackSample(PlaybackResult.NONE, status)
            val values = value.matchEntire(field)?.groupValues ?: return PlaybackSample(PlaybackResult.INVALID, status)
            val buffer = values[1].toIntOrNull()
            val pts = values[2].toLongOrNull(16)
            val state = if (buffer == null && pts == null) PlaybackResult.NONE else PlaybackResult.DATA
            return PlaybackSample(state, status, buffer, pts)
        }
    }
}

data class PlaybackReport(
    val sdkResult: PlaybackResult,
    val sdkVersion: String? = null,
    val samples: List<PlaybackSample> = emptyList(),
    val sampling: Boolean = true,
    val interrupted: Boolean = false,
    val round: Int? = null
) {
    val busy get() = sampling || sdkResult == PlaybackResult.WAITING
    val ptsDelta: Long? get() {
        if (samples.size != 2) return null
        val first = samples.first().pts90k ?: return null
        val second = samples.last().pts90k ?: return null
        return (second - first) and 0x1ffffffffL
    }
}

/** Main-thread, connection-local. Only a manual action starts sampling, never PLAY or a retry. */
internal class IccoaPlaybackProbe(
    private val now: () -> Long,
    private val after: (Long, () -> Unit) -> Unit,
    private val send: (Int, ByteArray) -> Boolean,
    private val read: ((PlaybackSample) -> Unit) -> Unit
) {
    companion object {
        const val CONFIG_REQUEST = 24
        const val CONFIG_RESPONSE = 25
        // Only keep the numeric prefix. Field 17 sometimes includes a build date and a revision.
        private val version = Regex("""^[vV]?([0-9]{1,3}(?:\.[0-9]{1,4}){1,3})(?:$|[-+_ ])""")
    }

    var report: PlaybackReport? = null
        private set
    private var generation = 0

    fun start(round: Int? = null): Boolean {
        if (report?.busy == true) return false
        val id = ++generation
        val start = now()
        val known = report?.sdkVersion
        val sdk = when {
            known != null -> PlaybackResult.DATA
            send(CONFIG_REQUEST, byteArrayOf()) -> PlaybackResult.WAITING
            else -> PlaybackResult.NOT_SENT
        }
        report = PlaybackReport(sdk, known, round = round)
        if (sdk == PlaybackResult.WAITING) after(3_000) {
            if (generation == id && report?.sdkResult == PlaybackResult.WAITING)
                report = report?.copy(sdkResult = PlaybackResult.TIMEOUT)
        }
        // First tone starts at 1.324 s. The second stereo slot starts 2.048 s later.
        val first = if (round != null) 1_500L else 0L
        fun sample() {
            if (generation != id) return
            read { value ->
                if (generation != id) return@read
                val current = report ?: return@read
                val elapsed = now() - start
                val readings = current.samples + value.copy(elapsedMs = elapsed)
                val again = readings.size == 1 && value.result == PlaybackResult.DATA
                report = current.copy(samples = readings, sampling = again)
                if (again) after(maxOf(500L, first + 2_048L - elapsed)) { sample() }
            }
        }
        after(first) { sample() }
        return true
    }

    fun config(body: ByteArray) {
        val current = report ?: return
        if (current.sdkResult != PlaybackResult.WAITING) return
        // The response can include addresses, custom data and vehicle identifiers. Never log it.
        val values = ProtoReader(body).fields[17]
        val bytes = values?.singleOrNull() as? ByteArray
        val sdk = bytes?.takeIf { it.size in 1..96 }?.let { version.find(it.toString(Charsets.US_ASCII)) }
            ?.groupValues?.get(1)
        val status = when {
            sdk != null -> PlaybackResult.DATA
            values == null -> PlaybackResult.MISSING
            bytes?.isEmpty() == true -> PlaybackResult.NONE
            else -> PlaybackResult.INVALID
        }
        report = current.copy(sdkResult = status, sdkVersion = sdk)
    }

    fun interrupt() {
        val current = report ?: return
        if (!current.busy) return
        generation++
        val state = if (current.sdkResult == PlaybackResult.WAITING) PlaybackResult.INTERRUPTED else current.sdkResult
        report = current.copy(sdkResult = state, sampling = false, interrupted = true)
    }
}
