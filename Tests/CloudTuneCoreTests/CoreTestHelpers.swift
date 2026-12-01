import CloudTuneCore
import CoreGraphics
import CryptoKit
import Darwin
import Foundation
import ImageIO
import Testing
import UniformTypeIdentifiers
#if canImport(MediaPlayer)
import MediaPlayer
#endif


struct MockUpstreamFetcher: UpstreamStreamFetcher {
    let handler: @Sendable (URL, String?) async throws -> (Int, [String: String], AsyncThrowingStream<Data, Error>)

    func openUpstream(url: URL, rangeHeader: String?) async throws -> OpenedUpstreamStream {
        let opened = try await handler(url, rangeHeader)
        return OpenedUpstreamStream(
            statusCode: opened.0,
            headers: opened.1,
            finalURL: url,
            requestHadRange: rangeHeader != nil,
            chunks: opened.2
        )
    }
}

func repoRootURL() -> URL {
    URL(fileURLWithPath: #filePath)
        .deletingLastPathComponent()
        .deletingLastPathComponent()
        .deletingLastPathComponent()
}

let periodicDataPrimeModulus: UInt64 = 4093

@inline(__always)
func periodicByte(at offset: UInt64, mul: UInt64, add: UInt64 = 0) -> UInt8 {
    let phase = offset % periodicDataPrimeModulus
    return UInt8(((phase &* mul) &+ (phase >> 5) &+ add) & 0xFF)
}

func makePeriodicData(
    count: Int,
    startOffset: UInt64 = 0,
    mul: UInt64,
    add: UInt64 = 0
) -> Data {
    guard count > 0 else { return Data() }
    var out = Data(count: count)
    out.withUnsafeMutableBytes { raw in
        guard let base = raw.bindMemory(to: UInt8.self).baseAddress else { return }
        let seedLen = min(count, Int(periodicDataPrimeModulus))
        var idx = 0
        while idx < seedLen {
            base[idx] = periodicByte(at: startOffset &+ UInt64(idx), mul: mul, add: add)
            idx += 1
        }
        var filled = seedLen
        while filled < count {
            let copyLen = min(filled, count - filled)
            memcpy(base.advanced(by: filled), base, copyLen)
            filled += copyLen
        }
    }
    return out
}

func makeSyntheticPNGData(width: Int, height: Int, includeAlpha: Bool) throws -> Data {
    let colorSpace = CGColorSpace(name: CGColorSpace.sRGB) ?? CGColorSpaceCreateDeviceRGB()
    let bitmapInfo: UInt32 = includeAlpha
        ? CGImageAlphaInfo.premultipliedLast.rawValue
        : CGImageAlphaInfo.noneSkipLast.rawValue
    let ctx = try #require(CGContext(
        data: nil,
        width: width,
        height: height,
        bitsPerComponent: 8,
        bytesPerRow: width * 4,
        space: colorSpace,
        bitmapInfo: bitmapInfo
    ))
    ctx.setFillColor(red: 0.12, green: 0.28, blue: 0.22, alpha: includeAlpha ? 0.85 : 1.0)
    ctx.fill(CGRect(x: 0, y: 0, width: width, height: height))
    ctx.setFillColor(red: 0.92, green: 0.86, blue: 0.74, alpha: 1.0)
    ctx.fill(CGRect(x: width / 6, y: height / 6, width: (width * 2) / 3, height: (height * 2) / 3))
    let cgImage = try #require(ctx.makeImage())
    let out = NSMutableData()
    let dest = try #require(CGImageDestinationCreateWithData(out, UTType.png.identifier as CFString, 1, nil))
    CGImageDestinationAddImage(dest, cgImage, nil)
    #expect(CGImageDestinationFinalize(dest))
    return out as Data
    }

func makeMinimalID3v23MP3(
    title: String,
    artist: String,
    album: String,
    pngArtwork: Data
    ) -> Data {
    func makeTextFrame(id: String, text: String) -> Data {
        var payload = Data([0x00]) // ISO-8859-1 / ASCII
        payload.append(Data(text.utf8))
        return wrapID3v23Frame(id: id, payload: payload)
    }

    func wrapID3v23Frame(id: String, payload: Data) -> Data {
        var frame = Data(id.utf8.prefix(4))
        var sizeBE = UInt32(payload.count).bigEndian
        withUnsafeBytes(of: &sizeBE) { frame.append(contentsOf: $0) }
        frame.append(contentsOf: [0x00, 0x00])
        frame.append(payload)
        return frame
    }

    var apicPayload = Data([0x00]) // ISO-8859-1
    apicPayload.append(Data("image/png".utf8))
    apicPayload.append(0x00)
    apicPayload.append(0x03) // Front cover
    apicPayload.append(0x00) // Empty description
    apicPayload.append(pngArtwork)

    var frames = Data()
    frames.append(makeTextFrame(id: "TIT2", text: title))
    frames.append(makeTextFrame(id: "TPE1", text: artist))
    frames.append(makeTextFrame(id: "TALB", text: album))
    frames.append(wrapID3v23Frame(id: "APIC", payload: apicPayload))

    let tagSize = frames.count
    let synchsafe: [UInt8] = [
        UInt8((tagSize >> 21) & 0x7F),
        UInt8((tagSize >> 14) & 0x7F),
        UInt8((tagSize >> 7) & 0x7F),
        UInt8(tagSize & 0x7F)
    ]
    var mp3 = Data([0x49, 0x44, 0x33, 0x03, 0x00, 0x00])
    mp3.append(contentsOf: synchsafe)
    mp3.append(frames)

    // Append valid silent MPEG-1 Layer 3 frames (128kbps, 44.1kHz -> 417 bytes/frame)
    var silentFrame = Data([0xFF, 0xFB, 0x90, 0x64])
    silentFrame.append(Data(repeating: 0, count: 413))
    for _ in 0..<6 {
        mp3.append(silentFrame)
    }
    return mp3
    }


struct PausedRangeSocket: Sendable {
    var fd: Int32
    var headerText: String
    var bodyPrefix: Data
    }

func openPausedRangeSocket(
    url: URL,
    rangeSpec: String,
    initialBodyBytesToRead: Int
    ) async throws -> PausedRangeSocket {
    try await withCheckedThrowingContinuation { continuation in
        DispatchQueue.global(qos: .userInitiated).async {
            do {
                let fd = Darwin.socket(AF_INET, SOCK_STREAM, 0)
                guard fd >= 0 else { throw CloudTuneError.storageError("socket failed") }
                var ownershipTransferred = false
                defer {
                    if !ownershipTransferred {
                        Darwin.close(fd)
                    }
                }
                var rcvBuf: Int32 = 16_384
                _ = Darwin.setsockopt(fd, SOL_SOCKET, SO_RCVBUF, &rcvBuf, socklen_t(MemoryLayout<Int32>.size))
                var timeout = timeval(tv_sec: 10, tv_usec: 0)
                _ = Darwin.setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &timeout, socklen_t(MemoryLayout<timeval>.size))
                _ = Darwin.setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, &timeout, socklen_t(MemoryLayout<timeval>.size))
                var noSigPipe: Int32 = 1
                _ = Darwin.setsockopt(fd, SOL_SOCKET, SO_NOSIGPIPE, &noSigPipe, socklen_t(MemoryLayout<Int32>.size))
                var addr = sockaddr_in()
                addr.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
                addr.sin_family = sa_family_t(AF_INET)
                addr.sin_port = UInt16(url.port ?? 80).bigEndian
                addr.sin_addr.s_addr = inet_addr("127.0.0.1")
                let connRes = withUnsafePointer(to: &addr) { ptr in
                    ptr.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                        Darwin.connect(fd, $0, socklen_t(MemoryLayout<sockaddr_in>.size))
                    }
                }
                guard connRes == 0 else { throw CloudTuneError.storageError("connect failed") }
                let reqText = "GET \(url.path) HTTP/1.1\r\nHost: 127.0.0.1:\(url.port ?? 80)\r\nRange: \(rangeSpec)\r\nConnection: close\r\n\r\n"
                try reqText.utf8CString.withUnsafeBytes { raw in
                    guard let base = raw.baseAddress else { return }
                    let count = raw.count - 1
                    var sent = 0
                    while sent < count {
                        let n = Darwin.send(fd, base.advanced(by: sent), count - sent, 0)
                        if n < 0 && errno == EINTR { continue }
                        if n <= 0 { throw CloudTuneError.storageError("send failed") }
                        sent += n
                    }
                }

                var raw = Data()
                let delimiter = Data("\r\n\r\n".utf8)
                var headerEndIndex: Int?
                var tmp = [UInt8](repeating: 0, count: 4096)
                while headerEndIndex == nil {
                    let n = Darwin.recv(fd, &tmp, tmp.count, 0)
                    if n == 0 { throw CloudTuneError.storageError("premature EOF before HTTP header end") }
                    if n < 0 {
                        let err = errno
                        if err == EINTR { continue }
                        throw CloudTuneError.storageError("recv header failed (errno=\(err))")
                    }
                    raw.append(tmp, count: n)
                    if let r = raw.range(of: delimiter) {
                        headerEndIndex = r.upperBound
                    }
                }
                let bodyStart = headerEndIndex!
                let headerText = String(decoding: raw.prefix(bodyStart), as: UTF8.self)
                var bodyPrefix = Data(raw.dropFirst(bodyStart))
                while bodyPrefix.count < initialBodyBytesToRead {
                    let want = min(tmp.count, initialBodyBytesToRead - bodyPrefix.count)
                    let n = Darwin.recv(fd, &tmp, want, 0)
                    if n == 0 { break }
                    if n < 0 {
                        let err = errno
                        if err == EINTR { continue }
                        throw CloudTuneError.storageError("recv body prefix failed (errno=\(err))")
                    }
                    bodyPrefix.append(tmp, count: n)
                }
                ownershipTransferred = true
                continuation.resume(returning: PausedRangeSocket(fd: fd, headerText: headerText, bodyPrefix: bodyPrefix))
            } catch {
                continuation.resume(throwing: error)
            }
        }
    }
    }

func drainSocketRemaining(fd: Int32, prefix: Data) async throws -> Data {
    try await withCheckedThrowingContinuation { continuation in
        DispatchQueue.global(qos: .userInitiated).async {
            do {
                var out = prefix
                var buf = [UInt8](repeating: 0, count: 65_536)
                while true {
                    let n = Darwin.recv(fd, &buf, buf.count, 0)
                    if n == 0 { break }
                    if n < 0 {
                        let err = errno
                        if err == EINTR { continue }
                        throw CloudTuneError.storageError("drainSocketRemaining recv failed (errno=\(err))")
                    }
                    out.append(buf, count: n)
                }
                continuation.resume(returning: out)
            } catch {
                continuation.resume(throwing: error)
            }
        }
    }
    }

func fetchRawHTTPWireResponse(url: URL, receiveTimeoutMs: Int = 10_000) async throws -> Data {
    try await withCheckedThrowingContinuation { continuation in
        DispatchQueue.global(qos: .userInitiated).async {
            do {
                let fd = Darwin.socket(AF_INET, SOCK_STREAM, 0)
                guard fd >= 0 else { throw CloudTuneError.storageError("socket failed") }
                defer { Darwin.close(fd) }
                let clampedMs = max(1, receiveTimeoutMs)
                var rcvTimeout = timeval(
                    tv_sec: clampedMs / 1000,
                    tv_usec: __darwin_suseconds_t((clampedMs % 1000) * 1000)
                )
                var sndTimeout = timeval(tv_sec: 10, tv_usec: 0)
                _ = Darwin.setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &rcvTimeout, socklen_t(MemoryLayout<timeval>.size))
                _ = Darwin.setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, &sndTimeout, socklen_t(MemoryLayout<timeval>.size))
                var noSigPipe: Int32 = 1
                _ = Darwin.setsockopt(fd, SOL_SOCKET, SO_NOSIGPIPE, &noSigPipe, socklen_t(MemoryLayout<Int32>.size))
                var addr = sockaddr_in()
                addr.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
                addr.sin_family = sa_family_t(AF_INET)
                addr.sin_port = UInt16(url.port ?? 80).bigEndian
                addr.sin_addr.s_addr = inet_addr("127.0.0.1")
                let connRes = withUnsafePointer(to: &addr) { ptr in
                    ptr.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                        Darwin.connect(fd, $0, socklen_t(MemoryLayout<sockaddr_in>.size))
                    }
                }
                guard connRes == 0 else { throw CloudTuneError.storageError("connect failed") }
                let reqText = "GET \(url.path) HTTP/1.1\r\nHost: 127.0.0.1:\(url.port ?? 80)\r\nConnection: keep-alive\r\n\r\n"
                try reqText.utf8CString.withUnsafeBytes { raw in
                    guard let base = raw.baseAddress else { return }
                    let count = raw.count - 1
                    var sent = 0
                    while sent < count {
                        let n = Darwin.send(fd, base.advanced(by: sent), count - sent, 0)
                        if n < 0 && errno == EINTR { continue }
                        if n <= 0 { throw CloudTuneError.storageError("send failed") }
                        sent += n
                    }
                }
                var out = Data()
                var buf = [UInt8](repeating: 0, count: 16_384)
                while true {
                    let n = Darwin.recv(fd, &buf, buf.count, 0)
                    if n == 0 { break }
                    if n < 0 {
                        let err = errno
                        if err == EINTR { continue }
                        if err == EAGAIN || err == EWOULDBLOCK {
                            throw CloudTuneError.storageError("recv timed out waiting for peer EOF")
                        }
                        throw CloudTuneError.storageError("recv failed (errno=\(err))")
                    }
                    out.append(buf, count: n)
                }
                continuation.resume(returning: out)
            } catch {
                continuation.resume(throwing: error)
            }
        }
    }
    }


extension Task where Success == Never, Failure == Never {
    static func WhenReadyRelease(gate: CoreAsyncGate, session: MediaCacheSession) async throws {
        await gate.open()
        try await session.ensureMetadataProbed()
    }
}

actor CoreAsyncGate {
    private var isOpen: Bool
    private var entered = false
    private var waiters: [CheckedContinuation<Void, Never>] = []
    private var enteredWaiters: [CheckedContinuation<Void, Never>] = []

    init(initiallyOpen: Bool = false) {
        self.isOpen = initiallyOpen
    }

    func reset(open: Bool = false) {
        isOpen = open
        entered = false
        if open {
            let pending = waiters
            waiters.removeAll()
            for w in pending { w.resume() }
        }
    }

    func enterAndWaitIfClosed() async {
        entered = true
        let pendingEntered = enteredWaiters
        enteredWaiters.removeAll()
        for w in pendingEntered { w.resume() }
        guard !isOpen else { return }
        await withCheckedContinuation { cont in
            if isOpen {
                cont.resume()
            } else {
                waiters.append(cont)
            }
        }
    }

    func waitUntilEntered() async {
        if entered { return }
        await withCheckedContinuation { cont in
            if entered {
                cont.resume()
            } else {
                enteredWaiters.append(cont)
            }
        }
    }

    func open() {
        isOpen = true
        let pending = waiters
        waiters.removeAll()
        for w in pending {
            w.resume()
        }
    }
}

final class LockedBox<T>: @unchecked Sendable {
    private let lock = NSLock()
    private var value: T
    init(_ value: T) { self.value = value }
    func withValue<R>(_ body: (inout T) -> R) -> R {
        lock.withLock { body(&value) }
    }
}

final class OneShotLoopbackServer: @unchecked Sendable {
    let port: UInt16
    private let listenFD: Int32
    private let acceptQueue: DispatchQueue
    private let clientQueue: DispatchQueue

    init(responder: @escaping @Sendable (String) -> Data) throws {
        let fd = Darwin.socket(AF_INET, SOCK_STREAM, 0)
        guard fd >= 0 else { throw CloudTuneError.storageError("socket failed") }
        var one: Int32 = 1
        _ = Darwin.setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &one, socklen_t(MemoryLayout<Int32>.size))
        var addr = sockaddr_in()
        addr.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
        addr.sin_family = sa_family_t(AF_INET)
        addr.sin_port = 0
        addr.sin_addr.s_addr = inet_addr("127.0.0.1")
        let bindRes = withUnsafePointer(to: &addr) { ptr in
            ptr.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                Darwin.bind(fd, $0, socklen_t(MemoryLayout<sockaddr_in>.size))
            }
        }
        guard bindRes == 0, Darwin.listen(fd, 32) == 0 else {
            Darwin.close(fd)
            throw CloudTuneError.storageError("bind failed")
        }
        var bound = sockaddr_in()
        var len = socklen_t(MemoryLayout<sockaddr_in>.size)
        _ = withUnsafeMutablePointer(to: &bound) { ptr in
            ptr.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                Darwin.getsockname(fd, $0, &len)
            }
        }
        self.listenFD = fd
        self.port = UInt16(bigEndian: bound.sin_port)
        let acceptQ = DispatchQueue(label: "test.loopback.accept.\(self.port)")
        let clientQ = DispatchQueue(label: "test.loopback.client.\(self.port)", attributes: .concurrent)
        self.acceptQueue = acceptQ
        self.clientQueue = clientQ
        acceptQ.async {
            while true {
                var cAddr = sockaddr_in()
                var cLen = socklen_t(MemoryLayout<sockaddr_in>.size)
                let cfd = withUnsafeMutablePointer(to: &cAddr) { ptr in
                    ptr.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                        Darwin.accept(fd, $0, &cLen)
                    }
                }
                if cfd < 0 {
                    if errno == EINTR { continue }
                    break
                }
                clientQ.async {
                    var noSigPipe: Int32 = 1
                    _ = Darwin.setsockopt(cfd, SOL_SOCKET, SO_NOSIGPIPE, &noSigPipe, socklen_t(MemoryLayout<Int32>.size))
                    var ioTimeout = timeval(tv_sec: 5, tv_usec: 0)
                    _ = Darwin.setsockopt(cfd, SOL_SOCKET, SO_RCVTIMEO, &ioTimeout, socklen_t(MemoryLayout<timeval>.size))
                    _ = Darwin.setsockopt(cfd, SOL_SOCKET, SO_SNDTIMEO, &ioTimeout, socklen_t(MemoryLayout<timeval>.size))
                    var reqData = Data()
                    var reqBuf = [UInt8](repeating: 0, count: 4096)
                    let headerEnd = Data("\r\n\r\n".utf8)
                    while reqData.count < 65_536 && reqData.range(of: headerEnd) == nil {
                        let n = Darwin.recv(cfd, &reqBuf, reqBuf.count, 0)
                        if n < 0 && errno == EINTR { continue }
                        if n <= 0 { break }
                        reqData.append(reqBuf, count: n)
                    }
                    let reqText = String(decoding: reqData, as: UTF8.self)
                    let reply = responder(reqText)
                    reply.withUnsafeBytes { raw in
                        guard let base = raw.baseAddress else { return }
                        var sent = 0
                        while sent < raw.count {
                            let n = Darwin.send(cfd, base.advanced(by: sent), raw.count - sent, 0)
                            if n < 0 && errno == EINTR { continue }
                            if n <= 0 { break }
                            sent += n
                        }
                    }
                    _ = Darwin.shutdown(cfd, SHUT_RDWR)
                    Darwin.close(cfd)
                }
            }
        }
    }

    func close() {
        _ = Darwin.shutdown(listenFD, SHUT_RDWR)
        Darwin.close(listenFD)
    }
}
