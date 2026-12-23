#!/usr/bin/env python3
"""Run one screen-off media soak on a disposable SDK emulator with M6 debug and test APKs installed."""
import argparse
import array
from bisect import bisect_left
import csv
import hashlib
from pathlib import Path
from runpy import run_path
import statistics
import subprocess
import sys
import time


def check_recording(path, source, pictures, m5):
    """Audit all access units and decode one lap of PCM at a time."""
    avc = m5["avc"]
    reference = []
    if source == "replay":
        reference = ["SHA256:" + hashlib.sha256(data).hexdigest()
                     for _, data in avc["read_video"](avc["FIXTURE"], avcc=True)]
    video, audio = [], []
    probe = ["ffprobe", "-v", "error", "-show_entries", "packet=stream_index,pts,data_hash",
             "-show_data_hash", "sha256", "-of", "csv=p=0", str(path)]
    with subprocess.Popen(probe, stdout=subprocess.PIPE, text=True) as proc:
        for row in csv.reader(proc.stdout):
            if not row:
                continue
            stream, ticks, digest = row[:3]
            if stream == "0" and reference:
                assert digest == reference[len(video) % len(reference)], f"changed AVC frame {len(video)}"
            clock = video if stream == "0" else audio
            clock.append(int(ticks) / 90000)
        assert proc.wait() == 0
    assert len(video) == pictures and audio and abs(audio[-1] - video[-1]) < .5, "incomplete full recording"
    for clock in (video, audio):
        assert all(b > a for a, b in zip(clock, clock[1:])), "non-monotonic PTS"
    print(f"Full recording: {len(video)} pictures, {len(audio)} AAC units", flush=True)
    if reference:
        print("Every H.264 access unit matches the M2 recording")
        starts = video[::len(reference)]
    else:
        # Read just the flash indicator from each decoded 1080p picture.
        rgb = m5["media"]["decode"](path, "-an", "-vf", "crop=12:12:660:72,scale=1:1",
                                     "-fps_mode", "passthrough", "-enc_time_base", "demux",
                                     "-pix_fmt", "rgb24", "-f", "rawvideo")
        assert len(rgb) == 3 * pictures, "missing decoded picture"
        flashes = [at for i, at in enumerate(video) if m5["is_flash"](rgb, 3*i)
                   and (not i or not m5["is_flash"](rgb, 3*i - 3))]
        starts = [video[0] + t for t in range(0, int(video[-1] - video[0]) + 1, 8)]

    decode = ["ffmpeg", "-v", "error", "-nostdin", "-xerror", "-i", str(path), "-vn", "-f", "s16le", "-"]
    deltas = []
    pulses = 0
    with subprocess.Popen(decode, stdout=subprocess.PIPE) as proc, \
            path.with_name("g9-soak-audit.csv").open("w", newline="") as report:
        writer = csv.writer(report, lineterminator="\n")
        writer.writerow(["lap", "startSeconds", "aacPackets", "pulses", "beep1Ms", "beep2Ms"])
        first = 0
        for lap, origin in enumerate(starts):
            final = lap + 1 == len(starts)
            last = len(audio) if final else bisect_left(audio, starts[lap + 1])
            pts = audio[first:last]
            first = last
            if not pts and final and video[-1] - origin < .2:
                break
            assert pts and pts[0] - origin < .2, f"missing audio in lap {lap+1}"
            samples = array.array("h", proc.stdout.read(len(pts) * 4096))
            assert len(samples) == len(pts) * 2048
            if sys.byteorder != "little":
                samples.byteswap()
            left, right = samples[::2], samples[1::2]
            duration = (video[-1] if final else starts[lap+1]) - origin
            offsets = []
            count = 0
            if reference:
                for sec in (0, 2, 4):
                    if sec + .2 <= duration:
                        pos = bisect_left(pts, origin + sec + .04) * 1024
                        for ch in (left, right):
                            assert m5["level"](ch[pos:pos+2400], 660) > 1500, f"lap {lap+1} pulse {sec}s"
                        count += 1
            else:
                m5["check_tones"](left, right, pts, origin, 0, duration)
                if duration >= 5.6:
                    m5["check_mix"](left, right, pts, origin)
                for sec in (6, 7):
                    if sec + .25 <= duration:
                        i = bisect_left(flashes, origin + sec - .15)
                        assert i < len(flashes) and abs(flashes[i] - origin - sec) < .15, f"lap {lap+1} flash {sec}s"
                        delta = m5["check_beep"](left, origin, flashes[i], pts, verbose=False)
                        deltas.append(delta)
                        offsets.append(round(delta, 2))
                        count += 1
            pulses += count
            writer.writerow([lap + 1, round(origin - video[0], 3), len(pts), count,
                             *offsets, *([""] * (2 - len(offsets)))])
        assert not proc.stdout.read(1) and proc.wait() == 0
    print(f"{pulses} pulses checked across {len(starts)} laps including any partial lap")
    if not reference:
        print(f"Beep minus flash {min(deltas):+.1f} .. {max(deltas):+.1f} ms")
        assert all(abs(b-a - 1024/48000) < .000025 for a, b in zip(audio, audio[1:])), "AAC clock discontinuity"


parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("emulator", nargs="?", help="omit for --verify-only")
parser.add_argument("--verify-only", action="store_true", help="check saved counters and the media tail without adb")
parser.add_argument("--strict", action="store_true", help="also require zero media drops and queue resets")
parser.add_argument("--full", action="store_true", help="record and check the full stream (up to several GB)")
parser.add_argument("source", choices=["calibration", "replay"])
parser.add_argument("seconds", type=int, help="45 to 28800")
parser.add_argument("output", type=Path, help="destination for CSV and session report")
args = parser.parse_args()
if not __debug__ or not 45 <= args.seconds <= 28_800:
    parser.error("use 45 to 28800 seconds, without Python optimization")
if args.verify_only == bool(args.emulator):
    parser.error("specify either an SDK emulator or --verify-only")
adb = ["adb", "-s", args.emulator]
pkg = "dev.carbridge.g9.m6"


def shell(*cmd):
    return subprocess.check_output(adb + ["shell", *cmd], timeout=12, text=True)


tail = args.output / "g9-soak-tail.ts"
recording = args.output / "g9-soak.ts"
if not args.verify_only:
    if not args.emulator.startswith("emulator-") or shell("getprop", "ro.kernel.qemu").strip() != "1":
        parser.error("must use a disposable Android SDK emulator")
    args.output.mkdir(parents=True, exist_ok=True)
    shell("run-as", pkg, "rm", "-f", "cache/g9-soak.csv", "cache/g9-soak.txt", "cache/g9-soak-tail.ts")
    shell("input", "keyevent", "KEYCODE_WAKEUP")
    shell("wm", "dismiss-keyguard")
    command = adb + [
        "shell", "am", "instrument", "-w", "-e", "soakSeconds", str(args.seconds),
        "-e", "recordSoak", "yes" if args.full else "no",
        "-e", "soakSource", args.source, "-e", "class", "dev.carbridge.FieldTest#screenOffSoak",
        pkg + ".test/androidx.test.runner.AndroidJUnitRunner"
    ]
    with subprocess.Popen(command, text=True, stdout=subprocess.PIPE, stderr=subprocess.STDOUT) as test:
        try:
            for _ in range(40):
                time.sleep(0.5)
                if test.poll() is not None:
                    raise SystemExit(test.stdout.read())
                if "g9-soak.csv" in shell("run-as", pkg, "ls", "cache").splitlines():
                    if len(shell("run-as", pkg, "cat", "cache/g9-soak.csv").splitlines()) >= 2:
                        break
            else:
                raise SystemExit("no first sample")
            shell("input", "keyevent", "KEYCODE_SLEEP")
            time.sleep(2)
            summary = [line.strip() for line in shell("dumpsys", "power").splitlines()
                       if "mWakefulness=" in line or ("PARTIAL_WAKE_LOCK" in line and "CarBridge:Session" in line)]
            print(args.emulator, args.source, *summary, sep="\n", flush=True)
            if not any("CarBridge:Session" in s for s in summary):
                raise SystemExit("session wake lock missing")
            log, _ = test.communicate(timeout=args.seconds + 65)
            print(log)
        finally:
            if test.poll() is None:
                shell("am", "force-stop", pkg)
                test.terminate()
            shell("input", "keyevent", "KEYCODE_WAKEUP")
            shell("wm", "dismiss-keyguard")
    if "OK (1 test)" not in log:
        raise SystemExit("soak instrumentation failed")
    for name in ("g9-soak.csv", "g9-soak.txt"):
        (args.output / name).write_text(shell("run-as", pkg, "cat", "cache/" + name))
    if any("PARTIAL_WAKE_LOCK" in s and "CarBridge:Session" in s for s in shell("dumpsys", "power").splitlines()):
        raise SystemExit("session wake lock still held")
    if args.full:
        with recording.open("wb") as out:
            subprocess.run(adb + ["exec-out", "run-as", pkg, "cat", "cache/g9-soak.ts"],
                           check=True, stdout=out, timeout=600)
        shell("run-as", pkg, "rm", "-f", "cache/g9-soak.ts")

    # The bounded tail begins at an arbitrary access unit. Preserve the most recent
    # PAT and PMT and begin decoding at the next random-access H.264 packet.
    raw = subprocess.check_output(adb + ["exec-out", "run-as", pkg, "cat", "cache/g9-soak-tail.ts"], timeout=45)
    tables = {}
    assert len(raw) % 188 == 0
    for i in range(0, len(raw), 188):
        assert raw[i] == 0x47
        pid = (raw[i + 1] & 31) * 256 + raw[i + 2]
        if pid in (0, 4096):
            tables[pid] = raw[i:i + 188]
        if (pid == 256 and raw[i + 1] & 64 and raw[i + 3] & 32 and raw[i + 4] and
                raw[i + 5] & 64 and len(tables) == 2):
            tail.write_bytes(tables[0] + tables[4096] + raw[i:])
            break
    else:
        raise SystemExit("no independently decodable tail")
    del raw

with (args.output / "g9-soak.csv").open() as report:
    rows = list(csv.DictReader(report))
if len(rows) < 2 or int(rows[-1]["seconds"]) < args.seconds or not all(
        int(a[key]) < int(b[key]) for a, b in zip(rows, rows[1:])
        for key in ("seconds", "pictures", "audio", "packets", "taps")):
    raise SystemExit("incomplete media counters")
if any(row["interactive"] != "false" for row in rows[1:]):
    raise SystemExit("screen active after first sample")
if any(int(row["taps"]) != index for index, row in enumerate(rows, 1)):
    raise SystemExit("missing touch sample")
if int(rows[-1]["heartbeats"]) < args.seconds // 22 - 1:
    raise SystemExit("missing RTSP heartbeats")
print(rows[-1])
rss = [int(row["pssKiB"]) for row in rows]
print("PSS MiB min/median/peak/last 10 median", *[round(x / 1024, 1) for x in
      (min(rss), statistics.median(rss), max(rss), statistics.median(rss[-10:]))])
loss = ("pcmDrops", "audioDrops", "videoDrops", "videoOverflows", "audioEvictions")
changed = [b["seconds"] for a, b in zip(rows, rows[1:]) if any(a[k] != b[k] for k in loss)]
if changed:
    print("Loss or reset counters changed in samples ending at seconds", ", ".join(changed))

m5 = run_path(str(Path(__file__).with_name("check-m5.py")))
media, avc = m5["media"], m5["avc"]
video, audio = media["check_timestamps"](tail)
assert video[-1] - video[0] > 15 and audio[-1] - audio[0] > 15, "short tail"
if args.source == "calibration":
    left, right = media["stereo_samples"](tail)
    assert len(left) == len(right) == len(audio) * 1024
    lit = False
    flashes = []
    for index, thumb in enumerate(media["thumbnails"](tail)):
        current = m5["is_flash"](thumb)
        at = video[index]
        if current and not lit and audio[0] + .25 < at < audio[-1] - .25:
            m5["check_beep"](left, video[0], at, audio)
            flashes.append(at)
        lit = current
    assert index + 1 == len(video) and len(flashes) >= 3, "missing calibration flashes"
    # The tail can begin anywhere. In each 8 s lap a pair of flashes marks 6 and 7 s.
    origin = next(a - 6 for a, b in zip(flashes, flashes[1:]) if abs(b - a - 1) < .10)
    m5["check_tones"](left, right, audio, origin, audio[0] - origin, audio[-1] - origin)
    print("Steady stereo, background and prompt tones present in calibration tail")
else:
    original = avc["read_video"](avc["FIXTURE"], avcc=True)
    segment = avc["read_video"](tail)
    start = original.index(segment[0])
    assert len(segment) == len(video)
    assert all(frame == original[(start + i) % len(original)] for i, frame in enumerate(segment)), "altered replay"
    assert sum(1 for _ in media["thumbnails"](tail)) == len(video)
    samples = media["audio_samples"](tail)
    assert len(samples) == len(audio) * 1024
    media["check_pulse"](samples, "soak tail")
    print(f"{len(video)} consecutive exact H.264 units after soak")

if args.full:
    check_recording(recording, args.source, int(rows[-1]["pictures"]), m5)
if args.strict and any(int(row[key]) for row in rows for key in loss):
    raise SystemExit("strict soak failed: media drop or queue reset")
