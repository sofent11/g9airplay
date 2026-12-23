#!/usr/bin/env python3
"""Verify the continuous recording from FieldTest using FFmpeg, independently of the app."""
import bisect
from pathlib import Path
from runpy import run_path
import sys

avc = run_path(str(Path(__file__).with_name("check-receiver.py")))
media = run_path(str(Path(__file__).with_name("check-stream.py")))


def check_fallback(path):
    print(path)
    pts, audio = media["check_timestamps"](path, (1280, 720))
    grids = list(media["grid_frames"](path))
    assert len(pts) == len(grids) and grids[0] == ""
    assert "2" in grids and grids[-1] == "24", "720p grid stopped updating"
    assert len(media["audio_samples"](path)) == 1024 * len(audio)
    print("720p fallback showed taps 2 and 4")


def check_switch(path):
    print(path)
    pts, audio = media["check_timestamps"](path)
    frames = list(media["grid_frames"](path))
    assert len(pts) == len(frames) and frames[-1] == "8", "missing final live tap"
    assert len(media["audio_samples"](path)) == 1024 * len(audio)
    print("Rapid switching decoded all pictures and the final tap on 8")


def check(path):
    print(path)
    video_time, audio_time = media["check_timestamps"](path)
    original = avc["read_video"](avc["FIXTURE"], avcc=True)
    video = avc["read_video"](path)
    lap = len(original)
    assert lap == 215 and len(video) == len(video_time)
    for i in range(2):
        current = video[i*lap:(i+1)*lap]
        assert current == original, f"changed AVC payload or keyframe flags, lap {i+1}"
        avc["summarize"](f"lap {i+1}", current)
    # Find the natural third loop, hot switch back, and final restart from the encoded pictures.
    starts = [i for i in range(len(video)) if video[i:i+5] == original[:5]]
    assert starts[:3] == [0, lap, 2*lap] and len(starts) == 5, starts
    live = next(i for i in range(starts[2], starts[3]) if video[i] != original[i-starts[2]])
    assert video[live][0], "switch to the live grid did not start at an IDR"
    assert video[starts[4]:] == original[:len(video)-starts[4]], "failed to resume direct playback"
    print("Replay starts", starts, "live grid starts", live)
    grids = list(media["grid_frames"](path))
    assert len(grids) == len(video), "decoder did not output every picture"
    assert grids[0] == grids[lap] == grids[live] == ""
    assert grids[lap-1] == grids[2*lap-1] == "123456789"
    assert "123456789" in grids[live:starts[3]], "live taps never filled the grid"
    assert "7" in grids[starts[3]:starts[4]], "missing touch feedback after PAUSE/PLAY"
    pcm = media["audio_samples"](path)
    assert len(pcm) == 1024 * len(audio_time)
    # Use actual AAC packet PTS. Raw decoded PCM alone omits the intentional recording pause.
    def segment(start, end):
        lo, hi = [bisect.bisect_left(audio_time, t) * 1024 for t in (start, end)]
        return pcm[lo:hi]
    for second in (2, 4):
        t = video_time[0] + second
        media["check_pulse"](segment(t-.20, t+.36), f"replay {second}s")
    muted = segment(video_time[lap], video_time[2*lap])
    assert len(muted) > 6 * 48000 and max(map(abs, muted)) < 32, "second lap is not muted"
    media["check_pulse"](segment(video_time[live]+1.75, video_time[live]+2.4), "live grid")
    media["check_pulse"](segment(video_time[starts[4]], video_time[-1]), "after switching to replay")
    print("Muted replay verified,", len(grids), "pictures decoded, live and replay sound restored")


if __name__ == "__main__":
    if len(sys.argv) < 2:
        raise SystemExit("usage: check-m4.py g9-m4.ts [g9-720.ts g9-switch.ts ...]")
    for name in sys.argv[1:]:
        if name.endswith("-720.ts"):
            check_fallback(name)
        elif name.endswith("-switch.ts"):
            check_switch(name)
        else:
            check(name)
