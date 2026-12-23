#!/usr/bin/env python3
"""Generate the original speaker cues or independently decode and check every output channel."""
import argparse
import array
import json
import math
from pathlib import Path
import subprocess
import sys
import tempfile
import wave

ROOT = Path(__file__).resolve().parents[1]
ASSETS = ROOT / "demo-source/src/main/assets/speakers"
RATE = 48000
SLOT = 98304  # 96 AAC frames or 64 AC-3 frames, including a pause between channels
PROFILES = {  # layout, output channel index for each slot, bitrate, LFE slot
    "AAC_20.aac": ("stereo", [0, 1], 192, None),
    "AAC_51.aac": ("5.1", [0, 1, 2, 3, 4, 5], 384, 3),
    "AAC_71.aac": ("7.1(wide)", [0, 1, 2, 3, 6, 7, 4, 5], 320, 3),
    "AAC_40.aac": ("4.0", [0, 1, 2, 3], 320, None),
    "AC3_51.ac3": ("5.1(side)", [0, 1, 2, 3, 4, 5], 448, 3),
    "AC3_40.ac3": ("quad(side)", [0, 1, 2, 3], 448, None),
}


def tool(*args, data=None):
    return subprocess.run(args, input=data, stdout=subprocess.PIPE, check=True).stdout


def generate(name, layout, order, bitrate, lfe):
    channels = len(order)
    if channels == 8:
        # Apple's MPEG_7_1_B input order is C Lc Rc L R Ls Rs LFE. Android renders
        # configuration 7 as FL FR C LFE BL BR SL SR. Check the decoded TS on device.
        order = [3, 4, 0, 7, 1, 2, 5, 6]
    signal = array.array("h", [0]) * (SLOT * (channels + 1) * channels)
    for slot, channel in enumerate(order):
        for n, pitch in enumerate((493.88, 622.25, 739.99)):
            start = SLOT // 2 + SLOT * slot + round((.30 + .47 * n) * RATE)
            frequency = (55, 65, 73)[n] if slot == lfe else pitch
            duration = round(.34 * RATE)
            for i in range(duration):
                window = min(1, i / 1800, (duration - i) / 1800)
                signal[(start + i) * channels + channel] = round(
                    1840 * window * math.sin(2 * math.pi * frequency * i / RATE))
    if sys.byteorder != "little":
        signal.byteswap()
    if channels == 8:
        # Encode a real AAC-LC configuration 7. A PCE (configuration 0) cannot be
        # opened by the Android TS extractor on the target test images.
        with tempfile.TemporaryDirectory() as tmp:
            source = str(Path(tmp) / "sweep.wav")
            with wave.open(source, "wb") as wav:
                wav.setparams((channels, 2, RATE, 0, "NONE", ""))
                wav.writeframes(signal.tobytes())
            target = Path(tmp) / name
            tool("afconvert", "-f", "adts", "-d", f"aac@{RATE}", "-b", str(bitrate * 1000),
                 "-l", "MPEG_7_1_B", "-l", "MPEG_7_1_B", source, str(target))
            (ASSETS / name).write_bytes(target.read_bytes())
        return
    ac3 = name.endswith(".ac3")
    tool("ffmpeg", "-nostdin", "-loglevel", "error", "-y", "-f", "s16le", "-ar", str(RATE),
         "-channel_layout", layout, "-i", "pipe:0", "-c:a", "ac3" if ac3 else "aac",
         "-b:a", str(bitrate) + "k", "-f", "ac3" if ac3 else "adts", str(ASSETS / name),
         data=signal.tobytes())


def verify_transport(path, name, variant):
    """Inspect the actual AAC PES packets, including idle frames, for a one-round capture."""
    marker, optional = {"A": (0xf1, 5), "B": (0xf1, 7), "C": (0xf9, 5), "D": (0xf9, 7)}[variant]
    channels = len(PROFILES[name][1])
    frames = []
    source = (ASSETS / name).read_bytes()
    offset = 0
    while offset < len(source):
        h = source[offset:offset + 7]
        assert h[0] == 255 and h[1] in (0xf1, 0xf9) and h[2] >> 2 == 19
        assert ((h[2] & 1) << 2 | h[3] >> 6) == (7 if channels == 8 else channels)
        size = (h[3] & 3) << 11 | h[4] << 3 | h[5] >> 5
        assert 7 <= size <= 2020 and offset + size <= len(source)
        frames.append(bytes([255, marker]) + source[offset + 2:offset + size])
        offset += size
    packets = []
    with path.open("rb") as stream:
        for ts in iter(lambda: stream.read(188), b""):
            assert len(ts) == 188 and ts[0] == 0x47
            if (ts[1] & 31) << 8 | ts[2] != 257:
                continue
            if ts[1] & 64:
                packets.append(bytearray())
            packets[-1].extend(ts[5 + ts[4] if ts[3] & 32 else 4:])
    audio = []
    for pes in packets:
        assert pes[:4] == b"\0\0\1\xc0" and int.from_bytes(pes[4:6], "big") == len(pes) - 6
        assert pes[8] == optional and pes[14:9 + optional] == b"\xff" * (optional - 5), path
        audio.append(bytes(pes[9 + optional:]))
    # Exactly one intact run of the packaged access units, with only the first (silent)
    # frame repeated outside it. The marker is the only allowed change inside ADTS.
    length = (SLOT // 2 + SLOT * channels) // 1024
    # Some encoders emit multiple identical silent frames at the beginning of the file.
    first_change = next(i for i, f in enumerate(frames) if f != frames[0])
    begin = next(i for i, f in enumerate(audio) if f != frames[0]) - first_change
    assert begin >= 0 and audio[begin:begin + length] == frames[:length], path
    assert all(f == frames[0] for f in audio[begin + length:]), path
    print(f"{path.name} {variant} FF {marker:02X} PES {optional} · {length} matching frames")


def verify_without_method8(streams, query=False):
    """Check the received A packets and the sender's control record for the same trial."""
    for layout, mask in (("20", "01"), ("51", "04")):
        name = f"AAC_{layout}"
        stem = streams / (name + ("_QUERY" if query else "_WFD"))
        verify(stem.with_suffix(".ts"), name + ".aac")
        report = stem.with_suffix(".txt").read_text(encoding="utf-8").split("试听前普通投屏记录")[0]
        # Previous connections can legitimately contain a start, even in this report.
        lines = report.split("同次服务内其他已完成的试听")[0].splitlines()
        for expected in (f"投送源 AAC-LC {layout[0]}.{layout[1]} · A · 不发方法 8",
                         f"M4 选择 AAC 000000{mask} 00 · RTSP 200 · PLAY 已收到",
                         "车机播放器（方法 8）· 对照不发 · 写出 0 次 · 无待发",
                         "已入队 0 次 · 写出顺序 无", "车机声音开关 · 开启"):
            assert expected in lines, (stem, expected)
        assert any(line.startswith("完成 1 轮 · ") for line in lines), stem
        readings = [line for line in lines if line.startswith("读数 ")]
        if query:
            # These readings are supplied by the simulated sink in FieldTest, never inferred from audio.
            expected = "PTS 前进 2048 ms · 缓冲 90 → 40 ms" if layout == "20" else "两次 PTS 相同 · 缓冲 90 → 120 ms"
            assert expected in lines and any(line.startswith("第 1 轮查询") for line in lines), stem
            assert len(readings) == 2, stem
            for index, reading in enumerate(readings, 1):
                assert reading.startswith(f"读数 {index} · 查询后 ") and "RTSP 200" in reading, reading
        else:
            assert not readings and not any(line.startswith("车机播放状态查询") for line in lines), stem
        print(f"{stem.name} · original A, no pending, queued or written method 8")


def verify(path, name, variant="A"):
    layout, order, _, lfe = PROFILES[name]
    ch = len(order)
    if path.suffix == ".ts" and name.endswith(".aac"):
        verify_transport(path, name, variant)
    # FFmpeg's legacy 7.1 compatibility mapping swaps two pairs for configuration 7.
    options = ["-strict", "1"] if ch == 8 else []
    # The MPEG-TS demuxer can advertise a layout before the strict decoder runs.
    # Check the channel layout on decoded frames, just as on Android.
    info = json.loads(tool("ffprobe", "-v", "error", *options, "-select_streams", "a:0",
        "-read_intervals", "%+#8", "-show_entries", "stream=codec_name,sample_rate:frame=channels,channel_layout",
        "-of", "json", str(path)))
    stream = info["streams"][0]
    assert int(stream["sample_rate"]) == RATE and stream["codec_name"] == name.split(".")[-1], stream
    assert info["frames"] and all(f["channels"] == ch and f["channel_layout"] == layout
                                  for f in info["frames"]), info
    pcm = array.array("h")
    pcm.frombytes(tool("ffmpeg", "-v", "error", "-xerror", *options, "-i", str(path), "-map", "0:a:0",
                       "-f", "s16le", "pipe:1"))
    verify_pcm(path, pcm, name)


def verify_pcm(path, pcm, name):
    layout, order, _, lfe = PROFILES[name]
    ch = len(order)
    if sys.byteorder != "little":
        pcm.byteswap()
    start = 0
    if path.suffix in (".ts", ".pcm"):
        # RTP carries silent frames while the user reads the instructions before pressing Play.
        onset = next(i for i, value in enumerate(pcm[::ch]) if abs(value) >= 600)
        start = onset - round(.30 * RATE) - SLOT // 2
        assert start >= 0, (path, start)
    assert len(pcm) // ch - start >= (ch + 1) * SLOT - 2048, (name, len(pcm))
    # The idle pre-roll and end of a single round must stay quiet on every channel.
    first_slot = start + SLOT // 2
    last_slot_end = first_slot + ch * SLOT
    for quiet in (pcm[:first_slot * ch], pcm[last_slot_end * ch:]):
        assert max(map(abs, quiet)) < 16, f"{path.name}: unexpected audio outside the round"
    worst = 0
    for i, intended in enumerate(order):
        first = first_slot + i * SLOT
        samples = pcm[first * ch:(first + SLOT) * ch]
        power = [sum(x * x for x in samples[j::ch]) for j in range(ch)]
        peak = max(map(abs, samples))
        assert 400 < peak < 3600 and power[intended] > SLOT * 80000, (name, i, peak, power)
        leakage = (sum(power) - power[intended]) / power[intended]
        assert leakage < 1.e-4, (name, i, power)
        worst = max(worst, leakage)
        tone = samples[int(.86 * RATE) * ch + intended:int(1.04 * RATE) * ch:ch]
        hz = sum(a < 0 <= b for a, b in zip(tone, tone[1:])) / .18
        assert abs(hz - (65 if i == lfe else 622.25)) < 10, (name, i, hz)
    print(f"{path.name} {layout} {ch} channels in order {order} · worst energy leakage {worst:.2g}")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--generate", action="store_true")
    parser.add_argument("--streams", type=Path, help="Verify captured NAME.ts instead of bundled files")
    parser.add_argument("--compare", action="store_true", help="Also require AAC_51_B.ts, AAC_51_C.ts and AAC_51_D.ts")
    parser.add_argument("--without-method8", action="store_true", help="Also check AAC_20_WFD and AAC_51_WFD TS and reports")
    parser.add_argument("--playback-status", action="store_true", help="Also check AAC_20_QUERY and AAC_51_QUERY captures from the simulated sink")
    args = parser.parse_args()
    if not __debug__:
        parser.error("Verification requires Python assertions. Disable optimization.")
    if (args.compare or args.without_method8 or args.playback_status) and not args.streams:
        parser.error("Comparison checks require --streams")
    if args.generate:
        ASSETS.mkdir(parents=True, exist_ok=True)
        for filename, profile in PROFILES.items():
            generate(filename, *profile)
    for filename in PROFILES:
        selected = args.streams / (Path(filename).stem + ".ts") if args.streams else ASSETS / filename
        verify(selected, filename)
    if args.compare:
        for variant in "BCD":
            verify(args.streams / f"AAC_51_{variant}.ts", "AAC_51.aac", variant)
    if args.without_method8:
        verify_without_method8(args.streams)
    if args.playback_status:
        verify_without_method8(args.streams, query=True)
