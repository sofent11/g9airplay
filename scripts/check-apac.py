#!/usr/bin/env python3
"""Compare synthetic Apple APAC channel audio on macOS and an arm64 Android emulator.

Generate the APK instrumentation fixture, or test the decoder on Android via a transient executable.
Only accepts tones generated here. No network session or phone capture is used.
"""
import argparse
import array
import math
import json
from pathlib import Path
import re
import statistics
import struct
import subprocess
import sys
import tempfile
import wave

ROOT = Path(__file__).resolve().parents[1]
RATE, SLOT = 48000, 32768
# CoreAudioTypes.h layout tags. An 8-channel layout alone cannot distinguish
# rear speakers (7.1) from height speakers (5.1.2).
LAYOUTS = {
    "5.1": ("MPEG_5_1_D", 0x007c0006),
    "5.1.2": ("Atmos_5_1_2", 0x00c20008),
    "7.1": ("MPEG_7_1_C", 0x00800008),
    "5.1.4": ("Atmos_5_1_4", 0x00c3000a),
    "7.1.2": ("Atmos_7_1_2", 0x00c4000a),
    "7.1.4": ("Atmos_7_1_4", 0x00c0000c),
}


def run(*args, data=None):
    return subprocess.run(args, input=data, stdout=subprocess.PIPE, check=True).stdout


def tones(path, order):
    channels = len(order)
    pcm = array.array("h", [0]) * ((channels + 1) * SLOT * channels)
    for slot, channel in enumerate(order):
        freq = 65 if slot == 3 else 300 + slot * 72
        for t in range(SLOT // 2):
            gain = min(1, t / 960, (SLOT // 2 - t) / 960)
            pos = ((slot + 1) * SLOT + t) * channels + channel
            pcm[pos] = round(2000 * gain * math.sin(math.tau * freq * t / RATE))
    with wave.open(str(path), "wb") as output:
        output.setparams((channels, 2, RATE, 0, "NONE", ""))
        output.writeframes(pcm.tobytes())


def caf(path, layout):
    raw = path.read_bytes()
    assert raw[:4] == b"caff"
    pos, fields = 8, {}
    while pos < len(raw):
        key, length = struct.unpack_from(">4sQ", raw, pos)
        pos += 12
        fields[key] = raw[pos:pos + length]
        pos += length
    assert pos == len(raw) and struct.unpack_from(">I", fields[b"chan"])[0] == layout
    return fields


def audio_blocks(path, layout):
    """Unpack only our afconvert test profile, not CarPlay network framing."""
    fields = caf(path, layout)
    rate, codec, _, size, samples, ch, _ = struct.unpack(">d4s5I", fields[b"desc"])
    assert (rate, codec, size, samples, ch) == (RATE, b"apac", 0, 1024, layout & 0xffff)
    count, valid, lead, tail = struct.unpack_from(">QQII", fields[b"pakt"])
    assert count * samples == lead + valid + tail
    config = fields[b"kuki"]
    assert config[4:8] == b"dapa" and config[12:14] == b"\x08\x00"
    out = bytearray(struct.pack("<III", layout, count, len(config) - 14) + config[14:])
    lengths = iter(fields[b"pakt"][24:])
    audio, pos, prev = fields[b"data"][4:], 0, b""
    for i in range(count):
        length = 0
        while True:
            b = next(lengths)
            length = length * 128 + (b & 127)
            if b < 128:
                break
        packet = audio[pos:pos + length]
        pos += length
        body = packet
        # Sync packets in these generated files repeat the preceding packet.
        # Require an exact match before converting to a regular channel frame.
        if packet[0] >> 6 == 2:
            if i == 0:
                assert packet == b"\x80\x00\x00"
                payload = packet[1:]
            else:
                prefix = struct.pack(">BH", 0x88, len(prev) * 8) + prev
                assert packet.startswith(prefix)
                payload = packet[len(prefix):]
            bits = 1 << (8 * len(payload) + 6)  # regular frame prefix 01
            body = (bits | int.from_bytes(payload, "big") << 6).to_bytes(len(payload) + 1, "big")
        assert body[0] >> 6 == 1
        out.extend(struct.pack("<I", len(body)) + body)
        prev = packet
    assert pos == len(audio)
    return out, count, lead, valid


def write_fixture(dest):
    """Build a channel-only test cookie and 5.1 samples for the post-pairing loopback."""
    with tempfile.TemporaryDirectory(prefix="cb-fixture-") as work:
        wav, encoded = (Path(work) / name for name in ("tones.wav", "tones.caf"))
        tag, layout = LAYOUTS["5.1"]
        tones(wav, [1, 2, 0, 5, 3, 4])
        run("afconvert", "-f", "caff", "-d", "apac@48000", "-l", tag, "-l", tag,
            "-u", "csrc", "36", "-u", "cdrc", "0", "-u", "aspf", "75", wav, encoded)
        data, count, lead, frames = audio_blocks(encoded, layout)
    assert (count, lead, frames) == (226, 2048, SLOT * 7)
    length = struct.unpack_from("<I", data, 8)[0]
    cfg = data[12:12 + length]
    # This specific afconvert profile starts optional scene metadata at bit 96.
    # Keep its channel core, signal no ancillary data / extension and byte pad.
    # The application never modifies a phone's configuration.
    assert length == 39 and cfg[:13].hex() == "7c41800c042000404b007c0080"
    channel = cfg[:12] + bytes(1)
    cookie = struct.pack(">I4sIH", 14 + len(channel), b"dapa", 0, 0x800) + channel
    contents = bytearray(struct.pack(">HH", count, len(cookie)) + cookie)
    pos = 12 + length
    for _ in range(count):
        n = struct.unpack_from("<I", data, pos)[0]
        pos += 4
        contents.extend(struct.pack(">H", n) + data[pos:pos+n])
        pos += n
    assert pos == len(data)
    dest.parent.mkdir(parents=True, exist_ok=True)
    dest.write_bytes(contents)
    print("Generated", dest, len(contents), "bytes")


def decode_transport(path, channels):
    """Decode the simulator's synthetic AAC capture in its declared channel layout."""
    info = json.loads(run("ffprobe", "-v", "error", "-select_streams", "a:0", "-show_entries",
                          "stream=codec_name,sample_rate,channels,channel_layout", "-of", "json", path))["streams"][0]
    layout = "5.1" if channels == 6 else "stereo"
    assert info == dict(codec_name="aac", sample_rate="48000", channels=channels, channel_layout=layout), info
    pcm = array.array("h", run("ffmpeg", "-v", "error", "-xerror", "-i", path, "-map", "0:a:0",
                               "-f", "s16le", "pipe:1"))
    if sys.byteorder != "little":
        pcm.byteswap()
    print(path.name, layout, "48 kHz AAC-LC")
    return pcm


def report_timing(path):
    """Compare synthetic CarBridge TS audio against the PCR preceding each PES in wire order."""
    info = json.loads(run("ffprobe", "-v", "error", "-select_streams", "a:0", "-show_entries",
                          "stream=time_base:packet=pos,pts,size", "-of", "json", path))
    assert info["streams"][0]["time_base"] == "1/90000"
    # Our muxer puts one complete audio access unit in each PES and uses a single PCR.
    audio = {int(p["pos"]): p for p in info["packets"]}
    assert len(audio) == len(info["packets"]) > 0
    pcr = None
    delta = []
    with path.open("rb") as source:
        for index, ts in enumerate(iter(lambda: source.read(188), b"")):
            assert len(ts) == 188 and ts[0] == 0x47
            if ts[3] & 0x20 and ts[4] >= 7 and ts[5] & 0x10:
                pcr = int.from_bytes(ts[6:11], "big") >> 7
            frame = audio.pop(index * 188, None)
            if frame is not None and pcr is not None:
                ticks = (frame["pts"] - pcr + 2**32) % 2**33 - 2**32
                delta.append(ticks / 90)
    assert not audio and delta, "Audio positions or PCR missing from TS"
    largest = max(int(p["size"]) for p in info["packets"])
    print(f"{path.name}  audio PTS < latest PCR  {sum(d < 0 for d in delta)}/{len(delta)}"
          f"  min/median/last {min(delta):.1f}/{statistics.median(delta):.1f}/{delta[-1]:.1f} ms"
          f"  max frame {largest} B")


def check_unmute(path):
    """The first two tones are muted. The last three must survive in the same 5.1 stream."""
    pcm = decode_transport(path, 6)
    assert len(pcm) >= RATE * 6 * 5
    assert max(map(abs, pcm[:RATE * 6 * 2])) < 8, "Muted PCM reached the output"
    onset = next(i // 6 for i, sample in enumerate(pcm) if abs(sample) > 200)
    assert RATE * 2 < onset < RATE * 4, onset
    print(f"  First 2 seconds quiet, signal at {onset / RATE:.3f} s")
    previous = None
    for channel, label in ((3, "LFE"), (4, "Ls"), (5, "Rs")):
        # Codec startup varies. A valid LFE tone can begin before the 3 s mark.
        tail = pcm[onset * 6 + channel::6]
        active = [i for i, sample in enumerate(tail) if abs(sample) > 500]
        assert len(active) > RATE // 5, (label, len(active))
        if previous is not None:
            assert abs(active[0] - previous - SLOT) < 1024, (label, "incorrect tone spacing")
        previous = active[0]
        print(f"  {label} active samples after unmute: {len(active)}")


def check_transport(path, channels):
    """Validate the test receiver's actual TS, including AAC, after a full Android loopback."""
    pcm = decode_transport(path, channels)
    # The dashboard may transmit standby silence before the stereo AAC intro.
    # Locate the isolated left tone after the APAC track's silent lead-in.
    last_signal = -1
    for onset in range(min(len(pcm) // channels - 4096, 3 * RATE)):
        if abs(pcm[onset*channels]) <= 200:
            continue
        if (onset >= SLOT and onset - last_signal > RATE // 4 and
                max(map(abs, pcm[onset*channels+1:(onset+4096)*channels:channels])) < 8):
            break
        last_signal = onset
    else:
        raise AssertionError("Missing isolated left tone after the APAC lead-in")
    downmix = [(0,), (1,), (0, 1), (), (0,), (1,)]
    for i, label in enumerate(("L", "R", "C", "LFE", "Ls", "Rs")):
        start = onset + i * SLOT + 3000
        block = pcm[start*channels:(start+9600)*channels]
        assert len(block) == channels * 9600
        levels = [math.sqrt(sum(x*x for x in block[c::channels]) / 9600) for c in range(channels)]
        active = (i,) if channels == 6 else downmix[i]
        for c, rms in enumerate(levels):
            if c in active:
                assert rms > (1000 if channels == 6 else 250), (label, levels)
                hz = 65 if i == 3 else 300 + i * 72
                signal = block[c::channels]
                crossings = sum(a < 0 <= b for a, b in zip(signal, signal[1:]))
                assert abs(crossings * 5 - hz) < 12, (label, hz, crossings)
            else:
                assert rms < 8, (label, levels)
        print(" ", label, [round(x, 1) for x in levels])


def verify(label, tmp, adb, program):
    tag, layout = LAYOUTS[label]
    n = layout & 0xffff
    # Play L R C LFE Ls Rs first. 5.1 D stores C L R Ls Rs LFE.
    order = [1, 2, 0, 5, 3, 4] if label == "5.1" else list(range(n))
    wav, encoded, reference = (tmp / (label + s) for s in (".wav", ".caf", "-ref.caf"))
    tones(wav, order)
    run("afconvert", "-f", "caff", "-d", "apac@48000", "-l", tag, "-l", tag,
        "-u", "csrc", "36", "-u", "cdrc", "0", "-u", "aspf", "75", wav, encoded)
    run("afconvert", "-f", "caff", "-d", "LEI16@48000", encoded, reference)
    apple = array.array("h", caf(reference, layout)[b"data"][4:])
    blocks, count, lead, frames = audio_blocks(encoded, layout)
    android = array.array("f", run(*adb, "shell", "-T", program, data=blocks))
    assert len(android) == count * 1024 * n
    actual = array.array("h", (round(x * 32768) for x in android[lead*n:(lead+frames)*n]))
    assert len(actual) == len(apple) == (n + 1) * SLOT * n
    delta = max(abs(x - y) for x, y in zip(apple, actual))
    assert delta <= 1, (label, delta)
    for i, ch in enumerate(order):
        slot = actual[n*SLOT*(i+1):n*SLOT*(i+2)]
        energy = [sum(x*x for x in slot[j::n]) for j in range(n)]
        assert energy[ch] > SLOT * 100000 and sum(energy) - energy[ch] < energy[ch] * 1e-4, (label, i, energy)
    changes = sum(x != y for x, y in zip(apple, actual))
    print(f"{label}: {count} packets, {changes}/{len(apple)} samples differ, max {delta} LSB, order {order}")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--decoder", type=Path, default=ROOT / "carplay-rx/src/main/cpp/apac_decoder")
    parser.add_argument("--ndk", type=Path, help="Android NDK directory on macOS")
    parser.add_argument("--serial", default="", help="dedicated Android emulator serial")
    parser.add_argument("--fixture", action="store_true", help="regenerate the Android test fixture only")
    parser.add_argument("--unmute", type=Path, help="check the synthetic muted-start 5.1 capture")
    parser.add_argument("--transport", type=Path, nargs=2, metavar=("SURROUND_TS", "STEREO_TS"),
                        help="check the synthetic MediaLoopbackTest captures with FFmpeg")
    parser.add_argument("--timing", type=Path, nargs="+", metavar="TS",
                        help="report audio PTS relative to the last PCR in synthetic CarBridge captures")
    args = parser.parse_args()
    if (args.transport or args.unmute or args.timing) and __debug__:
        if args.transport:
            for source, n in zip(args.transport, (6, 2)):
                check_transport(source, n)
        if args.unmute:
            check_unmute(args.unmute)
        for source in args.timing or ():
            report_timing(source)
        sys.exit(0)
    if args.fixture and __debug__ and sys.byteorder == "little":
        write_fixture(ROOT / "carplay-rx/src/debug/assets/apac51.tones")
        sys.exit(0)
    if not args.ndk:
        parser.error("Specify --ndk and --serial for the decoder comparison.")
    if not __debug__ or sys.byteorder != "little" or not re.fullmatch(r"emulator-\d+", args.serial):
        parser.error("Use normal Python on a little-endian Mac with a dedicated emulator.")
    adb = ["adb", "-s", args.serial]
    assert run(*adb, "shell", "getprop", "ro.product.cpu.abi").strip() == b"arm64-v8a"
    compiler = args.ndk / "toolchains/llvm/prebuilt/darwin-x86_64/bin/aarch64-linux-android29-clang++"
    with tempfile.TemporaryDirectory(prefix="cb-apac-") as work:
        tmp = Path(work)
        exe = tmp / "apac-check"
        run(compiler, "-std=c++11", "-O2", "-fno-exceptions", "-fno-rtti", "-static-libstdc++",
            "-I", args.decoder / "include", ROOT / "tools/simulator/ApacChannels.cpp",
            *sorted((args.decoder / "src").glob("*.cpp")), "-o", exe)
        remote = run(*adb, "shell", "mktemp", "/data/local/tmp/cb-apac.XXXXXX").decode().strip()
        assert re.fullmatch(r"/data/local/tmp/cb-apac\.[a-zA-Z0-9]+", remote)
        try:
            run(*adb, "push", exe, remote)
            run(*adb, "shell", "chmod", "700", remote)
            for label in LAYOUTS:
                verify(label, tmp, adb, remote)
        finally:
            run(*adb, "shell", "rm", "-f", remote)
