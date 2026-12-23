#!/usr/bin/env python3
"""Compare MP4 access units against a CarBridge M3 loopback's demultiplexed H.264 payload."""
import hashlib
import json
import pathlib
import subprocess
import sys

FIXTURE = pathlib.Path(__file__).resolve().parents[1] / 'carplay-rx/src/main/assets/receiver/g9-m2.mp4'


def read_video(path, avcc=False):
    output = subprocess.check_output([
        'ffprobe', '-v', 'error', '-select_streams', 'v:0', '-show_packets', '-show_data',
        '-show_entries', 'packet=flags,data,size', '-of', 'json', str(path)])
    frames = []
    for packet in json.loads(output)['packets']:
        # The hex field in each ffprobe row starts at column 10 and ends before the ASCII dump.
        data = bytearray.fromhex(''.join(line[10:49] for line in packet['data'].splitlines() if line))
        assert len(data) == int(packet['size'])
        if avcc:
            pos = 0
            while pos < len(data):
                size = int.from_bytes(data[pos:pos + 4], 'big')
                assert 0 < size <= len(data) - pos - 4
                data[pos:pos + 4] = b'\0\0\0\1'
                pos += 4 + size
        assert data.startswith(b'\0\0\0\1')
        frames.append(('K' in packet['flags'], data))
    return frames


def summarize(path, frames):
    digest = hashlib.sha256()
    for _, frame in frames:
        digest.update(len(frame).to_bytes(4, 'big'))
        digest.update(frame)
    print(path, len(frames), 'frames,', sum(key for key, _ in frames), 'random access, SHA-256', digest.hexdigest())


if __name__ == '__main__':
    reference = read_video(FIXTURE, avcc=True)
    summarize(FIXTURE.name, reference)
    for recording in sys.argv[1:]:
        recorded = read_video(recording)
        summarize(recording, recorded)
        assert len(recorded) == len(reference), 'wrong frame count'
        for index, (source, result) in enumerate(zip(reference, recorded)):
            assert source == result, f'AVC mismatch at access unit {index}'
