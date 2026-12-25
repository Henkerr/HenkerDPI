import Foundation

/// Reshapes a connection's first bytes so a DPI cannot read the host name.
///
/// A port of macos/desync.py; the reasoning behind each technique is there. Like
/// the Mac, an app here cannot inject a decoy into a TCP stream, only decide how
/// the real bytes are framed. "oob" is the phones' own: a junk byte marked urgent
/// follows the first one. The server's TCP takes it out of the stream; a DPI that
/// ignores the urgent flag no longer sees TLS. Inside the host name it is not enough:
/// a DPI tested reset such a connection before the rest was even sent.
enum Desync {
    static let techniques = ["tlsrec", "tlsrec+split", "split:sni", "split:record", "disorder", "oob", "none"]
    static let segmentDelay = 0.02
    static let disorderTTL: Int32 = 3

    /// Bytes to write in one go. `delay` is the wait before them; `ttl` 0 means normal.
    /// `urgent` adds the junk byte.
    struct Chunk { let data: Bytes; var delay = 0.0; var ttl: Int32 = 0; var urgent = false }

    /// Length of the leading TLS handshake record; 0 when more bytes are needed, -1 if not TLS.
    static func recordLength(_ b: Bytes) -> Int {
        guard let first = b.first else { return 0 }
        if first != 0x16 { return -1 }
        return b.count < 5 ? 0 : 5 + Packets.u16(b, 3)
    }

    static func sni(_ b: Bytes) -> String? {
        func u8(_ o: Int) -> Int? { o < b.count ? Int(b[o]) : nil }
        func u16(_ o: Int) -> Int? { o + 1 < b.count ? Packets.u16(b, o) : nil }
        guard b.count > 43, b[0] == 0x16, b[5] == 1 else { return nil }
        var o = 43
        guard let sid = u8(o) else { return nil }; o += 1 + sid
        guard let suites = u16(o) else { return nil }; o += 2 + suites
        guard let comp = u8(o) else { return nil }; o += 1 + comp
        guard let ext = u16(o) else { return nil }; o += 2
        let end = o + ext
        while o + 4 <= end, let type = u16(o), let len = u16(o + 2) {
            if type == 0 {
                guard let n = u16(o + 7), o + 9 + n <= b.count else { return nil }
                return String(bytes: b[(o + 9)..<(o + 9 + n)], encoding: .ascii)
            }
            o += 4 + len
        }
        return nil
    }

    static func reframe(_ b: Bytes, _ cut: Int) -> Bytes? {
        let end = recordLength(b)
        guard end >= 5, end <= b.count, cut > 0, cut < end - 5 else { return nil }
        func record(_ body: ArraySlice<UInt8>) -> Bytes {
            Bytes(b[0..<3]) + [UInt8(body.count >> 8), UInt8(body.count & 255)] + body
        }
        return record(b[5..<(5 + cut)]) + record(b[(5 + cut)..<end]) + b[end...]
    }

    private static func sniCut(_ b: Bytes) -> Int {
        if let host = sni(b), !host.isEmpty, let r = Data(b).range(of: Data(host.utf8)) {
            return max(1, r.lowerBound + host.utf8.count / 2 - 5)
        }
        return max(1, (b.count - 5) / 3)
    }

    private static func hostHeaderCut(_ b: Bytes) -> Int {
        let lower = Data(b.map { $0 >= 65 && $0 <= 90 ? $0 + 32 : $0 })
        guard let h = lower.range(of: Data("\r\nhost:".utf8)),
              let e = lower.range(of: Data("\r\n".utf8), in: h.upperBound..<lower.count) else { return 0 }
        return h.upperBound + max(1, (e.lowerBound - h.upperBound) / 2)
    }

    private static func split(_ b: Bytes, _ cut: Int, ttl: Int32 = 0, urgent: Bool = false) -> [Chunk] {
        guard cut > 0, cut < b.count else { return [Chunk(data: b)] }
        return [Chunk(data: Bytes(b[..<cut]), ttl: ttl, urgent: urgent), Chunk(data: Bytes(b[cut...]), delay: segmentDelay)]
    }

    static func plan(_ first: Bytes, _ technique: String) -> [Chunk] {
        if technique == "none" || first.isEmpty { return [Chunk(data: first)] }
        if first[0] != 0x16 {
            return technique.contains("split") ? split(first, hostHeaderCut(first)) : [Chunk(data: first)]
        }
        let cut = sniCut(first)
        switch technique {
        case "tlsrec": return [Chunk(data: reframe(first, cut) ?? first)]
        case "tlsrec+split": return reframe(first, cut).map { split($0, 1) } ?? [Chunk(data: first)]
        case "split:sni": return split(first, cut + 5)
        case "split:record": return split(first, 1)
        case "disorder": return split(first, cut + 5, ttl: disorderTTL)
        case "oob": return split(first, 1, urgent: true)
        default: return [Chunk(data: first)]
        }
    }

    /// Whether a datagram opens a voice or video call: Discord's IP discovery or a STUN
    /// binding request. A DPI judges a UDP flow by its first packets, so a few junk ones
    /// go ahead of these. Unlike in TCP they are harmless if they arrive: the server
    /// drops what it does not know.
    static func opensCall(_ b: Bytes, _ at: Int, _ len: Int) -> Bool {
        if len == 74, Packets.u16(b, at) == 1, Packets.u16(b, at + 2) == 70 { return true }
        return len >= 20 && Packets.u16(b, at) == 1 && Packets.u32(b, at + 4) == 0x2112_A442
    }

    static let decoy = Bytes(repeating: 0, count: 64), decoys = 6
    static let decoyRounds = 3          // a call's opening packet is repeated when it gets lost
}
