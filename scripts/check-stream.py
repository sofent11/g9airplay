#!/usr/bin/env python3
"""Verify a MediaLoopbackTest recording independently of the phone's counters."""
import array
import json
import math
import statistics
import subprocess
import sys


def decode(path, *options):
    return subprocess.check_output(["ffmpeg", "-nostdin", "-v", "error", "-xerror", "-i", path, *options, "-"])


def check_timestamps(path, size=(1920, 1080)):
    times = {}
    info = json.loads(subprocess.check_output([
        "ffprobe", "-v", "error", "-show_packets", "-show_streams", "-of", "json",
        "-show_entries", "packet=stream_index,pts_time,flags:stream=codec_name,index,width,height,sample_rate,channels", path
    ]))
    streams = {v["codec_name"]: v for v in info["streams"]}
    video, audio = streams["h264"], streams["aac"]
    assert (video["width"], video["height"]) == size
    assert (audio["sample_rate"], audio["channels"]) == ("48000", 2)
    for stream in (video, audio):
        packets = [p for p in info["packets"] if p["stream_index"] == stream["index"]]
        pts = [float(p["pts_time"]) for p in packets]
        times[stream["codec_name"]] = pts
        assert all("C" not in packet["flags"] for packet in packets), "corrupt MPEG-TS packet"
        deltas = [b - a for a, b in zip(pts, pts[1:])]
        assert min(deltas) > 0, "non-monotonic time"
        print(stream["codec_name"], len(pts), "packets, median interval", round(statistics.median(deltas)*1000, 2), "ms")

    return times["h264"], times["aac"]


def thumbnails(path):
    frames = decode(path, "-an", "-vf", "scale=160:90", "-fps_mode", "passthrough", "-enc_time_base", "demux", "-pix_fmt", "rgb24", "-f", "rawvideo")
    stride = 160 * 90 * 3
    assert len(frames) % stride == 0
    for start in range(0, len(frames), stride):
        yield frames[start:start+stride]


def grid_cells(frame):
    # Sample the background of each tile, away from its digit. Check the decoded
    # colors, not just input callbacks, so a frozen render will fail this test.
    cells = ""
    for i in range(9):
        offset = ((25 + 24 * (i // 3)) * 160 + 14 + 50 * (i % 3)) * 3
        r, g, b = frame[offset:offset+3]
        if r < 100 and g > 155 and b > 115:
            cells += str(i+1)
    return cells


def grid_frames(path):
    for frame in thumbnails(path):
        yield grid_cells(frame)


def stereo_samples(path):
    samples = array.array("h", decode(path, "-vn", "-f", "s16le"))
    if sys.byteorder != "little":
        samples.byteswap()
    return samples[::2], samples[1::2]


def audio_samples(path):
    l, r = stereo_samples(path)
    assert max(abs(a-b) for a, b in zip(l, r)) < 128, "unexpected channel difference"
    return l


def check_pulse(samples, label):
    windows = [samples[i:i+2400] for i in range(0, len(samples)-2399, 480)]
    block = max(windows, key=lambda w: sum(x*x for x in w))
    rms = math.sqrt(sum(x*x for x in block)/len(block))
    crossings = [i for i, (a, b) in enumerate(zip(block, block[1:])) if a < 0 <= b]
    assert len(crossings) > 2
    hz = round(48000 * (len(crossings)-1) / (crossings[-1] - crossings[0]), 1)
    print("Pulse", label, hz, "Hz, RMS", round(rms))
    assert 658 <= hz <= 662 and 900 < rms < 1800


def check_capture(path):
    check_timestamps(path)
    observed = []
    for cells in grid_frames(path):
        if not observed or observed[-1] != cells:
            observed.append(cells)
    print("Grid:", observed)
    assert observed[0] == "" and observed[-1] == "123456789"
    assert all("123456789".startswith(s) for s in observed)
    assert len(observed) >= 5, "missing intermediate touch feedback"
    l = audio_samples(path)
    check_pulse(l[:14400], "startup")
    for t in (2, 4):
        check_pulse(l[t*48000-12000:t*48000+14400], f"{t}s")
    assert len(l) > 6 * 48000 and max(map(abs, l[-96000:])) < 32, "mute failed"


if __name__ == "__main__":
    for file in sys.argv[1:]:
        print(file)
        check_capture(file)
