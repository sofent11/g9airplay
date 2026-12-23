#!/usr/bin/env python3
"""Verify the car-side TS captures from the dashboard's two silent standby tests."""
from pathlib import Path
from runpy import run_path
import sys

media = run_path(str(Path(__file__).with_name("check-stream.py")))


def check(path, height):
    video, audio = media["check_timestamps"](path, (height * 16 // 9, height))
    frames = list(media["thumbnails"](path))
    assert len(frames) == len(video) >= 30 and video[-1] - video[0] > 2.5
    assert len(set(frames)) == 1 and max(frames[0]) > 170, "expected a static, visible waiting screen"
    left, right = media["stereo_samples"](path)
    assert len(left) == len(right) == len(audio) * 1024 and len(left) > 2 * 48000
    assert not any(left) and not any(right), "unexpected audio while waiting for iPhone"
    print(f"{height}p standby: {len(frames)} identical frames, {len(left)} silent samples per channel")


if __name__ == "__main__":
    if len(sys.argv) != 2:
        raise SystemExit("usage: check-standby.py <directory containing standby-720.ts and standby-1080.ts>")
    for size in (720, 1080):
        check(Path(sys.argv[1]) / f"standby-{size}.ts", size)
