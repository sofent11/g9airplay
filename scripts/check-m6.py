#!/usr/bin/env python3
"""Decode post-reconnect captures. Check valid A/V, fresh AVC IDR and taps on rendered frames."""
from pathlib import Path
from runpy import run_path
import sys

m5 = run_path(str(Path(__file__).with_name("check-m5.py")))
avc, media = m5["avc"], m5["media"]


def calibration(path):
    video, audio = media["check_timestamps"](path)
    cells = list(media["grid_frames"](path))
    assert len(cells) == len(video) and cells[0] == "" and cells[-1] == "8", "lost or stale grid touch"
    left, right = media["stereo_samples"](path)
    assert len(left) == len(right) == len(audio) * 1024
    m5["check_tones"](left, right, audio, video[0], 0, video[-1] - video[0])
    m5["check_mix"](left, right, audio, video[0])
    print("After reconnect: fresh grid, tap 8, stereo, prompts and ducking restored")


def phone(before, after):
    original = avc["read_video"](avc["FIXTURE"], avcc=True)
    first = avc["read_video"](before)
    start = first.index(original[0])
    assert first[start:] == original[:len(first)-start] and len(first)-start >= 22
    video, audio = media["check_timestamps"](after)
    second = avc["read_video"](after)
    assert len(second) == len(video) and second[0][0], "resume must begin with a keyframe"
    key = original.index(second[0])
    assert key >= len(first) - start, "replayed old keyframe"
    assert second[:36] == original[key:key+36], "changed H.264 payload after reconnection"
    frames = list(media["grid_frames"](after))
    assert len(frames) == len(video) and frames[-1] == "7", "lost grid after phone disconnected"
    assert len(media["audio_samples"](after)) == len(audio) * 1024
    print(f"Phone media fixture: resumed at IDR {key}, 36 exact access units, grid tap 7 after unplug")


def early_reset(path):
    video, audio = media["check_timestamps"](path)
    source = avc["read_video"](avc["FIXTURE"], avcc=True)
    frames = avc["read_video"](path)
    assert len(frames) == len(video) >= 35 and frames == source[:len(frames)]
    assert sum(1 for _ in media["thumbnails"](path)) == len(video)
    samples = media["audio_samples"](path)
    assert len(samples) == len(audio) * 1024
    media["check_pulse"](samples[:14400], "startup after UIBC reset")
    report = Path(path).with_suffix(".txt").read_text()
    for text in ("UIBC 4321", "恢复投送 1 次", "HID 会话发送 2 次 · 失败 0 次"):
        assert text in report, f"Missing confirmation: {text}"
    print(f"UIBC reset before first phone frame: {len(frames)} exact H.264 units and restored touch")


if __name__ == "__main__":
    if len(sys.argv) < 4 or not __debug__:
        raise SystemExit("usage: check-m6.py g9-after.ts g9-usb-before.ts g9-usb-after.ts [early-reset.ts ...]")
    calibration(sys.argv[1])
    phone(*sys.argv[2:4])
    for capture in sys.argv[4:]:
        early_reset(capture)
