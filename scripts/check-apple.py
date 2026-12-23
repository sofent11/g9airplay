#!/usr/bin/env python3
"""Run the Apple video/PCM/HID fixture against a dedicated Android SDK emulator."""
import argparse
from bisect import bisect_left
from concurrent.futures import ThreadPoolExecutor
from contextlib import contextmanager, suppress
import csv
import hashlib
import json
from pathlib import Path
import plistlib
import re
from runpy import run_path
import subprocess
import tempfile
import time

root = Path(__file__).resolve().parents[1]
lab = root / 'tools' / 'simulator'
bundle = 'dev.carbridge.lab.phone'


def run(*cmd, timeout=90):
    return subprocess.check_output(list(map(str, cmd)), text=True, timeout=timeout).strip()


def build(destination, ios=True, startup_reset=False):
    if ios:
        app = destination / 'ApplePhone.app'
        app.mkdir(exist_ok=True)
        binary = app / 'ApplePhone'
        sdk = run('xcrun', '--sdk', 'iphonesimulator', '--show-sdk-path')
        flags = ['-sdk', sdk, '-target', 'arm64-apple-ios17.0-simulator']
        info = dict(CFBundleIdentifier=bundle, CFBundlePackageType='APPL', CFBundleExecutable='ApplePhone',
                    CFBundleVersion='1', CFBundleShortVersionString='1.0', CFBundleName='CarBridge Lab',
                    CFBundleDevelopmentRegion='zh_CN', CFBundleInfoDictionaryVersion='6.0',
                    MinimumOSVersion='17.0', UIDeviceFamily=[1], UILaunchScreen={},
                    CFBundleSupportedPlatforms=['iPhoneSimulator'], UIStatusBarHidden=True,
                    UISupportedInterfaceOrientations=['UIInterfaceOrientationLandscapeLeft',
                                                      'UIInterfaceOrientationLandscapeRight'])
        (app / 'Info.plist').write_bytes(plistlib.dumps(info))
    else:
        binary = destination / 'ApplePhone'
        flags = []
    if startup_reset:
        flags.extend(['-D', 'STARTUP_RESET'])
    run('xcrun', *(['--sdk', 'iphonesimulator'] if ios else []), 'swiftc', '-swift-version', '5', '-O', *flags, *sorted(lab.glob('*.swift')), '-o', binary)
    if ios:
        run('codesign', '--sign', '-', '--force', '--timestamp=none', app)
        return app
    return binary


def simctl(devices, *cmd, timeout=90):
    return run('xcrun', 'simctl', '--set', devices, *cmd, timeout=timeout)


def install(devices, udid, app):
    def sim(*args):
        return simctl(devices, *args)
    listed = json.loads(sim('list', 'devices', '-j'))['devices']
    assert any(d['udid'] == udid and d['name'] == 'CarBridge Lab' and d['state'] == 'Booted'
               for group in listed.values() for d in group), 'use a dedicated, booted CarBridge Lab'
    sim('install', udid, app)
    data = Path(sim('get_app_container', udid, bundle, 'data')) / 'Documents'
    for name in ['port', 'frames.csv', 'error.txt']:
        (data / name).unlink(missing_ok=True)
    print(sim('launch', '--terminate-running-process', udid, bundle), flush=True)
    return data


def wait_port(data):
    for _ in range(300):
        if (data / 'error.txt').exists():
            raise RuntimeError((data / 'error.txt').read_text())
        if (data / 'port').is_file():
            return int((data / 'port').read_text())
        time.sleep(.1)
    raise TimeoutError('Apple test source did not start')


def emulator(serial):
    adb = ['adb', '-s', serial]
    if not re.fullmatch(r'emulator-[0-9]+', serial) or run(*adb, 'shell', 'getprop', 'ro.kernel.qemu') != '1':
        raise ValueError('Only use a disposable Android SDK emulator')
    run(*adb, 'shell', 'input', 'keyevent', 'KEYCODE_WAKEUP')
    run(*adb, 'shell', 'wm', 'dismiss-keyguard')
    return adb


def wifi(adb):
    state = run(*adb, 'shell', 'ip', '-4', 'addr', 'show', 'wlan0')
    ip = re.search(r'inet (10\.0\.2\.(\d+))/24', state)
    if not ip or not 16 <= int(ip[2]) <= 254:
        raise RuntimeError('Use SDK emulators with distinct Wi-Fi addresses on the same virtual AP')
    return ip[1]


def standalone_sender(adb, package, peer, port, data, args):
    """Leave the sender's foreground service running with no test runner or bound UI."""
    output = args.output
    def shell(*args):
        return run(*adb, 'shell', *args)

    def exists(name):
        return subprocess.call(adb + ['shell', 'run-as', package, 'test', '-s', 'cache/' + name],
                               timeout=5) == 0

    shell('run-as', package, 'rm', '-f', 'cache/g9-apple-ready')
    launched = shell('am', 'start', '-W', '-S', '--activity-clear-task', '-n', package + '/dev.carbridge.LabSender',
                     '--es', 'vehicleIp', peer, '--ei', 'applePort', port, '--ei', 'appleExtraLaps', args.extra_laps,
                     '--ez', 'startupReset', str(args.startup_reset).lower())
    if 'Status: ok' not in launched:
        raise RuntimeError('Install the debug APK built with -PstandaloneSender on the sending emulator')
    sleeping = False
    passed = False
    try:
        deadline = time.monotonic() + 70 + args.extra_laps * 8
        while time.monotonic() < deadline:
            if (data / 'error.txt').exists():
                raise RuntimeError((data / 'error.txt').read_text())
            if not sleeping and exists('g9-apple-ready'):
                shell('input', 'keyevent', 'KEYCODE_SLEEP')
                sleeping = True
                print('First keyframe received, putting sender to sleep', flush=True)
            if sleeping and not (output / 'standalone.txt').exists():
                power = shell('dumpsys', 'power')
                if 'mWakefulness=Asleep' in power:
                    service = shell('dumpsys', 'activity', 'services', package)
                    assert 'isForeground=true' in service and 'client=' not in service
                    assert re.search(r'PARTIAL_WAKE_LOCK.*CarBridge:Session', power)
                    (output / 'standalone.txt').write_text(
                        'Sender asleep, foreground service running, no bound client, CarBridge:Session held.\n')
            if exists('g9-apple-resume.txt'):
                report = shell('run-as', package, 'cat', 'cache/g9-apple-resume.txt')
                (output / 'test.log').write_text(report)
                passed = (output / 'standalone.txt').exists() and (data / 'frames.csv').exists()
                return passed
            time.sleep(.3)
        raise TimeoutError('Standalone sender did not finish')
    finally:
        if not passed:
            shell('am', 'force-stop', package)
        if sleeping:
            shell('input', 'keyevent', 'KEYCODE_WAKEUP')
            shell('wm', 'dismiss-keyguard')


def exercise(args, data):
    serial, vehicle, output = args.android, args.vehicle, args.output
    height, laps = args.height, args.extra_laps
    phone = emulator(serial)
    car = emulator(vehicle) if vehicle else phone
    package = 'dev.carbridge.g9.m6'
    captures = ['g9-apple', 'g9-apple-resume']
    files = {'.ts': car, '.txt': phone}
    extra = []
    if vehicle:
        sender, receiver = wifi(phone), wifi(car)
        if sender == receiver:
            raise ValueError('Two distinct Wi-Fi peers required')
        extra = ['-e', 'vehicleIp', receiver]
        files.update({'.png': car, '-car.txt': car})
    for name in captures:
        for suffix, device in files.items():
            run(*device, 'shell', 'run-as', package, 'rm', '-f', 'cache/' + name + suffix)
    port = wait_port(data)
    print(f'Live Apple fixture → {serial} → {vehicle or "loopback"}, {height}p', flush=True)

    def test(device, method, log, *arguments):
        if args.standalone and device == phone:
            return standalone_sender(device, package, receiver, port, data, args)
        result = run(*device, 'shell', 'am', 'instrument', '-w', '-e', 'appleHeight', height, *arguments,
                     '-e', 'appleExtraLaps', laps, '-e', 'class', 'dev.carbridge.' + method,
                     package + '.test/androidx.test.runner.AndroidJUnitRunner', timeout=85 + 8 * laps)
        (output / log).write_text(result)
        print(result, flush=True)
        return 'OK (1 test)' in result and 'INSTRUMENTATION_FAILED' not in result

    with ThreadPoolExecutor(max_workers=2) as pool:
        tasks = [pool.submit(test, phone, 'FieldTest#liveAppleVideoAudioAndHidAcrossReconnect',
                             'test.log', '-e', 'applePort', port, *extra)]
        if vehicle:
            tasks.append(pool.submit(test, car, 'VehicleTest#receiveOverWifi',
                                     'vehicle.log', '-e', 'senderIp', sender,
                                     '-e', 'startupReset', str(args.startup_reset).lower()))
        results = [t.result() for t in tasks]
    if (data / 'error.txt').exists():
        raise RuntimeError((data / 'error.txt').read_text())
    if not all(results):
        raise RuntimeError('Live test failed, inspect the instrumentation logs')
    (output / 'frames.csv').write_bytes((data / 'frames.csv').read_bytes())
    for name in captures:
        for suffix, device in files.items():
            if args.startup_reset and suffix == '.png' and name == 'g9-apple':
                continue  # This short segment ends before the phone has a picture.
            filename = name + suffix
            with (output / filename).open('wb') as f:
                subprocess.run(device + ['exec-out', 'run-as', package, 'cat', 'cache/' + filename],
                               check=True, timeout=30, stdout=f)


def recover_avcc(frame):
    # Both sources send four-byte NAL lengths. The sender replaces lengths with
    # start codes and inserts the two out-of-band parameter sets at each IDR.
    return b''.join(len(n).to_bytes(4, 'big') + n for n in frame.split(b'\0\0\0\1')
                    if n and n[0] & 31 not in (7, 8))


def check_photo(frame, index, row):
    def pixel(x, y):
        at = (y * 160 + x) * 3
        return frame[at:at+3]
    mask = held = 0
    for cell in range(9):
        r, g, b = pixel((10, 61, 111)[cell % 3], (15, 39, 62)[cell // 3])
        if g > 160 and r < 145 and b > 110:
            mask |= 1 << cell
        if r > 220 and g > 160 and b < 140:
            held |= 1 << cell
    count = int(row['reports'])
    down = {19: 1, 20: 2, 22: 1, 23: 257, 24: 1, 26: 8, 28: 16}.get(count, 0)
    if count < 18 and count % 2:
        down = 1 << (int('193728465'[count // 2]) - 1)
    assert held == down and mask == int(row['mask']) & ~held, f'tile feedback at frame {index}'
    r, g, b = pixel(7, 84)
    lit = r > 220 and g > 160 and b < 135
    phase = index % 240
    assert lit == (180 <= phase < 185 or 210 <= phase < 215), f'flash at frame {index}'


def verify(output, height, laps=0, startup_reset=False):
    m5 = run_path(str(root / 'scripts' / 'check-m5.py'))
    media = m5['media']
    size = (height * 16 // 9, height)
    with (output / 'frames.csv').open() as f:
        refs = list(csv.DictReader(f))
    assert [int(r['frame']) for r in refs] == list(range(len(refs)))
    lookup = {r['sha256']: i for i, r in enumerate(refs)}
    assert len(lookup) == len(refs), 'ambiguous video source'
    expected = '193728465291' if startup_reset else '19372846529145'
    reports = 25 if startup_reset else 29
    last = refs[-1]
    assert last['order'] == expected and int(last['reports']) == reports
    assert int(last['moves']) >= 1 and last['multi'] == 'true' and last['mask'] == '511'
    assert all(r['order'] == expected[:len(r['order'])] for r in refs)
    if not startup_reset:
        assert any(r['reports'] == '27' and r['order'] == expected[:-1] for r in refs), 'missing release'
    print(f'Swift received {reports} HID reports, including swipe and two fingers')
    # The loopback run has no second decoder. Wi-Fi runs must include both
    # decoder receipts, even if only one of the files survived an export.
    vehicle = any(output.glob('g9-apple*-car.txt'))
    if startup_reset:
        assert vehicle and '直通输入 0 帧' in (output / 'g9-apple.txt').read_text()
    if vehicle:
        report = (output / 'g9-apple-resume.txt').read_text()
        if startup_reset:
            assert 'UIBC 4321' in report and report.count('准备 USB 连接') == 1
        for line in ('恢复投送 1 次', f'HID 会话发送 {reports} 次 · 失败 0 次', '车机已结束投送', '最近点击 7'):
            assert line in report, f'Missing sender confirmation: {line}'
        for counter in ('音频接收与混音丢弃', '编码队列丢弃', '视频队列重置', '清退 AAC'):
            values = re.findall(counter + r' (\d+)', report)
            assert values and all(int(v) == 0 for v in values), f'{counter}: {values}'
        print('Sender confirmed recovery, final touch, clean shutdown and no queue loss')
    previous = -1
    for resumed, name in enumerate(('g9-apple', 'g9-apple-resume')):
        path = output / (name + '.ts')
        video, audio = media['check_timestamps'](path, size)
        if vehicle:
            receipt = (output / (name + '-car.txt')).read_text()
            counts = re.search(r'(\d+)p, decoded (\d+) of (\d+) live frames', receipt)
            assert counts, 'missing MediaCodec receipt'
            resolution, decoded, received = map(int, counts.groups())
            assert resolution == height and decoded == received == len(video), 'incomplete live decoding'
            print(f'Android display decoded {decoded} frames')
            if resumed and laps:
                beats = re.search(r'(\d+) RTSP heartbeats', receipt)
                assert beats and int(beats[1]) >= 8 * laps // 22, 'missing RTSP heartbeats'
                print(beats[0])
        left, right = media['stereo_samples'](path)
        assert len(left) == len(right) == len(audio) * 1024
        packets = m5['avc']['read_video'](path)
        thumbs = list(media['thumbnails'](path))
        assert len(video) == len(packets) == len(thumbs)
        source = [lookup.get(hashlib.sha256(recover_avcc(p)).hexdigest(), -1) for _, p in packets]
        if startup_reset and not resumed:
            assert len(source) == 12 and all(i == -1 for i in source)
            assert all(media['grid_cells'](t) == '' for t in thumbs)
            print('UIBC connection reset before first phone frame')
            continue
        matched = [i for i, n in enumerate(source) if n >= 0]
        start, end = matched[0], matched[-1]
        first, final = source[start], source[end]
        assert source[start:end+1] == list(range(first, final + 1)), 'gap, mutation or stale video'
        assert packets[start][0] and any(n and n[0] & 31 == 5 for n in packets[start][1].split(b'\0\0\0\1'))
        assert first > previous, 'stale source after reconnect'
        if not resumed or startup_reset:
            if startup_reset:
                assert start == 0 and end + 1 < len(video) and packets[end+1][0]
                assert media['grid_cells'](thumbs[-1]) == '7'
            else:
                assert start > 0 and end == len(video) - 1
            assert first == 0 and final >= 249
            assert {expected[:i] for i in range(10)} <= {r['order'] for r in refs[:final+1]}
            assert refs[final]['reports'] == ('25' if startup_reset else '26') and refs[final]['mask'] == '511'
        else:
            assert start == 0 and 30 < first - previous < 170 and final >= 454
            assert len(matched) >= 160 + laps * 240, 'short resumed stream'
            assert refs[first]['reports'] == '27' and refs[final]['reports'] == '29'
            assert end + 1 < len(video) and packets[end+1][0] and media['grid_cells'](thumbs[-1]) == '7'
        # Source changes have a real codec start/stop gap. Check continuous audio
        # within the active phone interval, including the periods between tone samples.
        active_audio = [a for a in audio if video[start] + .10 < a < video[end] - .10]
        # The car closes on a video boundary. The mixer, codec and final partial
        # AAC packet may still be draining as the socket is closed.
        assert active_audio and active_audio[0] - video[start] <= .15, 'late first AAC'
        assert video[end] - active_audio[-1] <= .20, 'early end of AAC'
        assert all(abs(b-a - 1024/48000) < .000025 for a, b in zip(active_audio, active_audio[1:])), (
            "Discontinuous AAC clock during phone playback")
        for i in matched:
            check_photo(thumbs[i], source[i], refs[source[i]])
        previous = final
        print(f'{name}: {len(matched)} byte-identical H.264 access units, frames {first}..{final}, IDR start')
        def pts(n):
            assert first <= n <= final
            return video[start + n - first]
        def window(channel, seconds):
            pos = bisect_left(audio, pts(int(30 * seconds))) * 1024
            return channel[pos:pos+4800]
        level = m5['level']
        m5['check_tones'](left, right, audio, video[start] - first / 30, first / 30, final / 30)
        if not resumed or startup_reset:
            for ch, other, t, hz in ((left, right, .30, 440), (right, left, 1.35, 550)):
                assert 1600 < level(window(ch, t), hz) < 2450 and max(map(abs, window(other, t))) < 64
            for ch in (left, right):
                before, a, b, after = [level(window(ch, t), 330) for t in (2.3, 3.2, 4.05, 5.15)]
                assert 1600 < before < 2450 and .90 < after/before < 1.10
                assert all(.19 < x/before < .31 for x in (a, b)), 'background ducking'
                for t, hz in ((3.2, 880), (4.05, 1100)):
                    assert 1600 < level(window(ch, t), hz) < 2450
            print('Stereo separation, two prompts and 1/4 gain with recovery passed')
        flashes = [n for n in range(first, final - 7) if n % 240 in (180, 210)]
        assert len(flashes) >= (2 + 2 * laps if resumed else 2)
        for n in flashes:
            m5['check_beep'](left, video[0], pts(n), audio)
    print(f'{height}p passed, including picture feedback and return to the live grid')


@contextmanager
def ios_device(tmp, existing):
    if existing:
        listed = json.loads(simctl(existing, 'list', 'devices', '-j'))['devices']
        running = [d['udid'] for devices in listed.values() for d in devices
                   if d['name'] == 'CarBridge Lab' and d['state'] == 'Booted']
        if len(running) != 1:
            raise RuntimeError('Expected one booted CarBridge Lab in the specified device set')
        yield existing, running[0]
        return
    devices = tmp / 'devices'
    devices.mkdir()
    runtimes = json.loads(simctl(devices, 'list', 'runtimes', '-j'))['runtimes']
    ios = [r for r in runtimes if r['isAvailable'] and '.iOS-' in r['identifier']
           and int(r['version'].split('.')[0]) >= 17]
    if not ios:
        raise RuntimeError('Install an iOS 17 or later simulator runtime in Xcode first')
    runtime = max(ios, key=lambda r: tuple(map(int, r['version'].split('.'))))
    phones = [t['identifier'] for t in runtime['supportedDeviceTypes'] if '.iPhone-' in t['identifier']]
    kind = next((t for t in phones if t.endswith('.iPhone-17-Pro')), phones[0])
    udid = simctl(devices, 'create', 'CarBridge Lab', kind, runtime['identifier'])
    try:
        simctl(devices, 'bootstatus', udid, '-b', timeout=300)
        yield devices, udid
    finally:
        with suppress(subprocess.CalledProcessError):
            simctl(devices, 'shutdown', udid)
        simctl(devices, 'delete', udid)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('output', type=Path, help='new result directory, or an existing one to verify')
    parser.add_argument('--height', type=int, choices=(720, 1080), default=1080)
    parser.add_argument('--verify-only', action='store_true', help='recheck existing captures without emulators')
    parser.add_argument('--android', help='disposable Android emulator serial with the debug and test APKs')
    parser.add_argument('--vehicle', help='second such emulator, otherwise the vehicle runs on the first')
    parser.add_argument('--standalone', action='store_true',
                        help='run sender without instrumentation (requires -PstandaloneSender and --vehicle)')
    parser.add_argument('--startup-reset', action='store_true',
                        help='reset UIBC before the first Swift picture (implies --standalone)')
    parser.add_argument('--extra-laps', type=int, default=0, choices=range(16),
                        help='add 0 to 15 eight-second cycles after reconnect')
    parser.add_argument('--source', choices=('ios', 'mac'), default='ios')
    parser.add_argument('--devices', type=Path, help='reuse a dedicated simulator set with CarBridge Lab booted')
    args = parser.parse_args()
    if not __debug__:
        parser.error('Run without Python optimization so assertions are enabled')
    if args.startup_reset:
        if args.extra_laps:
            parser.error('--startup-reset has a fixed duration')
        args.standalone = True
    if not args.verify_only:
        if args.standalone and not args.vehicle:
            parser.error('--standalone requires an independent --vehicle')
        if not args.android or (args.devices and args.source != 'ios'):
            parser.error('Live test needs --android. Only --source ios accepts --devices')
        if args.output.exists() and any(args.output.iterdir()):
            parser.error('Use a new directory for each live test')
        args.output.mkdir(parents=True, exist_ok=True)
        with tempfile.TemporaryDirectory(prefix='carbridge-apple-') as folder:
            tmp = Path(folder)
            app = build(tmp, args.source == 'ios', args.startup_reset)
            if args.source == 'ios':
                with ios_device(tmp, args.devices) as (devices, udid):
                    data = install(devices, udid, app)
                    try:
                        exercise(args, data)
                        simctl(devices, 'io', udid, 'screenshot', args.output.resolve() / 'ios.png')
                    finally:
                        with suppress(subprocess.CalledProcessError):
                            simctl(devices, 'terminate', udid, bundle)
            else:
                with subprocess.Popen([app, tmp]) as peer:
                    try:
                        exercise(args, tmp)
                        if peer.wait(timeout=5):
                            raise RuntimeError('macOS test source failed')
                    finally:
                        if peer.poll() is None:
                            peer.terminate()
    verify(args.output, args.height, args.extra_laps, args.startup_reset)


if __name__ == '__main__':
    main()
