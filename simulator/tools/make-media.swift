// Erzeugt die Testmedien des Simulators. Läuft nur auf macOS, das Ergebnis ist eingecheckt.
//
//   swiftc -O simulator/tools/make-media.swift -o /tmp/make-media && /tmp/make-media simulator/src/main/resources/media
//
// Alle Zahlen im Dateiformat sind Big Endian.
//   *.bapv (Bild): "BAPV", u16 Breite, u16 Höhe, u16 Bilder/s, u32 Anzahl Bilder,
//                  u16 Länge + SPS, u16 Länge + PPS, dann je Bild u32 Länge + AVCC-Daten.
//                  Das erste Bild ist das einzige Keyframe, es gibt keine B-Frames.
//   *.bapa (Ton):  "BAPA", u32 Abtastrate, u16 Kanäle, u16 Samples je Paket, u32 Anzahl Pakete,
//                  u16 Länge + AudioSpecificConfig, dann je Paket u16 Länge + AAC-ELD-Daten.
//
// Bildinhalt: Ecken rot/grün/blau/gelb (oben links, oben rechts, unten links, unten rechts), Bildnummer
// als Zahl und als 8 Bit (weiß = 1, höchstes Bit links), wandernder Balken, weißer Blitz in den Bildern
// 30 bis 33 jeder Sekunde. Der Ton piept genau während des Blitzes. Bild- und Tonschleife (4 s und 8 s)
// beginnen beide bei Medienzeit 0 und laufen nahtlos um.

import AudioToolbox
import CoreGraphics
import CoreText
import Foundation
import VideoToolbox

func fail(_ message: String) -> Never {
    FileHandle.standardError.write((message + "\n").data(using: .utf8)!)
    exit(1)
}

func check(_ status: OSStatus, _ what: String) {
    if status != noErr { fail("\(what): Fehler \(status)") }
}

extension Data {
    mutating func u16(_ value: Int) { append(contentsOf: [UInt8(value >> 8 & 255), UInt8(value & 255)]) }
    mutating func u32(_ value: Int) { u16(value >> 16); u16(value & 0xFFFF) }
}

// MARK: Bild

/// Der Blitz liegt mitten in der Sekunde, damit das Keyframe den vollen Bildinhalt trägt und entsprechend groß ist.
let flashStart = 30, flashFrames = 4

func drawText(_ context: CGContext, _ text: String, size: CGFloat, x: CGFloat, y: CGFloat, centered: Bool = false) {
    let font = CTFontCreateWithName("Menlo-Bold" as CFString, size, nil)
    let attributes: [NSAttributedString.Key: Any] = [
        kCTFontAttributeName as NSAttributedString.Key: font,
        kCTForegroundColorAttributeName as NSAttributedString.Key: CGColor(red: 1, green: 1, blue: 1, alpha: 1),
    ]
    let line = CTLineCreateWithAttributedString(NSAttributedString(string: text, attributes: attributes))
    let width = CTLineGetTypographicBounds(line, nil, nil, nil)
    context.textPosition = CGPoint(x: centered ? x - width / 2 : x, y: y)
    CTLineDraw(line, context)
}

/// Fester Hintergrund mit vielen feinen Kanten, damit das Keyframe so groß ist wie bei einem echten Schreibtisch.
func drawBackground(_ context: CGContext, _ width: CGFloat, _ height: CGFloat) {
    let gradient = CGGradient(
        colorsSpace: context.colorSpace,
        colors: [CGColor(red: 0.10, green: 0.15, blue: 0.35, alpha: 1), CGColor(red: 0.35, green: 0.15, blue: 0.30, alpha: 1)] as CFArray,
        locations: [0, 1])!
    context.drawLinearGradient(gradient, start: .zero, end: CGPoint(x: width, y: height), options: [])
    let lineHeight = height / 40
    for row in 0..<40 {
        drawText(context, "\(row) Better-AirPlay Testbild 0123456789 äöüß ABCDEFGHIJKLMNOPQRSTUVWXYZ abcdefghijklmnopqrstuvwxyz",
                 size: lineHeight * 0.55, x: CGFloat(row % 7) * 30, y: CGFloat(row) * lineHeight + 6)
    }
}

func drawFrame(_ context: CGContext, background: CGImage, index: Int, frames: Int, width: Int, height: Int, fps: Int) {
    let w = CGFloat(width), h = CGFloat(height), unit = h / 1080
    if (flashStart..<flashStart + flashFrames).contains(index % fps) {
        context.setFillColor(red: 1, green: 1, blue: 1, alpha: 1)
        context.fill(CGRect(x: 0, y: 0, width: w, height: h))
    } else {
        context.draw(background, in: CGRect(x: 0, y: 0, width: w, height: h))
    }

    // Balken: in 2 s einmal durchs Bild, bei jedem Bild gleich weit. So fällt ein fehlendes Bild sofort auf.
    let x = CGFloat(index) * w / CGFloat(2 * fps)
    for shift in [0, -w, w] {
        let left = x.truncatingRemainder(dividingBy: w) + shift
        context.setFillColor(red: 0, green: 0, blue: 0, alpha: 1)
        context.fill(CGRect(x: left, y: 0, width: 48 * unit, height: h))
        context.setFillColor(red: 1, green: 0.6, blue: 0, alpha: 1)
        context.fill(CGRect(x: left + 12 * unit, y: 0, width: 24 * unit, height: h))
    }

    let corner = 160 * unit
    let corners: [(CGFloat, CGFloat, CGFloat, CGFloat, CGFloat)] = [
        (0, h - corner, 1, 0, 0), (w - corner, h - corner, 0, 1, 0), (0, 0, 0, 0, 1), (w - corner, 0, 1, 1, 0),
    ]
    for (cx, cy, r, g, b) in corners {
        context.setFillColor(red: r, green: g, blue: b, alpha: 1)
        context.fill(CGRect(x: cx, y: cy, width: corner, height: corner))
    }

    context.setFillColor(red: 0, green: 0, blue: 0, alpha: 1)
    context.fill(CGRect(x: w / 2 - 400 * unit, y: h / 2 - 220 * unit, width: 800 * unit, height: 440 * unit))
    drawText(context, String(format: "%03d", index), size: 300 * unit, x: w / 2, y: h / 2 - 60 * unit, centered: true)
    for bit in 0..<8 {
        let on: CGFloat = index >> (7 - bit) & 1 == 1 ? 1 : 0.25
        context.setFillColor(red: on, green: on, blue: on, alpha: 1)
        context.fill(CGRect(x: w / 2 + CGFloat(bit - 4) * 90 * unit + 10 * unit, y: h / 2 - 180 * unit, width: 70 * unit, height: 70 * unit))
    }
}

func encodeVideo(width: Int, height: Int, fps: Int, frames: Int, bitrate: Int) -> Data {
    let colorSpace = CGColorSpace(name: CGColorSpace.itur_709)!
    let bitmapInfo = CGImageAlphaInfo.premultipliedFirst.rawValue | CGBitmapInfo.byteOrder32Little.rawValue
    let backgroundContext = CGContext(data: nil, width: width, height: height, bitsPerComponent: 8, bytesPerRow: 0,
                                      space: colorSpace, bitmapInfo: bitmapInfo)!
    drawBackground(backgroundContext, CGFloat(width), CGFloat(height))
    let background = backgroundContext.makeImage()!

    var sessionOut: VTCompressionSession?
    check(VTCompressionSessionCreate(
        allocator: nil, width: Int32(width), height: Int32(height), codecType: kCMVideoCodecType_H264,
        encoderSpecification: nil,
        imageBufferAttributes: [kCVPixelBufferPixelFormatTypeKey: kCVPixelFormatType_32BGRA,
                                kCVPixelBufferIOSurfacePropertiesKey: [:] as CFDictionary] as CFDictionary,
        compressedDataAllocator: nil, outputCallback: nil, refcon: nil, compressionSessionOut: &sessionOut), "VTCompressionSessionCreate")
    let session = sessionOut!
    let properties: [CFString: Any] = [
        kVTCompressionPropertyKey_ProfileLevel: kVTProfileLevel_H264_High_AutoLevel,
        kVTCompressionPropertyKey_AllowFrameReordering: false,
        kVTCompressionPropertyKey_RealTime: false,
        kVTCompressionPropertyKey_ExpectedFrameRate: fps,
        kVTCompressionPropertyKey_MaxKeyFrameInterval: frames * 10,
        kVTCompressionPropertyKey_AverageBitRate: bitrate,
        kVTCompressionPropertyKey_ColorPrimaries: kCVImageBufferColorPrimaries_ITU_R_709_2,
        kVTCompressionPropertyKey_TransferFunction: kCVImageBufferTransferFunction_ITU_R_709_2,
        kVTCompressionPropertyKey_YCbCrMatrix: kCVImageBufferYCbCrMatrix_ITU_R_709_2,
    ]
    check(VTSessionSetProperties(session, propertyDictionary: properties as CFDictionary), "VTSessionSetProperties")

    var samples: [CMSampleBuffer] = []
    for index in 0..<frames {
        autoreleasepool {
            var buffer: CVPixelBuffer?
            check(CVPixelBufferPoolCreatePixelBuffer(nil, VTCompressionSessionGetPixelBufferPool(session)!, &buffer), "PixelBuffer")
            CVPixelBufferLockBaseAddress(buffer!, [])
            let context = CGContext(data: CVPixelBufferGetBaseAddress(buffer!), width: width, height: height, bitsPerComponent: 8,
                                    bytesPerRow: CVPixelBufferGetBytesPerRow(buffer!), space: colorSpace, bitmapInfo: bitmapInfo)!
            drawFrame(context, background: background, index: index, frames: frames, width: width, height: height, fps: fps)
            CVPixelBufferUnlockBaseAddress(buffer!, [])
            check(VTCompressionSessionEncodeFrame(
                session, imageBuffer: buffer!, presentationTimeStamp: CMTime(value: CMTimeValue(index), timescale: CMTimeScale(fps)),
                duration: CMTime(value: 1, timescale: CMTimeScale(fps)), frameProperties: nil, infoFlagsOut: nil
            ) { status, _, sample in
                check(status, "Bild kodieren")
                samples.append(sample!)
            }, "VTCompressionSessionEncodeFrame")
        }
    }
    check(VTCompressionSessionCompleteFrames(session, untilPresentationTimeStamp: .invalid), "VTCompressionSessionCompleteFrames")
    guard samples.count == frames else { fail("Nur \(samples.count) von \(frames) Bildern kodiert") }

    let format = CMSampleBufferGetFormatDescription(samples[0])!
    func parameterSet(_ index: Int) -> Data {
        var pointer: UnsafePointer<UInt8>?
        var size = 0
        check(CMVideoFormatDescriptionGetH264ParameterSetAtIndex(format, parameterSetIndex: index, parameterSetPointerOut: &pointer,
                                                                parameterSetSizeOut: &size, parameterSetCountOut: nil, nalUnitHeaderLengthOut: nil), "Parametersatz")
        return Data(bytes: pointer!, count: size)
    }
    let sps = parameterSet(0), pps = parameterSet(1)

    var out = "BAPV".data(using: .ascii)!
    out.u16(width); out.u16(height); out.u16(fps); out.u32(frames)
    out.u16(sps.count); out.append(sps); out.u16(pps.count); out.append(pps)
    for (index, sample) in samples.enumerated() {
        let attachments = CMSampleBufferGetSampleAttachmentsArray(sample, createIfNecessary: false) as? [[CFString: Any]]
        let keyframe = !(attachments?.first?[kCMSampleAttachmentKey_NotSync] as? Bool ?? false)
        guard keyframe == (index == 0) else { fail("Bild \(index): Keyframe an falscher Stelle") }
        guard CMSampleBufferGetPresentationTimeStamp(sample).value == CMTimeValue(index) else { fail("Bild \(index): umsortiert") }
        let block = CMSampleBufferGetDataBuffer(sample)!
        var bytes = Data(count: CMBlockBufferGetDataLength(block))
        bytes.withUnsafeMutableBytes { target in
            check(CMBlockBufferCopyDataBytes(block, atOffset: 0, dataLength: target.count, destination: target.baseAddress!), "Bilddaten")
        }
        out.u32(bytes.count); out.append(bytes)
    }
    return out
}

// MARK: Ton

let sampleRate = 44100, packetFrames = 480, packets = 735  // 735 * 480 = genau 8 s
let loopFrames = packets * packetFrames

/// Leiser Dauerton (links 440 Hz, rechts 660 Hz), dazu jede Sekunde ein Piep von der Länge des Blitzes.
func signal(_ position: Int) -> (Float, Float) {
    let n = (position % loopFrames + loopFrames) % loopFrames
    let t = Double(n) / Double(sampleRate)
    let sinceFlash = n % sampleRate - sampleRate * flashStart / 60, beepLength = sampleRate * flashFrames / 60
    var beep = 0.0
    if (0..<beepLength).contains(sinceFlash) {
        let ramp = min(1, Double(min(sinceFlash, beepLength - sinceFlash)) / 44)
        beep = 0.5 * ramp * sin(2 * .pi * 1000 * t)
    }
    return (Float(0.04 * sin(2 * .pi * 440 * t) + beep), Float(0.04 * sin(2 * .pi * 660 * t) + beep))
}

var pcmFormat = AudioStreamBasicDescription(
    mSampleRate: Float64(sampleRate), mFormatID: kAudioFormatLinearPCM, mFormatFlags: kAudioFormatFlagsNativeFloatPacked,
    mBytesPerPacket: 8, mFramesPerPacket: 1, mBytesPerFrame: 8, mChannelsPerFrame: 2, mBitsPerChannel: 32, mReserved: 0)
var eldFormat = AudioStreamBasicDescription(
    mSampleRate: Float64(sampleRate), mFormatID: kAudioFormatMPEG4AAC_ELD, mFormatFlags: 0, mBytesPerPacket: 0,
    mFramesPerPacket: UInt32(packetFrames), mBytesPerFrame: 0, mChannelsPerFrame: 2, mBitsPerChannel: 0, mReserved: 0)

final class Source {
    var position = 0
    var packets: [Data] = []
    var scratch = [Float](repeating: 0, count: 8192)
    var bytes = [UInt8](repeating: 0, count: 4096)
    var description = AudioStreamPacketDescription()
    var shift = 0
}

/// Kodiert zwei Schleifen und behält die zweite: Deren Anfang passt nahtlos an ihr Ende.
func encodeAudio(shift: Int) -> (packets: [Data], cookie: [UInt8]) {
    var converterOut: AudioConverterRef?
    check(AudioConverterNew(&pcmFormat, &eldFormat, &converterOut), "AAC-ELD-Encoder")
    let converter = converterOut!
    var bitrate: UInt32 = 96_000
    check(AudioConverterSetProperty(converter, kAudioConverterEncodeBitRate, 4, &bitrate), "Bitrate")

    let source = Source()
    source.shift = shift
    var result: [Data] = []
    var buffer = [UInt8](repeating: 0, count: 4096)
    while result.count < 2 * packets {
        var count: UInt32 = 1
        var description = AudioStreamPacketDescription()
        buffer.withUnsafeMutableBytes { raw in
            var list = AudioBufferList(mNumberBuffers: 1, mBuffers: AudioBuffer(mNumberChannels: 2, mDataByteSize: 4096, mData: raw.baseAddress))
            check(AudioConverterFillComplexBuffer(converter, { _, ioCount, ioData, _, user in
                let source = Unmanaged<Source>.fromOpaque(user!).takeUnretainedValue()
                let count = min(Int(ioCount.pointee), source.scratch.count / 2)
                for i in 0..<count {
                    let (left, right) = signal(source.position + i + source.shift)
                    source.scratch[2 * i] = left
                    source.scratch[2 * i + 1] = right
                }
                source.position += count
                ioCount.pointee = UInt32(count)
                source.scratch.withUnsafeMutableBytes { ioData.pointee.mBuffers.mData = $0.baseAddress }
                ioData.pointee.mBuffers.mDataByteSize = UInt32(count * 8)
                return noErr
            }, Unmanaged.passUnretained(source).toOpaque(), &count, &list, &description), "Ton kodieren")
        }
        if count == 1 { result.append(Data(buffer[0..<Int(description.mDataByteSize)])) }
    }

    var size: UInt32 = 0
    check(AudioConverterGetPropertyInfo(converter, kAudioConverterCompressionMagicCookie, &size, nil), "Cookie")
    var cookie = [UInt8](repeating: 0, count: Int(size))
    check(AudioConverterGetProperty(converter, kAudioConverterCompressionMagicCookie, &size, &cookie), "Cookie")
    AudioConverterDispose(converter)
    return (Array(result[packets...]), cookie)
}

func decodeAudio(_ packets: [Data], _ cookie: [UInt8]) -> [Float] {
    var converterOut: AudioConverterRef?
    check(AudioConverterNew(&eldFormat, &pcmFormat, &converterOut), "AAC-ELD-Decoder")
    let converter = converterOut!
    check(AudioConverterSetProperty(converter, kAudioConverterDecompressionMagicCookie, UInt32(cookie.count), cookie), "Decoder-Cookie")
    let source = Source()
    source.packets = packets
    var output = [Float](repeating: 0, count: packets.count * packetFrames * 2)
    var count = UInt32(packets.count * packetFrames)
    output.withUnsafeMutableBytes { raw in
        var list = AudioBufferList(mNumberBuffers: 1, mBuffers: AudioBuffer(mNumberChannels: 2, mDataByteSize: UInt32(raw.count), mData: raw.baseAddress))
        check(AudioConverterFillComplexBuffer(converter, { _, ioCount, ioData, outDescription, user in
            let source = Unmanaged<Source>.fromOpaque(user!).takeUnretainedValue()
            guard source.position < source.packets.count else { ioCount.pointee = 0; return noErr }
            let packet = source.packets[source.position]
            source.position += 1
            packet.copyBytes(to: &source.bytes, count: packet.count)
            source.bytes.withUnsafeMutableBytes { ioData.pointee.mBuffers.mData = $0.baseAddress }
            ioData.pointee.mBuffers.mDataByteSize = UInt32(packet.count)
            source.description = AudioStreamPacketDescription(mStartOffset: 0, mVariableFramesInPacket: 0, mDataByteSize: UInt32(packet.count))
            outDescription?.pointee = withUnsafeMutablePointer(to: &source.description) { $0 }
            ioCount.pointee = 1
            return noErr
        }, Unmanaged.passUnretained(source).toOpaque(), &count, &list, nil), "Ton dekodieren")
    }
    AudioConverterDispose(converter)
    return output
}

/// Beginn des Pieps in der zweiten Sekunde (die erste enthält das Einschwingen des Decoders).
func beepStart(_ value: (Int) -> Float) -> Int {
    for i in sampleRate..<2 * sampleRate where abs(value(i)) > 0.3 { return i }
    fail("Kein Piep im Ton gefunden")
}

func makeAudio() -> Data {
    // Encoder und Decoder verzögern zusammen um feste Samples. Gemessen und vorweg abgezogen, damit
    // das Paket zur RTP-Zeit t auch wirklich den Ton der Medienzeit t liefert.
    let expected = beepStart { signal($0).0 }
    let first = encodeAudio(shift: 0)
    let decoded = decodeAudio(first.packets, first.cookie)
    let delay = beepStart { decoded[2 * $0] } - expected
    let (encoded, cookie) = encodeAudio(shift: delay)
    let final = decodeAudio(encoded, cookie)
    let error = beepStart { final[2 * $0] } - expected
    print("Ton: Verzögerung \(delay) Samples ausgeglichen, Restfehler \(error)")
    guard abs(error) < 45 else { fail("Piep liegt nicht auf dem Blitz") }

    // Die AudioSpecificConfig steckt im MPEG-4-Deskriptor hinter Tag 5, die Länge steht in den unteren 7 Bit je Byte.
    var at = cookie.firstIndex(of: 5)! + 1
    while cookie[at] & 0x80 != 0 { at += 1 }
    let config = Data(cookie[(at + 1)...(at + Int(cookie[at]))])

    var out = "BAPA".data(using: .ascii)!
    out.u32(sampleRate); out.u16(2); out.u16(packetFrames); out.u32(packets)
    out.u16(config.count); out.append(config)
    for packet in encoded { out.u16(packet.count); out.append(packet) }
    print("Ton: Config \(config.map { String(format: "%02x", $0) }.joined()), größtes Paket \(encoded.map(\.count).max()!) B")
    return out
}

// MARK: Ablauf

guard CommandLine.arguments.count == 2 else { fail("Aufruf: make-media <Zielordner>") }
let target = URL(fileURLWithPath: CommandLine.arguments[1], isDirectory: true)
try FileManager.default.createDirectory(at: target, withIntermediateDirectories: true)
let files = [
    "1080p60.bapv": encodeVideo(width: 1920, height: 1080, fps: 60, frames: 240, bitrate: 5_000_000),
    "720p60.bapv": encodeVideo(width: 1280, height: 720, fps: 60, frames: 60, bitrate: 2_000_000),
    "stereo.bapa": makeAudio(),
]
for (name, data) in files.sorted(by: { $0.key < $1.key }) {
    try data.write(to: target.appendingPathComponent(name))
    print("\(name): \(data.count) B")
}
