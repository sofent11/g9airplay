import Foundation
import CoreGraphics
import CoreText
import VideoToolbox

struct LabError: Error, CustomStringConvertible {
    let description: String
    init(_ message: String) { description = message }
}

func check(_ result: OSStatus, _ step: String) throws {
    if result != noErr { throw LabError("\(step) failed (\(result))") }
}

// The two 6-byte reports are the output of CarBridge's real touch slot allocator.
// No command from the test driver is allowed to light a cell directly.
struct TouchState {
    var down = [Int?](repeating: nil, count: 2)
    var mask = 0
    var order = ""
    var reports = 0
    var moves = 0
    var multi = false

    mutating func accept(_ bytes: [UInt8], width: Int, height: Int) throws {
        for finger in 0..<2 {
            let o = finger * 6
            let x = Int(bytes[o + 2]) + Int(bytes[o + 3]) * 256
            let y = Int(bytes[o + 4]) + Int(bytes[o + 5]) * 256
            guard bytes[o] == finger, bytes[o + 1] <= 1, x < width, y < height else {
                throw LabError("Invalid HID report")
            }
            let cell = (y * 3 / height) * 3 + x * 3 / width
            if bytes[o + 1] == 1 {
                if let previous = down[finger], previous != cell { moves += 1 }
                down[finger] = cell
            } else if let previous = down[finger] {
                guard previous == cell else { throw LabError("Finger lifted at wrong location") }
                mask |= 1 << cell
                order += String(cell + 1)
                down[finger] = nil
            }
        }
        reports += 1
        if down[0] != nil && down[1] != nil { multi = true }
    }
}

/// The exact same pixel buffer goes to VideoToolbox and to the simulator UI.
final class AppleVideo {
    private let session: VTCompressionSession
    private let width: Int
    private let height: Int
    private let space = CGColorSpaceCreateDeviceRGB()
    private var fonts = [CGFloat: CTFont]()

    init(_ width: Int, _ height: Int) throws {
        self.width = width
        self.height = height
        var result: VTCompressionSession?
        let attributes = [kCVPixelBufferPixelFormatTypeKey: kCVPixelFormatType_32BGRA,
                          kCVPixelBufferWidthKey: UInt32(width), kCVPixelBufferHeightKey: UInt32(height)] as CFDictionary
        try check(VTCompressionSessionCreate(allocator: nil, width: Int32(width), height: Int32(height),
            codecType: kCMVideoCodecType_H264, encoderSpecification: nil, imageBufferAttributes: attributes,
            compressedDataAllocator: nil, outputCallback: nil, refcon: nil, compressionSessionOut: &result), "AVC encoder")
        guard let result else { throw LabError("VideoToolbox unavailable") }
        session = result
        let props: [CFString: Any] = [
            kVTCompressionPropertyKey_RealTime: true,
            kVTCompressionPropertyKey_AllowFrameReordering: false,
            kVTCompressionPropertyKey_ExpectedFrameRate: 30,
            kVTCompressionPropertyKey_MaxKeyFrameInterval: 30,
            kVTCompressionPropertyKey_AverageBitRate: 3_500_000,
            kVTCompressionPropertyKey_ProfileLevel: kVTProfileLevel_H264_Baseline_AutoLevel
        ]
        try check(VTSessionSetProperties(session, propertyDictionary: props as CFDictionary), "Encoder settings")
        try check(VTCompressionSessionPrepareToEncodeFrames(session), "Encoder warm-up")
    }

    deinit { VTCompressionSessionInvalidate(session) }

    private func draw(_ buffer: CVPixelBuffer, frame: Int, touch: TouchState,
                      preview: ((CGImage) -> Void)?) throws {
        try check(CVPixelBufferLockBaseAddress(buffer, []), "Lock pixels")
        defer { CVPixelBufferUnlockBaseAddress(buffer, []) }
        guard let context = CGContext(data: CVPixelBufferGetBaseAddress(buffer), width: width, height: height,
            bitsPerComponent: 8, bytesPerRow: CVPixelBufferGetBytesPerRow(buffer), space: space,
            bitmapInfo: CGBitmapInfo.byteOrder32Little.rawValue | CGImageAlphaInfo.premultipliedFirst.rawValue)
        else { throw LabError("Missing pixel context") }
        context.scaleBy(x: CGFloat(width) / 1920, y: CGFloat(height) / 1080)
        func color(_ hex: Int) -> CGColor {
            CGColor(red: CGFloat(hex >> 16) / 255, green: CGFloat(hex >> 8 & 255) / 255,
                    blue: CGFloat(hex & 255) / 255, alpha: 1)
        }
        func block(_ x: Int, _ y: Int, _ w: Int, _ h: Int, _ fill: Int, radius: CGFloat = 0) {
            let rect = CGRect(x: x, y: 1080 - y - h, width: w, height: h)
            context.setFillColor(color(fill))
            if radius == 0 { context.fill(rect) }
            else { context.addPath(CGPath(roundedRect: rect, cornerWidth: radius, cornerHeight: radius, transform: nil)); context.fillPath() }
        }
        func text(_ str: String, _ x: Int, _ y: Int, _ size: CGFloat, _ fill: Int, center: Bool = false) {
            let font = fonts[size] ?? CTFontCreateWithName("PingFangSC-Semibold" as CFString, size, nil)
            fonts[size] = font
            let attributes = [NSAttributedString.Key(kCTFontAttributeName as String): font,
                              NSAttributedString.Key(kCTForegroundColorAttributeName as String): color(fill)] as [NSAttributedString.Key: Any]
            let line = CTLineCreateWithAttributedString(NSAttributedString(string: str, attributes: attributes))
            let offset = center ? CTLineGetTypographicBounds(line, nil, nil, nil) / 2 : 0
            context.textPosition = CGPoint(x: CGFloat(x) - offset, y: CGFloat(1080 - y))
            CTLineDraw(line, context)
        }
        let white = 0xECF6FB, mint = 0x41DFBB, blue = 0x132F44, dark = 0x071827
        let phase = frame % 240
        let flash = (180..<185).contains(phase) || (210..<215).contains(phase)
        block(0, 0, 1920, 1080, dark)
        text("CARBRIDGE   /   M6", 62, 75, 33, mint)
        text("触控回传", 454, 77, 43, white)
        text("\(touch.mask.nonzeroBitCount) / 9", 690, 76, 42, mint)
        text("H.264     \(width) × \(height)      30 fps", 1085, 73, 33, 0xB3C7D6)
        text(String(format: "%05d", frame), 1730, 74, 34, white)
        for cell in 0..<9 {
            let col = cell % 3, row = cell / 3
            let top = 126 + row * 283
            let active = touch.mask & (1 << cell) != 0
            let held = touch.down.contains(cell)
            block(60 + col * 610, top, 580, 257, held ? 0xFFCC58 : (active ? mint : blue), radius: 29)
            text(String(cell + 1), 350 + col * 610, top + 166, 106, held || active ? dark : white, center: true)
        }
        let label = ["左声道", "右声道", "背景音", "导航提示", "导航提示", "背景音", "音画同步", "音画同步"][phase / 30]
        block(60, 995, 58, 45, flash ? 0xFFCE45 : 0x1B3A50, radius: 9)
        text(label, 146, 1032, 35, white)
        text("HID   \(touch.reports)", 432, 1032, 34, mint)
        block(728, 1011, 1120, 12, 0x27465A)
        block(728, 1011, 1120 * (phase + 1) / 240, 12, mint)
        if let preview, let image = context.makeImage() { preview(image) }
    }

    func encode(frame: Int, touch: TouchState, force: Bool, preview: ((CGImage) -> Void)?) throws -> (Data, Data) {
        guard let pool = VTCompressionSessionGetPixelBufferPool(session) else { throw LabError("Missing pixel pool") }
        var temp: CVPixelBuffer?
        try check(CVPixelBufferPoolCreatePixelBuffer(nil, pool, &temp), "Pixel buffer")
        guard let buffer = temp else { throw LabError("Missing pixel buffer") }
        try draw(buffer, frame: frame, touch: touch, preview: preview)
        let stamp = CMTime(value: Int64(frame), timescale: 30)
        let duration = CMTime(value: 1, timescale: 30)
        let options = force ? [kVTEncodeFrameOptionKey_ForceKeyFrame: true] as CFDictionary : nil
        // Bound encoder latency. Never queue an entire movie ahead of a returned touch.
        let result = EncodedFrame()
        try check(VTCompressionSessionEncodeFrame(session, imageBuffer: buffer, presentationTimeStamp: stamp,
            duration: duration, frameProperties: options, infoFlagsOut: nil) { status, flags, sample in
                result.sample = sample
                result.status = status
                result.ready.signal()
            }, "Submit video")
        try check(VTCompressionSessionCompleteFrames(session, untilPresentationTimeStamp: stamp), "Drain encoder")
        guard result.ready.wait(timeout: .now() + 3) == .success else { throw LabError("Encoding timed out") }
        try check(result.status, "AVC callback")
        guard let sample = result.sample, let block = sample.dataBuffer, let desc = sample.formatDescription,
              let atoms = CMFormatDescriptionGetExtension(desc, extensionKey: kCMFormatDescriptionExtension_SampleDescriptionExtensionAtoms)
                as? [String: Any], let config = atoms["avcC"] as? Data else { throw LabError("Expected AVC sample with configuration") }
        let length = CMBlockBufferGetDataLength(block)
        var data = Data(count: length)
        try data.withUnsafeMutableBytes { raw in
            try check(CMBlockBufferCopyDataBytes(block, atOffset: 0, dataLength: length, destination: raw.baseAddress!), "Copy AVCC")
        }
        return (config, data)
    }

    private final class EncodedFrame: @unchecked Sendable {
        let ready = DispatchSemaphore(value: 0)
        var sample: CMSampleBuffer?
        var status: OSStatus = 0
    }
}
