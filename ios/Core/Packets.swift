import Foundation

typealias Bytes = [UInt8]

/// IPv4, TCP and UDP headers: just enough to read what apps send and answer them.
enum Packets {
    static let tcp: UInt8 = 6, udp: UInt8 = 17
    static let fin = 0x01, syn = 0x02, rst = 0x04, psh = 0x08, ack = 0x10

    static func u16(_ b: Bytes, _ o: Int) -> Int { Int(b[o]) << 8 | Int(b[o + 1]) }
    static func u32(_ b: Bytes, _ o: Int) -> UInt32 { UInt32(u16(b, o)) << 16 | UInt32(u16(b, o + 2)) }
    static func p16(_ b: inout Bytes, _ o: Int, _ v: Int) {
        b[o] = UInt8(truncatingIfNeeded: v >> 8); b[o + 1] = UInt8(truncatingIfNeeded: v)
    }
    static func p32(_ b: inout Bytes, _ o: Int, _ v: UInt32) {
        p16(&b, o, Int(v >> 16)); p16(&b, o + 2, Int(v & 0xffff))
    }

    static func ip(_ s: String) -> UInt32 { s.split(separator: ".").reduce(0) { $0 << 8 | UInt32($1)! } }
    static func text(_ ip: UInt32) -> String {
        "\(ip >> 24).\(ip >> 16 & 255).\(ip >> 8 & 255).\(ip & 255)"
    }

    private static func sum(_ b: Bytes, _ from: Int, _ to: Int, _ start: UInt64 = 0) -> UInt64 {
        b.withUnsafeBufferPointer { p in
            var s = start, i = from
            // Four bytes at a time: the carries fold to the same 16-bit sum.
            let raw = UnsafeRawBufferPointer(p)
            while i + 3 < to { s &+= UInt64(UInt32(bigEndian: raw.loadUnaligned(fromByteOffset: i, as: UInt32.self))); i += 4 }
            while i + 1 < to { s &+= UInt64(p[i]) << 8 | UInt64(p[i + 1]); i += 2 }
            if i < to { s &+= UInt64(p[i]) << 8 }
            return s
        }
    }
    private static func fold(_ sum: UInt64) -> Int {
        var s = sum
        while s >> 16 != 0 { s = (s & 0xffff) + (s >> 16) }
        return Int(~s & 0xffff)
    }
    static func checksum(_ b: Bytes, _ from: Int, _ to: Int) -> Int { fold(sum(b, from, to)) }
    /// Checksum of the TCP/UDP segment at `from`, including the IPv4 pseudo header.
    static func l4Checksum(_ b: Bytes, _ from: Int, _ to: Int, _ proto: UInt8) -> Int {
        fold(sum(b, from, to, sum(b, 12, 20) + UInt64(proto) + UInt64(to - from)))
    }

    private static func ipHeader(_ b: inout Bytes, _ proto: UInt8, _ src: UInt32, _ dst: UInt32) {
        b[0] = 0x45
        p16(&b, 2, b.count)
        p16(&b, 6, 0x4000)                // don't fragment
        b[8] = 64; b[9] = proto
        p32(&b, 12, src); p32(&b, 16, dst)
        p16(&b, 10, checksum(b, 0, 20))
    }

    static func tcp(_ src: UInt32, _ sport: Int, _ dst: UInt32, _ dport: Int, seq: UInt32, ack: UInt32,
                    flags: Int, window: Int, options: Bytes = [], payload: ArraySlice<UInt8> = []) -> Bytes {
        let head = 20 + options.count
        var b = Bytes(repeating: 0, count: 20 + head)
        b.reserveCapacity(20 + head + payload.count)
        b.append(contentsOf: payload)
        ipHeader(&b, tcp, src, dst)
        p16(&b, 20, sport); p16(&b, 22, dport)
        p32(&b, 24, seq); p32(&b, 28, ack)
        b[32] = UInt8(head / 4) << 4; b[33] = UInt8(flags)
        p16(&b, 34, window)
        if !options.isEmpty { b.replaceSubrange(40..<40 + options.count, with: options) }
        p16(&b, 36, l4Checksum(b, 20, b.count, tcp))
        return b
    }

    static func udp(_ src: UInt32, _ sport: Int, _ dst: UInt32, _ dport: Int, _ data: ArraySlice<UInt8>) -> Bytes {
        var b = Bytes(repeating: 0, count: 28)
        b.append(contentsOf: data)
        ipHeader(&b, udp, src, dst)
        p16(&b, 20, sport); p16(&b, 22, dport); p16(&b, 24, 8 + data.count)
        let c = l4Checksum(b, 20, b.count, udp)
        p16(&b, 26, c == 0 ? 0xffff : c)
        return b
    }

    /// ICMP "port unreachable" for `original`, as the host it was sent to would answer.
    static func unreachable(_ original: Bytes) -> Bytes {
        let quoted = min(original.count, Int(original[0] & 15) * 4 + 8)
        var b = Bytes(repeating: 0, count: 28) + original[0..<quoted]
        ipHeader(&b, 1, u32(original, 16), u32(original, 12))
        b[20] = 3; b[21] = 3
        p16(&b, 22, checksum(b, 20, b.count))
        return b
    }
}

/// Which addresses go into the tunnel: the public internet, never the local network.
enum Routes {
    struct Net: Equatable { let ip: UInt32; let bits: Int }

    static let local = [
        "0.0.0.0/8", "10.0.0.0/8", "100.64.0.0/10", "127.0.0.0/8", "169.254.0.0/16",
        "172.16.0.0/12", "192.168.0.0/16", "224.0.0.0/3",
    ].map { s -> Net in
        let p = s.split(separator: "/")
        return Net(ip: Packets.ip(String(p[0])), bits: Int(p[1])!)
    }

    static func mask(_ bits: Int) -> UInt32 { bits == 0 ? 0 : ~UInt32(0) << (32 - UInt32(bits)) }
    static func contains(_ n: Net, _ ip: UInt32) -> Bool { ip & mask(n.bits) == n.ip }
    static func isLocal(_ ip: UInt32) -> Bool { local.contains { contains($0, ip) } }
}
