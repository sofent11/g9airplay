#!/usr/bin/env python3
"""Build the grid or silent standby frames from PatternArtwork. See docs/M5.md."""
import re
import subprocess
import sys
import zipfile
from pathlib import Path

OUT = Path(__file__).resolve().parents[1] / "demo-source/src/main/assets/patterns"
START = b"\x00\x00\x00\x01"


def ffmpeg(data, *args):
    return subprocess.check_output(["ffmpeg", "-nostdin", "-v", "error", "-xerror", *args, "pipe:1"], input=data)


def encode(art, height):
    # A header, two independent slices per grid row, and one short bottom bar.
    bands = height * 2 // 15 // 16
    mbs = bands * (height * 16 // 9 // 16)
    pages = sorted(n for n in art.namelist() if n.startswith(f"{height}/") and n.endswith(".png"))
    standby = pages == [f"{height}/standby.png"]
    # Encode each picture twice so adjacent IDRs always alternate idr_pic_id.
    data = ffmpeg(b"".join(art.read(n)*2 for n in pages),
                  "-f", "image2pipe", "-framerate", "30", "-c:v", "png", "-i", "pipe:0",
                  "-pix_fmt", "yuv420p", "-c:v", "libx264", "-threads", "1", "-g", "1",
                  "-profile:v", "baseline", "-level", "4.0", "-qp", "31",
                  "-x264-params", f"slice-max-mbs={mbs}:aud=1:scenecut=0", "-f", "h264")
    frames = []
    for nal in re.split(b"\x00\x00\x00?\x01", data):
        if not nal:
            continue
        kind = nal[0] & 31
        if kind == 9:
            frames.append([])
        elif kind != 6:  # Omit encoder metadata.
            assert kind in (5, 7, 8)
            frames[-1].append(START + nal)
    assert len(frames) == 2*len(pages)
    parts = {}
    for i, frame in enumerate(frames):
        assert [n[4] & 31 for n in frame] == [7, 8] + [5]*8
        config = frame[0]+frame[1]
        parts.setdefault("config", config)
        assert parts["config"] == config
        slices = frame[2:]
        name = Path(pages[i//2]).stem
        prefix = f"{i%2}/"

        def row(index):
            return b"".join(slices[1+2*index:3+2*index])

        if standby:
            parts[prefix + name] = b"".join(slices)
        elif name.startswith("rows-"):
            for r in range(3):
                parts[prefix+f"row-{r}-{name[-1]}"] = row(r)
        elif name.startswith("press-"):
            parts[prefix+name] = row((int(name.split("-")[1])-1)//3)
        elif name.startswith("bar-"):
            parts[prefix+name] = slices[7]
        else:
            parts[prefix+name] = slices[0]
    return parts


def verify(parts):
    if "0/standby" in parts:
        stream = b"".join(parts["config"] + parts[f"{i % 2}/standby"] for i in range(10))
        ffmpeg(stream, "-f", "h264", "-i", "pipe:0", "-f", "null")
        return
    # Verify mixed slices as real pictures, including every combination of passed
    # cells, and every possible yellow pressed cell. No separate decoder per band.
    frames, expected = [], []
    for mask in range(512):
        for pressed in (0, mask % 9 + 1):
            prefix = f"{len(frames)%2}/"
            picture = [parts["config"], parts[prefix+f"STEREO-{bin(mask).count('1')}"]]
            for r in range(3):
                passed = mask >> (3*r) & 7
                local = pressed-3*r-1
                key = f"press-{pressed}-{passed & ~(1<<local)}" if 0 <= local < 3 else f"row-{r}-{passed}"
                picture.append(parts[prefix+key])
            picture.append(parts[prefix+f"bar-{mask%32}"])
            frames.append(b"".join(picture))
            expected.append((mask, pressed))
    rgb = ffmpeg(b"".join(frames), "-f", "h264", "-i", "pipe:0", "-vf", "scale=160:90",
                 "-fps_mode", "passthrough", "-pix_fmt", "rgb24", "-f", "rawvideo")
    stride = 160*90*3
    assert len(rgb) == stride*len(frames)
    for index, (mask, pressed) in enumerate(expected):
        for cell in range(9):
            off = stride*index+((25+24*(cell//3))*160+14+50*(cell%3))*3
            r, g, b = rgb[off:off+3]
            assert (r > 180 and g > 140 and b < 150) == (cell+1 == pressed), (mask, pressed, cell)
            assert (r < 100 and g > 155 and b > 115) == (cell+1 != pressed and bool(mask & (1<<cell)))
    print(f"{len(frames)} frames decoded, largest tested picture {max(map(len, frames))} bytes")


def main():
    OUT.mkdir(exist_ok=True, parents=True)
    with zipfile.ZipFile(sys.argv[1]) as art:
        for height in (720, 1080):
            parts = encode(art, height)
            verify(parts)
            # The outer APK compresses this whole table together, exploiting repeated content.
            kind = "standby" if "0/standby" in parts else "grid"
            path = OUT / f"{kind}-{height}.cbg"
            with zipfile.ZipFile(path, "w") as out:
                for key in sorted(parts):
                    out.writestr(zipfile.ZipInfo(key), parts[key])
            print(path.name, len(parts), "entries", path.stat().st_size, "bytes")


if __name__ == "__main__":
    main()
