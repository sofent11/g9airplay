#!/usr/bin/env python3
"""Decode M5 FieldTest captures, including the post-session USB media fixture."""
from bisect import bisect_left, bisect_right
import math
from pathlib import Path
from runpy import run_path
import sys

avc = run_path(str(Path(__file__).with_name("check-receiver.py")))
media = run_path(str(Path(__file__).with_name("check-stream.py")))
RATE = 48000


def level(samples, frequency):
    """Goertzel estimate of one tone's peak amplitude."""
    k = 2 * math.cos(2 * math.pi * frequency / RATE)
    a = b = 0.
    for sample in samples:
        a, b = sample + k * a - b, a
    return 2 * math.sqrt(a*a + b*b - k*a*b) / len(samples)


def check_tones(left, right, audio, origin, first, last):
    """Check the steady tones of the shared 8 s calibration pattern, including partial laps."""
    # One track can disappear while the other keeps the AAC clock continuous.
    # Sweep 10 ms windows, leaving the ramps and the cut at either end out.
    width = RATE // 100
    for lap in range(math.floor(first / 8), math.floor(last / 8) + 1):
        for channels, lo, hi, hz in (((left,), 18, 77, 440), ((right,), 118, 177, 550),
                                      ((left, right), 209, 275, 330), ((left, right), 308, 357, 880),
                                      ((left, right), 384, 440, 1100), ((left, right), 495, 550, 330)):
            for step in range(lo, hi):
                t = 8 * lap + step / 100
                if not first + .20 <= t <= last - .25:
                    continue
                target = origin + t
                packet = bisect_right(audio, target) - 1
                assert packet >= 0, f'missing audio at {t:.2f}s'
                offset = round((target - audio[packet]) * RATE)
                assert offset <= 1024, f'AAC gap at {t:.2f}s'
                pos = packet * 1024 + offset
                for channel in channels:
                    window = channel[pos:pos + width]
                    assert len(window) == width and level(window, hz) > 1200, f'{hz} Hz dropout at {t:.2f}s'


def is_flash(frame, offset=(6 * 160 + 55) * 3):
    r, g, b = frame[offset:offset+3]
    return r > 210 and g > 160 and b < 140


def check_beep(samples, video_start, flash, audio, verbose=True):
    start, end = [bisect_left(audio, t) * 1024 for t in (flash - .25, flash + .25)]
    pos = next((i for i in range(start, end) if abs(samples[i]) > 400), None)
    assert pos is not None, "missing beep at flash"
    onset = audio[pos//1024] + (pos % 1024)/RATE
    delta = (onset-flash) * 1000
    if verbose:
        print(f"Beep minus flash at {flash-video_start:.3f} s: {delta:+.1f} ms")
    assert abs(delta) <= 40, f"beep and flash misaligned by {delta:+.1f} ms in TS"
    assert level(samples[pos:pos+RATE//10], 660) > 1500
    return delta


def check_mix(left, right, audio, origin, lap=None):
    def window(channel, t):
        pos = bisect_left(audio, origin + t) * 1024
        return channel[pos:pos+RATE//5]

    for ch, other, t, hz in ((left, right, .35, 440), (right, left, 1.35, 550)):
        assert 1650 < level(window(ch, t), hz) < 2450, f"missing {hz} Hz"
        assert max(map(abs, window(other, t))) < 64, "leakage to opposite channel"
    for side, ch in (("L", left), ("R", right)):
        before, first, second, after = [level(window(ch, t), 330) for t in (2.3, 3.2, 4, 5.05)]
        if lap is not None:
            print(f"Lap {lap+1} {side} 330 Hz", *[round(x) for x in (before, first, second, after)])
        assert 1650 < before < 2450 and .90 < after/before < 1.10
        assert all(.19 < x/before < .31 for x in (first, second)), "ducking did not reach 1/4"
        for t, hz in ((3.2, 880), (4, 1100)):
            assert 1650 < level(window(ch, t), hz) < 2450, f"prompt {hz} Hz missing"


def check_audio(path):
    video, audio = media["check_timestamps"](path)
    left, right = media["stereo_samples"](path)
    assert len(left) == len(right) == len(audio) * 1024
    assert all(abs(b-a - 1024/RATE) < .000025 for a, b in zip(audio, audio[1:])), "AAC clock discontinuity"
    flashes = []
    lit = False
    count = 0
    grids = []
    for frame in media["thumbnails"](path):
        grids.append(media["grid_cells"](frame))
        current = is_flash(frame)
        if current and not lit:
            flashes.append(video[count])
        count += 1
        lit = current
    assert len(video) == count and len(flashes) == 6, flashes
    assert grids[0] == "" and all(c == "5" for c in grids[60:]), "calibration lost the center tap"
    print("Calibration tap 5 visible through all three laps")
    assert all(abs(t - video[0] - s) < .15 for t, s in zip(flashes, (6, 7, 14, 15, 22, 23)))

    def index(pts):
        return bisect_left(audio, pts) * 1024

    start, end = index(video[0]+8.05), index(video[0]+15.65)
    assert end-start > 7.3 * RATE and all(max(map(abs, ch[start:end])) < 32 for ch in (left, right))
    print("Second lap muted on both channels")
    for lap in (0, 2):
        check_tones(left, right, audio, video[0] + 8 * lap, 0, 8)

        check_mix(left, right, audio, video[0] + 8 * lap, lap)
        for flash in flashes[lap*2:lap*2+2]:
            check_beep(left, video[0], flash, audio)


def check_phone(path):
    video, audio = media["check_timestamps"](path)
    original = avc["read_video"](avc["FIXTURE"], avcc=True)
    pictures = avc["read_video"](path)
    assert len(pictures) == len(video)
    start = next(i for i in range(len(pictures)) if pictures[i:i+5] == original[:5])
    assert start > 0 and pictures[start:start+43] == original[:43], "modified direct video"
    frames = list(media["grid_frames"](path))
    assert len(frames) == len(video) and "4" in frames[:start] and frames[-1] == "7"
    assert len(media["audio_samples"](path)) == len(audio)*1024
    print("USB fixture: first 43 AVC units match, taps before and after fallback visible")


def check_grid(path, expected):
    video, audio = media["check_timestamps"](path)
    frames = list(media["grid_frames"](path))
    assert len(frames) == len(video) and frames[-1] == expected, "touch feedback missing after recovery"
    assert len(media["audio_samples"](path)) == len(audio)*1024
    if expected == "59":
        assert "5" in frames, "no touch feedback during VPN"
    print("Grid recovered, final feedback", expected)


if __name__ == "__main__":
    if len(sys.argv) < 2:
        raise SystemExit("usage: check-m5.py g9-m5.ts [g9-phone.ts g9-recover.ts g9-vpn.ts ...]")
    for name in sys.argv[1:]:
        print(name)
        if name.endswith("-phone.ts"):
            check_phone(name)
        elif name.endswith("-recover.ts"):
            check_grid(name, "6")
        elif name.endswith("-vpn.ts"):
            check_grid(name, "59")
        else:
            check_audio(name)
