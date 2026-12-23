import Foundation
import CoreGraphics
import CryptoKit
import Darwin

// Simulator-only harness. Three new test keys per connection, no device identity,
// pairing, discovery or device credentials. The listener never binds a LAN address.
private func bytes<T: FixedWidthInteger>(_ value: T) -> Data {
    withUnsafeBytes(of: value) { Data($0) }
}

private final class TestSocket {
    private var fd: Int32 = -1
    private var inbox = [UInt8]()
    private var outgoing = Data()

    init(directory: URL) throws {
        let listener = socket(AF_INET, SOCK_STREAM, 0)
        guard listener >= 0 else { throw LabError("Cannot create loopback listener") }
        defer { close(listener) }
        var address = sockaddr_in()
        address.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
        address.sin_family = sa_family_t(AF_INET)
        address.sin_addr.s_addr = inet_addr("127.0.0.1")
        var length = socklen_t(address.sin_len)
        let bound = withUnsafeMutablePointer(to: &address) { ptr in
            ptr.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                Darwin.bind(listener, $0, length) == 0 && getsockname(listener, $0, &length) == 0
            }
        }
        guard bound && listen(listener, 1) == 0 else { throw LabError("Cannot bind loopback port") }
        try String(UInt16(bigEndian: address.sin_port)).write(to: directory.appendingPathComponent("port"),
                                                           atomically: true, encoding: .utf8)
        var wait = pollfd(fd: listener, events: Int16(POLLIN), revents: 0)
        guard Darwin.poll(&wait, 1, 75000) > 0 else { throw LabError("Android connection timed out") }
        fd = accept(listener, nil, nil)
        guard fd >= 0 else { throw LabError("Cannot accept Android connection") }
        var yes: Int32 = 1
        var timeout = timeval(tv_sec: 8, tv_usec: 0)
        setsockopt(fd, SOL_SOCKET, SO_NOSIGPIPE, &yes, 4)
        setsockopt(fd, IPPROTO_TCP, TCP_NODELAY, &yes, 4)
        setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, &timeout, socklen_t(MemoryLayout.size(ofValue: timeout)))
        setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &timeout, socklen_t(MemoryLayout.size(ofValue: timeout)))
    }

    deinit { if fd >= 0 { close(fd) } }

    func dimensions() throws -> (Int, Int) {
        var data = [UInt8](repeating: 0, count: 8)
        guard recv(fd, &data, 8, MSG_WAITALL) == 8, Array(data.prefix(4)) == Array("G9L2".utf8)
        else { throw LabError("Unknown test request") }
        let w = Int(data[4]) * 256 + Int(data[5]), h = Int(data[6]) * 256 + Int(data[7])
        guard (w == 1920 && h == 1080) || (w == 1280 && h == 720) else { throw LabError("Unknown display size") }
        return (w, h)
    }

    func waitForReceivers() throws {
        var reply: UInt8 = 0
        guard recv(fd, &reply, 1, 0) == 1, reply == 82 else {
            throw LabError("Android media receivers did not become ready")
        }
    }

    // A single private connection carries the test channels across the emulator NAT.
    // The Android fixture demultiplexes these into the normal TCP and UDP receivers.
    func packet(_ kind: UInt8, _ data: Data) {
        outgoing.append(kind)
        outgoing.append(bytes(UInt32(data.count).bigEndian))
        outgoing.append(data)
    }

    func flush() throws {
        try outgoing.withUnsafeBytes { buffer in
            var sent = 0
            while sent < buffer.count {
                let count = send(fd, buffer.baseAddress!.advanced(by: sent), buffer.count - sent, 0)
                guard count > 0 else { throw LabError("Android connection ended during write") }
                sent += count
            }
        }
        outgoing.removeAll(keepingCapacity: true)
    }

    func commands(apply: (UInt8, [UInt8]) throws -> Void) throws {
        var chunk = [UInt8](repeating: 0, count: 4096)
        let count = recv(fd, &chunk, 4096, MSG_DONTWAIT)
        if count < 0 && (errno == EAGAIN || errno == EWOULDBLOCK) { return }
        guard count > 0 else { throw LabError("Android connection closed") }
        inbox.append(contentsOf: chunk.prefix(count))
        while let kind = inbox.first {
            let size = kind == 72 ? 13 : 1
            guard inbox.count >= size else { return }
            try apply(kind, Array(inbox[1..<size]))
            inbox.removeFirst(size)
        }
    }
}

private func sealed(_ data: Data, key: SymmetricKey, index: Int, aad: Data) throws -> Data {
    let nonce = Data(count: 4) + bytes(UInt64(index).littleEndian)
    let box = try ChaChaPoly.seal(data, using: key, nonce: ChaChaPoly.Nonce(data: nonce), authenticating: aad)
    return box.ciphertext + box.tag
}

private func video(_ sample: Data, key: SymmetricKey?, frame: Int) throws -> Data {
    var header = bytes(UInt32(sample.count + (key == nil ? 0 : 16)).littleEndian)
    header += bytes(UInt32(key == nil ? 1 : 0).littleEndian)
    header += bytes(((UInt64(17) << 32) + (UInt64(frame) << 32) / 30).littleEndian)
    header += Data(count: 112)
    guard let key else { return header + sample }
    return try header + sealed(sample, key: key, index: frame, aad: header)
}

/// Independent stereo and mono RTP clocks. Both wrap in the first second.
private func audio(_ index: Int, key: SymmetricKey, prompt: Bool) throws -> Data {
    let type: UInt8 = prompt ? 101 : 100
    let rate = prompt ? 24000 : 48000
    let count = rate / 150
    let sample = index * count
    let clock = UInt32(truncatingIfNeeded: sample - 8192)
    var header = Data([0x80, type]) + bytes(UInt16(truncatingIfNeeded: index - 100).bigEndian)
    header += bytes(clock.bigEndian) + bytes(UInt32(type).bigEndian)
    var pcm = [Int16]()
    pcm.reserveCapacity(count * (prompt ? 1 : 2))
    for i in 0..<count {
        let time = Double((sample + i) % (rate * 8)) / Double(rate)
        func tone(_ hz: Double, _ start: Double, _ end: Double) -> Int16 {
            guard time >= start && time < end else { return 0 }
            let level = min(1, min(time - start, end - time) * 200)
            return Int16(2048 * level * sin(2 * Double.pi * hz * (time - start))).bigEndian
        }
        if prompt {
            pcm.append(time < 3.7 ? tone(880, 3, 3.65) : tone(1100, 3.75, 4.5))
        } else if time < 2 {
            pcm.append(tone(440, 0.1, 0.85))
            pcm.append(tone(550, 1.1, 1.85))
        } else {
            let value = time < 6 ? tone(330, 2, 5.6) : (time < 7 ? tone(660, 6, 6.16) : tone(660, 7, 7.16))
            pcm.append(value)
            pcm.append(value)
        }
    }
    let body = try sealed(pcm.withUnsafeBytes { Data($0) }, key: key, index: index, aad: header.suffix(8))
    return header + body + bytes(UInt64(index).littleEndian)
}

private func run(directory: URL, preview: ((CGImage) -> Void)?) throws {
    let peer = try TestSocket(directory: directory)
    let (width, height) = try peer.dimensions()
    let encoder = try AppleVideo(width, height)
    let keys = (0..<3).map { _ in SymmetricKey(size: .bits256) }
    for key in keys { peer.packet(0, key.withUnsafeBytes { Data($0) }) }
    try peer.flush()
    // Starting the clock earlier queues a burst while Android binds its TCP and UDP sockets.
    let setup = DispatchTime.now().uptimeNanoseconds
    try peer.waitForReceivers()
    print("Android receivers ready after \((DispatchTime.now().uptimeNanoseconds - setup) / 1_000_000) ms")
#if STARTUP_RESET
    // Keep the phone connected, but don't start its media clock until after the
    // vehicle has reset UIBC and the sender has had time for its first retry.
    usleep(3_500_000)
#endif
    var touch = TouchState()
    var config = Data()
    var origin: UInt64 = 0
    var log = "frame,mask,reports,moves,multi,order,sha256\n"
    var force = true, done = false
    for frame in 0..<5400 {
        try peer.commands { kind, payload in
            switch kind {
            case 72: try touch.accept(payload, width: width, height: height)
            case 75: force = true
            case 81: done = true
            default: throw LabError("Unexpected input")
            }
        }
        if done {
            try log.write(to: directory.appendingPathComponent("frames.csv"), atomically: true, encoding: .utf8)
            peer.packet(5, Data())
            try peer.flush()
            return
        }
        try autoreleasepool {
            let (avcC, data) = try encoder.encode(frame: frame, touch: touch, force: force,
                                                  preview: frame % 3 == 0 ? preview : nil)
            force = false
            if avcC != config {
                config = avcC
                peer.packet(1, try video(avcC, key: nil, frame: frame))
            }
            peer.packet(1, try video(data, key: keys[0], frame: frame))
            if frame % 240 == 87 { peer.packet(4, Data([1])) }
            if frame % 240 == 139 { peer.packet(4, Data([0])) }
            for i in 0..<5 {
                peer.packet(2, try audio(frame * 5 + i, key: keys[1], prompt: false))
                peer.packet(3, try audio(frame * 5 + i, key: keys[2], prompt: true))
            }
            let hash = SHA256.hash(data: data).map { String(format: "%02x", $0) }.joined()
            log += "\(frame),\(touch.mask),\(touch.reports),\(touch.moves),\(touch.multi),\(touch.order),\(hash)\n"
            if frame == 0 { origin = DispatchTime.now().uptimeNanoseconds }
            let deadline = origin + UInt64(frame) * 1_000_000_000 / 30
            let now = DispatchTime.now().uptimeNanoseconds
            if now < deadline { usleep(useconds_t((deadline - now) / 1000)) }
            try peer.flush()
        }
    }
    throw LabError("Android did not finish within 180 seconds")
}

#if os(iOS)
import SwiftUI

@main struct LabPhone: App {
    @State private var frame: CGImage?
    @State private var started = false
    @State private var status = "正在等待 Android 连接"
    var body: some Scene {
        WindowGroup {
            ZStack {
                Color.black.ignoresSafeArea()
                if let frame {
                    Image(decorative: frame, scale: 1).resizable().scaledToFit()
                } else {
                    Text(status).foregroundColor(.white)
                }
            }.onAppear {
                guard !started else { return }
                started = true
                let folder = FileManager.default.urls(for: .documentDirectory, in: .userDomainMask)[0]
                DispatchQueue.global(qos: .userInitiated).async {
                    do {
                        try run(directory: folder) { image in
                            DispatchQueue.main.async { self.frame = image }
                        }
                    } catch {
                        let reason = String(describing: error)
                        try? reason.write(to: folder.appendingPathComponent("error.txt"), atomically: true, encoding: .utf8)
                        DispatchQueue.main.async { self.frame = nil; self.status = reason }
                    }
                }
            }
        }
    }
}
#else
@main struct LabPhone {
    static func main() throws {
        try run(directory: URL(fileURLWithPath: CommandLine.arguments[1], isDirectory: true), preview: nil)
    }
}
#endif
