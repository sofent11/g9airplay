package dev.carbridge.core

/** Fixed 48 kHz test material. No live PCM, microphone or phone audio enters this path. */
enum class SpeakerTest(val codec: String, val channels: Int, val layout: String) {
    AAC_20("AAC", 2, "2.0"),
    AAC_51("AAC", 6, "5.1"),
    AAC_40("AAC", 4, "4.0"),
    AAC_71("AAC", 8, "7.1"),
    AC3_51("AC3", 6, "5.1"),
    AC3_40("AC3", 4, "4.0");

    val isAc3 get() = codec == "AC3"
    val supportsWfdOnly get() = this == AAC_20 || this == AAC_51
    val samples get() = if (isAc3) 1536 else 1024
    val label get() = (if (isAc3) "AC-3" else "AAC-LC") + " " + layout
    val adtsConfiguration get() = if (channels == 8) 7 else channels
}

/** Each comparison changes transport headers only. The AAC access units stay identical. */
enum class AacFraming(val code: String, val title: String, val marker: Int, val padding: Int) {
    ORIGINAL("A", "原封装", 0xf1, 0),
    PADDED("B", "仅 PES 补齐", 0xf1, 2),
    MPEG2_ID("C", "仅改 ADTS 标记", 0xf9, 0),
    BOTH("D", "两项同时改", 0xf9, 2);

    val label get() = "$code · $title"
    val headers get() = "ADTS FF ${marker.toString(16).uppercase()} · PES 可选头 ${5 + padding} B"
}

/** Scoped to one manual connection. Live projection never has a trial. */
data class SpeakerTrial(
    val test: SpeakerTest,
    val framing: AacFraming = AacFraming.ORIGINAL,
    // Omit only the phone's method 8 messages. WFD PLAY/PAUSE and all media stay unchanged.
    val wfdOnly: Boolean = false
) {
    init {
        require(!test.isAc3 || framing == AacFraming.ORIGINAL)
        require(!wfdOnly || (test.supportsWfdOnly && framing == AacFraming.ORIGINAL))
    }
    val optionLabel get() = if (wfdOnly) "${framing.code} · 不发方法 8" else framing.label
    val label get() = if (test.isAc3) test.label else "${test.label} · $optionLabel"
}

/** Complete ADTS or AC-3 access units from the bundled channel identification sequence. */
interface SpeakerTestSink : MediaSink {
    fun testFrame(data: ByteArray, ptsUs: Long)
}
